package com.wangzan101.mika.core.controlcontract

import java.security.MessageDigest

/** Restricted ASCII JSON profile, not a general-purpose JSON parser or an authorization boundary. */
object ControlWire {
    const val MAX_BYTES = 16384
    enum class Kind { HELLO, HELLO_ACK, LEASE_REQUEST, LEASE_GRANT, COMMAND, COMMAND_ACK, ACTION_RECEIPT, ERROR, OBSERVATION_REF, STEP_PROPOSAL, REVISION_REF, EVENT_ACK }
    enum class Code { E_WIRE_SIZE, E_WIRE_SYNTAX, E_WIRE_SCHEMA, E_VERSION, E_CAPABILITY, E_AUTH, E_SCOPE,
        E_STALE_FENCE, E_STOPPED, E_CONTROL_OFFLINE, E_LEASE, E_NOT_RUNNING, E_DEVICE_CONTROL, E_ACTION_PENDING,
        E_ACTION_UNKNOWN, E_REPLAY_CONFLICT, E_PRIVACY_BLOCKED, E_PERMISSION_LOST, E_STORAGE_UNAVAILABLE,
        E_RATE_LIMITED, E_WAIT_MODEL, E_BLOCKED_PLATFORM, E_WAIT_UNLOCK, E_WAIT_CAPTURE_CONSENT }
    data class Envelope internal constructor(val kind: Kind, val messageId: String, val canonical: String, val contentHash: String)
    sealed interface Result {
        data class Accepted(val envelope: Envelope) : Result
        data class Rejected(val code: Code) : Result
    }
    private class Reject(val code: Code) : RuntimeException()
    private fun syntax(): Nothing = throw Reject(Code.E_WIRE_SYNTAX)
    private fun schema(): Nothing = throw Reject(Code.E_WIRE_SCHEMA)
    private fun requireSchema(ok: Boolean) { if (!ok) schema() }
    private val idPattern = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,95}")
    private val hashPattern = Regex("[0-9a-f]{64}")
    private val capPattern = Regex("[a-z][a-z0-9_]{0,63}")
    private val baseline = ControlContract.requiredCapabilities
    private val commands = setOf("STOP", "PAUSE", "REVISE", "RESUME")
    private val scopeKeys = setOf("tenant_id", "device_id", "task_id", "boot_id", "service_epoch", "lease_epoch", "task_revision", "auth_epoch", "stop_epoch")
    private val fullFenceKeys = scopeKeys + setOf("policy_epoch", "inference_epoch", "privacy_epoch", "observation_id", "scope_digest")

    fun decode(bytes: ByteArray): Result {
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) return Result.Rejected(Code.E_WIRE_SIZE)
        return try {
            if (bytes.any { val n = it.toInt() and 255; (n !in 32..126 && n != 9 && n != 10 && n != 13) || n == 92 }) syntax()
            val root = Parser(bytes.toString(Charsets.US_ASCII)).parse().obj()
            root.keysExactly("protocol_major", "protocol_minor", "kind", "message_id", "payload")
            val major = root.num("protocol_major", 0, 65535).toInt()
            val minor = root.num("protocol_minor", 0, 65535).toInt()
            if (major != ControlContract.MAJOR || minor != ControlContract.MINOR) throw Reject(Code.E_VERSION)
            val kind = Kind.entries.firstOrNull { it.name == root.str("kind") } ?: schema()
            val messageId = root.id("message_id")
            validate(kind, root["payload"].obj())
            val canonical = canonical(root)
            val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.US_ASCII))
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            Result.Accepted(Envelope(kind, messageId, canonical, digest))
        } catch (e: Reject) { Result.Rejected(e.code) }
    }

    /** Reference matching only. All three inputs must be read from authenticated/trusted records by the caller.
     * targetPackage is resolved by the local trusted locator, never a model-supplied package or permission. */
    fun matchesProposal(proposal: ByteArray, observation: ByteArray, revision: ByteArray,
                        manifest: ControlReferences.ScopeManifest, targetPackage: String): Boolean {
        fun payload(raw: ByteArray, kind: Kind): Map<String, Any>? {
            val e = (decode(raw) as? Result.Accepted)?.envelope ?: return null
            if (e.kind != kind) return null
            return Parser(e.canonical).parse().obj()["payload"].obj()
        }
        val p = payload(proposal, Kind.STEP_PROPOSAL) ?: return false
        val o = payload(observation, Kind.OBSERVATION_REF) ?: return false
        val r = payload(revision, Kind.REVISION_REF) ?: return false
        val f = p["fence"].obj(); val rs = r["scope"].obj()
        val digest = ControlReferences.scopeDigest(manifest) ?: return false
        return f == o["fence"] && p["geometry_revision"] == o["geometry_revision"] &&
            p["observation_digest"] == o["observation_digest"] && p["revision_digest"] == r["revision_digest"] &&
            scopeKeys.filter { it != "lease_epoch" }.all { f[it] == rs[it] } &&
            (rs["lease_epoch"] == 0L || rs["lease_epoch"] == f["lease_epoch"]) &&
            f["scope_digest"] == digest && f["tenant_id"] == manifest.tenantId && f["device_id"] == manifest.deviceId &&
            f["task_id"] == manifest.taskId && f["task_revision"] == manifest.taskRevision && f["auth_epoch"] == manifest.authEpoch &&
            f["policy_epoch"] == manifest.policyEpoch && r["acceptance_digest"] == manifest.acceptanceDigest &&
            p["verb"] in manifest.allowedVerbs && targetPackage in manifest.packages
    }

    private fun validate(kind: Kind, p: Map<String, Any>) {
        when (kind) {
            Kind.HELLO -> {
                p.keysExactly("boot_id", "min_minor", "max_minor", "offered", "required")
                p.id("boot_id")
                val min = p.num("min_minor", 0, 65535).toInt(); val max = p.num("max_minor", 0, 65535).toInt()
                val offered = p.caps("offered"); val required = p.caps("required")
                if (min > max || min > ControlContract.MINOR || max < ControlContract.MINOR) throw Reject(Code.E_VERSION)
                if (!ControlContract.compatible(ControlContract.MAJOR, min, max, offered, required - ControlReferences.CAPABILITY) || !offered.containsAll(required)) throw Reject(Code.E_CAPABILITY)
            }
            Kind.HELLO_ACK -> {
                p.keysExactly("hello_id", "hello_digest", "selected", "boot_id")
                p.id("hello_id"); p.hash("hello_digest"); p.id("boot_id")
                if (p.caps("selected") !in setOf(baseline, baseline + ControlReferences.CAPABILITY)) throw Reject(Code.E_CAPABILITY)
            }
            Kind.LEASE_REQUEST -> {
                p.keysExactly("scope", "mode")
                val mode = p.oneOf("mode", setOf("CLAIM", "RENEW"))
                val s = p["scope"].obj(); scope(s, claim = mode == "CLAIM")
            }
            Kind.LEASE_GRANT -> {
                p.keysExactly("scope", "request_id", "request_digest", "ttl_ms")
                scope(p["scope"].obj()); p.id("request_id"); p.hash("request_digest"); p.num("ttl_ms", 1, ControlContract.MAX_LEASE_MS)
            }
            Kind.COMMAND -> {
                val command = p.oneOf("command", commands)
                val keys = setOf("scope", "command") + when (command) {
                    "STOP" -> setOf("change_to")
                    "REVISE" -> setOf("change_to", "revision_ref")
                    else -> emptySet()
                }
                requireSchema(p.keys == keys)
                val s = p["scope"].obj(); scope(s, allowZero = true)
                if (command == "STOP" || command == "REVISE") {
                    val prior = s.num(if (command == "STOP") "stop_epoch" else "task_revision")
                    requireSchema(p.num("change_to") > prior)
                }
                if (command == "REVISE") p.id("revision_ref")
            }
            Kind.COMMAND_ACK -> {
                p.keysExactly("scope", "command", "command_id", "command_digest", "device_seq", "stage")
                scope(p["scope"].obj(), allowZero = true); p.id("command_id"); p.hash("command_digest"); p.num("device_seq")
                val command = p.oneOf("command", commands)
                p.oneOf("stage", if (command == "STOP") setOf("RECEIVED_DURABLE", "FENCED", "CONFIRMED") else setOf("RECEIVED_DURABLE", "APPLIED"))
            }
            Kind.ACTION_RECEIPT -> {
                val state = p.oneOf("state", ControlContract.Action.entries.map { it.name }.toSet())
                val evidence = state in setOf("NOT_DISPATCHED", "VERIFIED_EFFECT", "VERIFIED_NO_EFFECT")
                requireSchema(p.keys == setOf("fence", "action_id", "device_seq", "state", "record_ref") + if (evidence) setOf("evidence_ref") else emptySet())
                validateFence(p["fence"].obj())
                p.id("action_id"); p.num("device_seq"); p.id("record_ref"); if (evidence) p.id("evidence_ref")
            }
            Kind.OBSERVATION_REF -> {
                p.keysExactly("fence", "geometry_revision", "record_ref", "observation_digest")
                validateFence(p["fence"].obj()); p.num("geometry_revision"); p.id("record_ref"); p.hash("observation_digest")
            }
            Kind.STEP_PROPOSAL -> {
                p.keysExactly("fence", "geometry_revision", "step_id", "proposal_id", "observation_digest", "revision_digest", "verb", "target_ref")
                validateFence(p["fence"].obj()); p.num("geometry_revision"); p.id("step_id"); p.id("proposal_id")
                p.hash("observation_digest"); p.hash("revision_digest"); p.oneOf("verb", ControlReferences.verbs); p.id("target_ref")
            }
            Kind.REVISION_REF -> {
                p.keysExactly("scope", "revision_ref", "revision_digest", "acceptance_digest")
                scope(p["scope"].obj(), allowZero = true); p.id("revision_ref"); p.hash("revision_digest"); p.hash("acceptance_digest")
            }
            Kind.EVENT_ACK -> {
                p.keysExactly("tenant_id", "device_id", "boot_id", "service_epoch", "through_seq", "prefix_digest")
                p.id("tenant_id"); requireSchema(p.str("tenant_id") !in setOf("default", "global")); p.id("device_id"); p.id("boot_id")
                p.num("service_epoch"); val seq = p.num("through_seq", 0); p.hash("prefix_digest")
                requireSchema((seq == 0L) == (p.str("prefix_digest") == ControlReferences.EMPTY_PREFIX))
            }
            Kind.ERROR -> {
                p.keysExactly("related_id", "code"); p.id("related_id"); p.oneOf("code", Code.entries.map { it.name }.toSet())
            }
        }
    }
    private fun validateFence(f: Map<String, Any>) {
        requireSchema(f.keys == fullFenceKeys)
        scope(f.filterKeys { it in scopeKeys }); for (k in listOf("policy_epoch", "inference_epoch", "privacy_epoch")) f.num(k)
        f.id("observation_id"); f.hash("scope_digest")
    }
    private fun scope(s: Map<String, Any>, claim: Boolean = false, allowZero: Boolean = false) {
        requireSchema(s.keys == scopeKeys)
        for (k in listOf("tenant_id", "device_id", "task_id", "boot_id")) s.id(k)
        requireSchema(s.str("tenant_id") !in setOf("default", "global"))
        for (k in listOf("service_epoch", "task_revision", "auth_epoch", "stop_epoch")) s.num(k)
        if (claim) s.num("lease_epoch", 0, 0) else s.num("lease_epoch", if (allowZero) 0 else 1)
    }
    @Suppress("UNCHECKED_CAST")
    private fun Any?.obj(): Map<String, Any> = this as? Map<String, Any> ?: schema()
    private fun Map<String, Any>.keysExactly(vararg names: String) = requireSchema(keys == names.toSet())
    private fun Map<String, Any>.str(k: String): String = this[k] as? String ?: schema()
    private fun Map<String, Any>.id(k: String): String = str(k).also { requireSchema(idPattern.matches(it)) }
    private fun Map<String, Any>.hash(k: String) = requireSchema(hashPattern.matches(str(k)))
    private fun Map<String, Any>.num(k: String, min: Long = 1, max: Long = ControlContract.MAX_COUNTER): Long =
        (this[k] as? Long ?: schema()).also { requireSchema(it in min..max) }
    private fun Map<String, Any>.oneOf(k: String, allowed: Set<String>) = str(k).also { requireSchema(it in allowed) }
    private fun Map<String, Any>.caps(k: String): Set<String> {
        val list = this[k] as? List<*> ?: schema()
        requireSchema(list.size <= 32 && list.all { it is String && capPattern.matches(it) })
        val set = list.filterIsInstance<String>().toSet(); requireSchema(set.size == list.size); return set
    }
    private fun canonical(v: Any): String = when (v) {
        is String -> "\"$v\""
        is Long -> v.toString()
        is List<*> -> v.joinToString(",", "[", "]") { canonical(it ?: schema()) }
        is Map<*, *> -> v.entries.sortedBy { it.key as String }.joinToString(",", "{", "}") { canonical(it.key as String) + ":" + canonical(it.value ?: schema()) }
        else -> schema()
    }
    private class Parser(private val s: String) {
        private var i = 0
        private fun ws() { while (i < s.length && s[i] in " \t\r\n") i++ }
        private fun take(c: Char): Boolean { ws(); if (i < s.length && s[i] == c) { i++; return true }; return false }
        private fun need(c: Char) { if (!take(c)) syntax() }
        fun parse(): Any { val v = value(0); ws(); if (i != s.length) syntax(); return v }
        private fun string(): String {
            need('"'); val start = i
            while (i < s.length && s[i] != '"') { if (s[i] !in ' '..'~' || i - start >= 96) syntax(); i++ }
            if (i == s.length) syntax(); return s.substring(start, i++)
        }
        private fun value(depth: Int): Any {
            ws(); if (depth > 5 || i >= s.length) syntax()
            return when (s[i]) {
                '{' -> { i++; val m = linkedMapOf<String, Any>(); if (!take('}')) {
                    do { val k = string(); if (k in m || m.size >= 32) syntax(); need(':'); m[k] = value(depth + 1) } while (take(',')); need('}')
                }; m }
                '[' -> { i++; val a = mutableListOf<Any>(); if (!take(']')) {
                    do { if (a.size >= 32) syntax(); a.add(value(depth + 1)) } while (take(',')); need(']')
                }; a }
                '"' -> string()
                in '0'..'9' -> { val start = i; while (i < s.length && s[i] in '0'..'9') i++
                    val n = s.substring(start, i); if (n.length > 1 && n[0] == '0') syntax()
                    n.toLongOrNull()?.takeIf { it <= ControlContract.MAX_COUNTER } ?: syntax() }
                else -> syntax()
            }
        }
    }

    enum class AckStage { NONE, RECEIVED_DURABLE, APPLIED, FENCED, CONFIRMED }
    /** Only shape/order. Durable facts and exact command digest must be checked separately. */
    fun canAdvanceAck(command: String, from: AckStage, to: AckStage): Boolean =
        command in commands && when (from) {
            AckStage.NONE -> to == AckStage.RECEIVED_DURABLE
            AckStage.RECEIVED_DURABLE -> to == if (command == "STOP") AckStage.FENCED else AckStage.APPLIED
            AckStage.FENCED -> command == "STOP" && to == AckStage.CONFIRMED
            else -> false
        }

    // All inputs below are trusted local/transaction facts, not fields accepted from the wire.
    enum class Cause { ADMITTED, HOLD, USER_READMITTED, RECONCILE_REQUIRED, RECONCILED_READMITTED, COMPLETION_VERIFIED, TERMINAL_FAILURE, PLATFORM_BLOCKED, STOP_CONFIRMED }
    fun canAdvancePhase(from: ControlContract.Phase, to: ControlContract.Phase, cause: Cause, stop: ControlContract.Stop, unresolved: Boolean): Boolean {
        val terminal = setOf(ControlContract.Phase.SUCCEEDED, ControlContract.Phase.FAILED, ControlContract.Phase.CANCELLED, ControlContract.Phase.BLOCKED_PLATFORM)
        val waits = setOf(ControlContract.Phase.WAIT_CONTROL, ControlContract.Phase.WAIT_MODEL, ControlContract.Phase.WAIT_UNLOCK,
            ControlContract.Phase.WAIT_CAPTURE_CONSENT, ControlContract.Phase.WAIT_USER, ControlContract.Phase.WAIT_PERMISSION)
        if (from == to || from in terminal) return false
        if (to == ControlContract.Phase.CANCELLED) return stop == ControlContract.Stop.STOP_CONFIRMED && cause == Cause.STOP_CONFIRMED
        if (stop != ControlContract.Stop.OPEN) return false
        if (to == ControlContract.Phase.WAIT_RECONCILE) return unresolved && cause == Cause.RECONCILE_REQUIRED
        if (unresolved) return false
        return when (to) {
            ControlContract.Phase.RUNNING -> when (from) {
                ControlContract.Phase.WAIT_RECONCILE -> cause == Cause.RECONCILED_READMITTED
                ControlContract.Phase.WAIT_USER, ControlContract.Phase.WAIT_PERMISSION -> cause == Cause.USER_READMITTED
                else -> (from == ControlContract.Phase.QUEUED || from in waits) && cause == Cause.ADMITTED
            }
            in waits -> (from == ControlContract.Phase.QUEUED || from == ControlContract.Phase.RUNNING) && cause == Cause.HOLD
            ControlContract.Phase.SUCCEEDED -> from == ControlContract.Phase.RUNNING && cause == Cause.COMPLETION_VERIFIED
            ControlContract.Phase.FAILED -> cause == Cause.TERMINAL_FAILURE
            ControlContract.Phase.BLOCKED_PLATFORM -> cause == Cause.PLATFORM_BLOCKED
            else -> false
        }
    }
}
