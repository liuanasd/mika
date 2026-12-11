package com.wangzan101.mika.core.controlcontract

import java.security.MessageDigest

/** Isolated reference/ordering helpers. None of these methods grants execution or validates real evidence. */
object ControlReferences {
    const val CAPABILITY = "refs_v1"
    val EMPTY_PREFIX = "0".repeat(64)
    val verbs: Set<String> get() = setOf("OBSERVE", "OPEN_APP", "SEMANTIC_CLICK", "SCROLL", "BACK")
    private val id = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,95}")
    private val hash = Regex("[0-9a-f]{64}")
    private val pkg = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
    private fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.US_ASCII)).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun counter(n: Long) = n in 1..ControlContract.MAX_COUNTER
    enum class Peer { DEVICE, CLOUD }
    fun allowsDirection(kind: ControlWire.Kind, sender: Peer, refsSelected: Boolean): Boolean = when (kind) {
        ControlWire.Kind.HELLO, ControlWire.Kind.HELLO_ACK, ControlWire.Kind.ERROR -> true
        ControlWire.Kind.LEASE_REQUEST, ControlWire.Kind.COMMAND_ACK, ControlWire.Kind.ACTION_RECEIPT -> sender == Peer.DEVICE
        ControlWire.Kind.LEASE_GRANT, ControlWire.Kind.COMMAND -> sender == Peer.CLOUD
        ControlWire.Kind.OBSERVATION_REF -> refsSelected && sender == Peer.DEVICE
        ControlWire.Kind.STEP_PROPOSAL, ControlWire.Kind.REVISION_REF, ControlWire.Kind.EVENT_ACK -> refsSelected && sender == Peer.CLOUD
    }
    // Inputs come from the two validated HELLOs, not from a self-asserted ACK.
    fun selectRefs(localOffered: Set<String>, peerOffered: Set<String>): Boolean = CAPABILITY in localOffered && CAPABILITY in peerOffered

    enum class Profile { BASE_ONLY, REFS_SELECTED, INCOMPATIBLE }
    /** Both HELLOs must have passed wire validation. ACK must equal the selected capability set. */
    fun negotiateProfile(localOffered: Set<String>, localRequired: Set<String>, peerOffered: Set<String>, peerRequired: Set<String>): Profile {
        val base = ControlContract.requiredCapabilities
        val selected = if (selectRefs(localOffered, peerOffered)) base + CAPABILITY else base
        if (!localOffered.containsAll(selected) || !peerOffered.containsAll(selected) ||
            !selected.containsAll(localRequired) || !selected.containsAll(peerRequired)) return Profile.INCOMPATIBLE
        return if (CAPABILITY in selected) Profile.REFS_SELECTED else Profile.BASE_ONLY
    }

    data class ScopeManifest(val tenantId: String, val deviceId: String, val taskId: String,
        val taskRevision: Long, val authEpoch: Long, val policyEpoch: Long, val acceptanceDigest: String,
        val packages: List<String>, val allowedVerbs: List<String>)
    /** For a trusted, already authorized manifest only. Digest is not a permit. */
    fun scopeDigest(m: ScopeManifest): String? {
        if (!listOf(m.tenantId, m.deviceId, m.taskId).all(id::matches) || m.tenantId in setOf("default", "global") ||
            !listOf(m.taskRevision, m.authEpoch, m.policyEpoch).all(::counter) || !hash.matches(m.acceptanceDigest) ||
            m.packages.size !in 1..32 || m.packages.distinct().size != m.packages.size || !m.packages.all { it.length <= 96 && pkg.matches(it) } ||
            m.allowedVerbs.size !in 1..verbs.size || m.allowedVerbs.distinct().size != m.allowedVerbs.size || !verbs.containsAll(m.allowedVerbs)) return null
        // ASCII fields exclude newline/comma; fixed order, sorted sets, domain separated.
        return sha(listOf("mika-scope-v1", m.tenantId, m.deviceId, m.taskId, m.taskRevision, m.authEpoch,
            m.policyEpoch, m.acceptanceDigest, m.packages.sorted().joinToString(","), m.allowedVerbs.sorted().joinToString(",")).joinToString("\n"))
    }
    data class Cursor(val seq: Long, val prefix: String) {
        fun valid() = seq in 0..ControlContract.MAX_COUNTER && hash.matches(prefix) && ((seq == 0L) == (prefix == EMPTY_PREFIX))
    }
    enum class EventDecision { NEXT, DUPLICATE, GAP, CONFLICT, LOOKUP_REQUIRED, INVALID }
    /** storedHash is a trusted durable lookup for exactly seq, never an incoming claim. */
    fun classifyEvent(cursor: Cursor, seq: Long, eventHash: String, storedHash: String?): EventDecision {
        if (!cursor.valid() || !counter(seq) || !hash.matches(eventHash) || (storedHash != null && !hash.matches(storedHash))) return EventDecision.INVALID
        if (seq <= cursor.seq) return if (storedHash == null) EventDecision.LOOKUP_REQUIRED else if (storedHash == eventHash) EventDecision.DUPLICATE else EventDecision.CONFLICT
        if (storedHash != null) return EventDecision.CONFLICT
        return if (seq == cursor.seq + 1) EventDecision.NEXT else EventDecision.GAP
    }
    fun nextPrefix(cursor: Cursor, seq: Long, eventHash: String): Cursor? =
        if (classifyEvent(cursor, seq, eventHash, null) != EventDecision.NEXT) null
        else Cursor(seq, sha("mika-event-v1\n${cursor.prefix}\n$seq\n$eventHash"))
    /** expectedPrefix must come from the sender's durable prefix at ack.seq. */
    fun acceptsAck(prior: Cursor, sentThrough: Long, ack: Cursor, expectedPrefix: String): Boolean =
        prior.valid() && ack.valid() && sentThrough in prior.seq..ControlContract.MAX_COUNTER && ack.seq in prior.seq..sentThrough &&
            hash.matches(expectedPrefix) && ack.prefix == expectedPrefix && (ack.seq != prior.seq || ack.prefix == prior.prefix)
}
