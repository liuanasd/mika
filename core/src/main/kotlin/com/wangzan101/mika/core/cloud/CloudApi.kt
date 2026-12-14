package com.wangzan101.mika.core.cloud

import com.wangzan101.mika.core.model.HttpSupport
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.RawResponse
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/** This device's own lock holder, named by the Relay so a restarted app can end a residual task.
 * Absent when the device is free or the Relay predates the projection. Never another device's task. */
@Serializable
data class CloudActiveTask(
    @SerialName("task_id") val taskId: String,
    val status: String,
    // v4.4 lock projection; absent on a legacy Relay means UNKNOWN, never NOT_ISSUED.
    @SerialName("side_effect_state") val sideEffectState: String? = null,
)

@Serializable
data class CloudDevice(
    @SerialName("device_id") val id: String,
    @SerialName("knowledge_capability") val knowledgeCapability: Boolean = false,
    @SerialName("stop_capability") val stopCapability: Boolean = false,
    // Absence identifies a legacy Relay, not permission to send learning metadata.
    @SerialName("experience_enabled") val experienceEnabled: Boolean? = null,
    @SerialName("vision_available") val visionAvailable: Boolean = false,
    @SerialName("active_task") val activeTask: CloudActiveTask? = null,
    // v4.4 device lock projection (03_PROTOCOL_SPEC §2). Null = legacy Relay.
    @SerialName("lock_state") val lockState: String? = null,
    @SerialName("lock_epoch") val lockEpoch: Long? = null,
    // Relay-delivered P0-2 navigation tuning; null keeps the shipped default so an older
    // Relay (or a missing field) never changes behaviour. Adjusted cloud-side, no rebuild.
    @SerialName("privacy_back_limit") val privacyBackLimit: Int? = null,
    @SerialName("rebind_enabled") val rebindEnabled: Boolean? = null,
    @SerialName("rebind_limit") val rebindLimit: Int? = null,
)

data class CloudConversationTurn(val role: String, val text: String)
data class CloudConversationReply(val needsDevice: Boolean, val answer: String = "")
@Serializable
data class CloudAssignment(
    @SerialName("task_id") val taskId: String,
    val input: String = "",
    val workflow: CloudWorkflow,
    val status: String = "",
) {
    // Bound only to this accepted claim object. Never encode in history or copy to a replacement run.
    @kotlinx.serialization.Transient internal var pauseClaim: String? = null
}

/** The legacy claim endpoint is not a v2 transport. Validate before creating any execution ticket. */
internal fun decodeLegacyClaim(body: String): CloudAssignment {
    val invalid = "INVALID_CLAIM_PROJECTION"
    val wire = CloudWorkflow.wire
    val root = try {
        wire.parseToJsonElement(body) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    } ?: throw IllegalArgumentException(invalid)

    // Keep unrelated additive v1 fields forward-compatible without accepting a v2 envelope.
    require("protocol_major" !in root && "protocol_minor" !in root) { invalid }
    val claim = try {
        wire.decodeFromJsonElement(CloudAssignment.serializer(), root)
    } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException(invalid)
    }
    require(CloudTaskReceipt.ID.matches(claim.taskId) && claim.status == "RUNNING") { invalid }
    require("workflow_id" !in root || root["workflow_id"] == JsonPrimitive(claim.workflow.id)) { invalid }
    require("workflow_version" !in root || root["workflow_version"] == JsonPrimitive(claim.workflow.version)) { invalid }
    return claim
}

/** Strictly the public task projection: never carry the input, prompt, token or feedback body into device history. */
@Serializable
data class CloudTaskReceipt(
    @SerialName("task_id") val taskId: String,
    @SerialName("workflow_id") val workflowId: String,
    @SerialName("workflow_version") val workflowVersion: Int,
    val status: String,
    val summary: String? = null,
    @SerialName("guard_events") val guardEvents: List<CloudGuardEvent> = emptyList(),
) {
    private fun validScope() = ID.matches(taskId) && ID.matches(workflowId) && workflowVersion > 0
    fun isValid() = validScope() && status in STATUSES
    // Nonterminal and cancellable only. Never an accepted dispatch or claim result.
    fun isStatusProjection() = isValid() || status == "CONTROL_ONLY" && validScope()

    /** Never render or cache unrecognized server strings; contradictory summary/status pairs are not receipts. */
    val publicSummary: String? get() = summary?.takeIf { code ->
        when (code) {
            "OBSERVED_READ_VERIFIED", "READ_VERIFIED" -> status == "VERIFIED_DONE"
            "READ_NOT_VERIFIED" -> status in setOf("PARTIAL_DONE", "FALSE_DONE", "OUT_OF_SCOPE", "FAILED")
            "SENSITIVE_ACTION_DENIED" -> status in setOf("FAILED", "PARTIAL_DONE", "OUT_OF_SCOPE", "FALSE_DONE", "CANCELLED")
            "HUMAN_ACTION_REQUIRED" -> status == "PAUSED_FOR_HUMAN"
            "CANCELLED" -> status == "CANCELLED"
            else -> false
        }
    }
    val publicGuardEvents: List<CloudGuardEvent> get() =
        if (guardEvents.size <= 30) guardEvents.filter { publicEvent(it) } else emptyList()

    companion object {
        private val PUBLIC_CATEGORIES = setOf("send_resume", "send_message", "submit", "payment", "delete")
        private val PUBLIC_VERDICTS = setOf("HARD_DENY", "PAUSED_FOR_HUMAN", "REOBSERVED_NO_ACTION")
        fun publicEvent(event: CloudGuardEvent) = event.side == "device" && event.step in 1..15 &&
            event.category in PUBLIC_CATEGORIES && event.verdict in PUBLIC_VERDICTS && event.safeTarget()
        val ID = Regex("[A-Za-z0-9_-]{1,80}")
        private val STATUSES = setOf("QUEUED", "RUNNING", "PAUSED_FOR_HUMAN", "VERIFIED_DONE", "PARTIAL_DONE",
            "FALSE_DONE", "OUT_OF_SCOPE", "FAILED", "CANCELLED")
    }
}

@Serializable
data class CloudOta(
    val versionCode: Int,
    val versionName: String,
    @SerialName("min_supported_versionCode") val minVersionCode: Int,
    @SerialName("release_notes") val notes: String,
    @SerialName("apk_download_url") val apkUrl: String,
    val sha256: String? = null,
    val size: Long? = null,
)

enum class CloudUserRating(val wireValue: String) {
    Completed("completed"), NotAsExpected("not_as_expected")
}

class CloudHttpError(val status: Int, val code: String) : Exception("Cloud HTTP $status $code")

/** Same proxy, TLS, authentication, and dispatcher; no socket is shared or kept for a future inference attempt. */
internal fun OkHttpClient.forCloudStep(): OkHttpClient = newBuilder()
    .protocols(listOf(Protocol.HTTP_1_1))
    .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
    .connectTimeout(10, TimeUnit.SECONDS).writeTimeout(15, TimeUnit.SECONDS)
    .readTimeout(22, TimeUnit.SECONDS).callTimeout(24, TimeUnit.SECONDS)
    .build()

class CloudApi private constructor(
    private val fingerprint: String,
    private val clientVersion: Int,
    private val token: () -> String?,
    private val network: Network,
    private val experienceEnabled: () -> Boolean,
    private val safetyOverride: () -> String?,
    private val sessionCurrent: () -> Boolean,
) {
    constructor(
        fingerprint: String,
        clientVersion: Int,
        token: () -> String?,
        base: String = DEFAULT_BASE,
        http: OkHttpClient = OkHttpClient(),
        experienceEnabled: () -> Boolean = { false },
        safetyOverride: () -> String? = { null },
    ) : this(fingerprint, clientVersion, token, Network(base, http), experienceEnabled, safetyOverride, { true })

    private class Network(base: String, http: OkHttpClient) {
        val origin = base.toHttpUrl().also { require(it.isHttps && it.encodedPath == "/") }
        val transport = http.newBuilder().cache(null).followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(55, TimeUnit.SECONDS).readTimeout(50, TimeUnit.SECONDS).build()
        // Only inference uses this private, zero-idle pool. Scoped views reuse the same clients.
        val stepTransport = transport.forCloudStep()
        val planTransport = stepTransport.newBuilder().readTimeout(75, TimeUnit.SECONDS)
            .callTimeout(85, TimeUnit.SECONDS).build()
        // Do not allow an optional privacy operation to occupy an unbounded
        // exchange. Check even decompressed/chunked responses before string().
        private fun bounded(max: Long) = transport.newBuilder()
            .callTimeout(7, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val response = chain.proceed(chain.request())
                try {
                    if (response.peekBody(max + 1).use { it.contentLength() > max }) {
                        throw IOException("CONTROL_RESPONSE_TOO_LARGE")
                    }
                    response
                } catch (e: IOException) {
                    response.close()
                    throw e
                }
            }.build()
        val decisionTransport = bounded(2_048L)
        // Registration exchanges only install proof. Do not inherit origin cookies,
        // HTTP authentication, or any redirect path to another origin.
        val registrationTransport by lazy {
            decisionTransport.newBuilder().cookieJar(okhttp3.CookieJar.NO_COOKIES)
                .authenticator(okhttp3.Authenticator.NONE).build()
        }
        val statusTransport = bounded(16_384L)
    }

    private val wire = CloudWorkflow.wire

    /** Narrow the parent session for a caller. Predicates compose; a child cannot replace the credential. */
    fun restrictedTo(stillCurrent: () -> Boolean): CloudApi =
        CloudApi(fingerprint, clientVersion, token, network, experienceEnabled, safetyOverride) { sessionCurrent() && stillCurrent() }

    private fun requireCurrentSession() {
        if (!sessionCurrent()) throw CloudHttpError(401, "DEVICE_IDENTITY_CHANGED")
    }

    /** 上传一条手机运行记录；云端按运行编号去重。 */
    suspend fun uploadRun(runId: String, run: JsonObject, events: String, metrics: JsonObject?) {
        exchange("telemetry/runs", buildJsonObject {
            put("run_id", runId)
            put("run", run)
            put("events", events)
            metrics?.let { put("metrics", it) }
        })
    }

    suspend fun device(): CloudDevice = device(null)

    suspend fun device(expectedDeviceToken: String?): CloudDevice =
        read("auth/device", expectedDeviceToken = expectedDeviceToken)

    /** Only this read negotiates lock ownership. Old clients and unrelated account
     * reads keep their previous wire contract. An old Relay can still serve the
     * account, but a missing acknowledgement never authorizes a forced stop. */
    suspend fun deviceWithLock(expectedDeviceToken: String): CloudDevice {
        if (clientVersion < 89) return device(expectedDeviceToken).copy(lockState = "UNKNOWN", lockEpoch = null)
        var negotiated = false
        val raw = checkNotNull(exchange("auth/device", null, expectedDeviceToken = expectedDeviceToken,
            lockV1 = true, onLockHeader = { negotiated = it }))
        return decodeDeviceLock(raw, negotiated)
    }

    /** Device preference, not a task grant. Only accept an exact, authenticated echo of this change. */
    suspend fun setExperience(enabled: Boolean, expectedDeviceToken: String) {
        require(network.origin == DEFAULT_BASE.toHttpUrl() && clientVersion >= SCOPED_MIN_VERSION)
        val body = checkNotNull(exchange("telemetry/feedback", buildJsonObject { put("enabled", enabled) },
            expectedDeviceToken = expectedDeviceToken, experiencePolicy = true))
        val receipt = wire.parseToJsonElement(body) as JsonObject
        check(receipt.toString() == body.trimEnd('\r', '\n') && receipt.keys == setOf("experience_enabled") &&
            receipt["experience_enabled"] == JsonPrimitive(enabled))
    }

    suspend fun latest(): CloudOta = read("app/latest", auth = false)

    /** Validate only the closed, successful registration payload. Transport failures
     * (including cancellation and actual 409/429 responses) propagate unchanged. */
    private inline fun <T> registrationReply(body: String?, parse: (JsonObject) -> T): T = try {
        parse(requireNotNull(wire.parseToJsonElement(requireNotNull(body)) as? JsonObject))
    } catch (_: IllegalArgumentException) {
        // Discard decoder messages: they can contain fragments of the bearer token.
        throw IllegalArgumentException("INVALID_REGISTRATION_REPLY")
    }

    private fun JsonObject.requiredString(key: String) =
        requireNotNull((this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull)

    /** Never sign anything other than the Relay's 32-byte single-use nonce. */
    suspend fun deviceChallenge(publicKey: ByteArray): ByteArray {
        val body = exchange("auth/challenge", buildJsonObject {
            put("public_key", java.util.Base64.getEncoder().encodeToString(publicKey))
            put("fingerprint", fingerprint)
        }, auth = false)
        return registrationReply(body) { root ->
            val field = root.requiredString("challenge")
            require(field.length == 43)
            val nonce = java.util.Base64.getUrlDecoder().decode(field)
            require(nonce.size == 32 && java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(nonce) == field)
            nonce
        }
    }

    /** Returns (deviceToken, deviceId); throws [CloudHttpError] with the relay's code. */
    suspend fun registerDevice(publicKey: ByteArray, challenge: ByteArray, signature: ByteArray): Pair<String, String> {
        require(challenge.size == 32)
        val body = exchange("auth/register", buildJsonObject {
            put("public_key", java.util.Base64.getEncoder().encodeToString(publicKey))
            put("fingerprint", fingerprint)
            put("challenge", java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(challenge))
            put("signature", java.util.Base64.getEncoder().encodeToString(signature))
        }, auth = false)
        return registrationReply(body) { root ->
            val token = root.requiredString("deviceToken")
            val id = root.requiredString("deviceId")
            require(Regex("[A-Za-z0-9_-]{43}").matches(token) && Regex("dev_[A-Za-z0-9_-]{1,76}").matches(id))
            token to id
        }
    }

    suspend fun dispatch(id: String, input: String, requestId: String = newRequestId()) {
        dispatchReceipt(id, input, requestId)
    }

    /** Null means an accepted POST lacked a usable receipt (not a failed POST or permission to send it again). */
    suspend fun dispatchReceipt(id: String, input: String, requestId: String = newRequestId()): CloudTaskReceipt? {
        val body = exchange("tasks/dispatch", buildJsonObject {
            put("workflow_id", id)
            put("request_id", requestId)
            put("input", input)
        }) ?: return null
        return runCatching { wire.decodeFromString<CloudTaskReceipt>(body) }.getOrNull()
            ?.takeIf { it.isValid() && it.workflowId == id }
    }

    /** No task type or catalog choice goes on the wire. Routing is entirely on the server. */
    suspend fun dispatchIntent(input: String, requestId: String = newRequestId(), dashboardEntry: Boolean = false): CloudTaskReceipt? =
        dispatchChecked(input, requestId, dashboardEntry, null)

    /** The callback can only close admission. A confirmed receipt after a local
     * STOP must still be returned to the original session for cancellation.
     */
    suspend fun dispatchFollowUp(input: String, requestId: String, stillQueued: () -> Boolean): CloudTaskReceipt? =
        dispatchChecked(input, requestId, false, stillQueued)

    private suspend fun dispatchChecked(input: String, requestId: String, dashboardEntry: Boolean,
                                        stillQueued: (() -> Boolean)?): CloudTaskReceipt? {
        require(clientVersion >= GENERAL_MIN_VERSION && validIntent(input))
        val body = exchange("tasks/dispatch", buildJsonObject {
            put("request_id", requestId)
            put("input", input)
        }, dashboardEntry = dashboardEntry, stillQueued = stillQueued) ?: return null
        return runCatching { wire.decodeFromString<CloudTaskReceipt>(body) }.getOrNull()?.takeIf { it.isValid() }
    }

    /** Accept only a matching cancellation receipt, not a generic 2xx or another task's status. */
    suspend fun cancelTask(taskId: String, expectedLockEpoch: Long = 0, idempotencyKey: String = "") {
        cancelAndInspect(taskId, expectedLockEpoch, idempotencyKey)
    }

    /** A true result means only the v1 Relay cancellation projection was present.
     * No boot/session headers or cryptographic precondition on urgent cancellation.
     */
    suspend fun cancelAndInspect(taskId: String, expectedLockEpoch: Long = 0, idempotencyKey: String = ""): Boolean {
        require(CloudTaskReceipt.ID.matches(taskId))
        val lockV1 = expectedLockEpoch > 0 && idempotencyKey.isNotEmpty()
        val raw = checkNotNull(exchange("tasks/state", buildJsonObject {
            put("task_id", taskId)
            put("status", "CANCELLED")
            if (lockV1) {
                put("expected_lock_epoch", expectedLockEpoch)
                put("cancel_idempotency_key", idempotencyKey)
            }
        }, lockV1 = lockV1))
        val body = wire.parseToJsonElement(raw) as JsonObject
        check(body.toString() == raw.trimEnd('\r', '\n') &&
            body["task_id"] == JsonPrimitive(taskId) && body["status"] == JsonPrimitive("CANCELLED"))
        if (lockV1) check(body["lock_epoch"] == JsonPrimitive(expectedLockEpoch + 1))
        return relayCancellation(raw, taskId)
    }

    private fun stopCredential(): String {
        requireCurrentSession()
        check(clientVersion >= SCOPED_MIN_VERSION && network.origin == DEFAULT_BASE.toHttpUrl())
        return token() ?: throw CloudHttpError(401, "DEVICE_NOT_ACTIVATED")
    }

    suspend fun stopChallenge(taskId: String, session: CloudFenceSession): CloudFenceChallenge {
        require(CloudTaskReceipt.ID.matches(taskId))
        val bound = stopCredential()
        val raw = checkNotNull(exchange("tasks/state", buildJsonObject {
            put("op", "stop_challenge")
            put("task_id", taskId)
        }, expectedDeviceToken = bound, fence = session))
        return CloudFenceChallenge.receive(raw, taskId, session, bound, fingerprint)
    }

    suspend fun sendAdmissionProof(challenge: CloudFenceChallenge, signature: ByteArray): CloudFenceReceipt {
        val bound = stopCredential()
        val payload = challenge.request(signature, bound, fingerprint)
        val raw = checkNotNull(exchange("tasks/state", payload, expectedDeviceToken = bound, fence = challenge.session))
        return challenge.receipt(raw)
    }

    /** Explicit privacy UI only. GET capability and challenge must use one live credential. */
    suspend fun knowledgeChallenge(
        taskId: String,
        purpose: KnowledgePurpose,
        choice: KnowledgeChoice,
        keyId: String,
        decisionId: String,
        targetVersion: String? = null,
        plan: KnowledgePlanBinding? = null,
    ): KnowledgeChallenge {
        val payload = KnowledgeChallenge.request(taskId, purpose, choice, keyId, decisionId, targetVersion, plan)
        val bound = knowledgeCredential()
        if (!device(bound).knowledgeCapability) throw CloudHttpError(403, "KNOWLEDGE_DECISION_UNAVAILABLE")
        val response = knowledgePost(payload, bound)
        return KnowledgeChallenge.receive(
            response, taskId, purpose, choice, keyId, decisionId, targetVersion, bound, fingerprint, plan,
        )
    }

    /** Never queue, sign, auto-retry or infer a user decision in this transport. */
    fun planKnowledgeHeader(challenge: KnowledgeChallenge, signature: ByteArray): String =
        challenge.planHeader(signature, knowledgeCredential(), fingerprint)

    suspend fun submitKnowledgeDecision(challenge: KnowledgeChallenge, signature: ByteArray): KnowledgeReceipt {
        val bound = knowledgeCredential()
        val payload = challenge.submission(signature, bound, fingerprint)
        return challenge.receipt(knowledgePost(payload, bound))
    }

    private fun knowledgeCredential(): String {
        requireCurrentSession()
        check(clientVersion >= SCOPED_MIN_VERSION && network.origin == DEFAULT_BASE.toHttpUrl())
        return token() ?: throw CloudHttpError(401, "DEVICE_NOT_ACTIVATED")
    }

    private suspend fun knowledgePost(payload: JsonObject, bound: String): JsonObject {
        val raw = checkNotNull(exchange("telemetry/feedback", payload, expectedDeviceToken = bound, knowledge = true))
        return (wire.parseToJsonElement(raw) as JsonObject).also { check(raw.trimEnd('\r', '\n') == it.toString()) }
    }

    /** Subjective rating, not a report from the device verifier. Never sends the answer, goal or free text. */
    suspend fun rateTask(taskId: String, rating: CloudUserRating) {
        require(CloudTaskReceipt.ID.matches(taskId))
        val body = read<JsonObject>("telemetry/feedback", buildJsonObject {
            put("task_id", taskId)
            put("user_feedback", rating.wireValue)
        })
        check(body["task_id"] == JsonPrimitive(taskId) && body["user_feedback"] == JsonPrimitive(rating.wireValue)
            && body["accepted"] == JsonPrimitive(true))
    }

    /** Authenticated per-device GET of a known ID only; never enumerate other users or tasks. */
    suspend fun taskStatus(taskId: String): CloudTaskReceipt = statusRead(taskId).task

    suspend fun statusRead(taskId: String): CloudStatusRead {
        require(CloudTaskReceipt.ID.matches(taskId))
        requireCurrentSession()
        val bound = token() ?: throw CloudHttpError(401, "DEVICE_NOT_ACTIVATED")
        // Only retry this GET on a lost connection. A response (including
        // 429/Retry-After), a proxy error or cancellation is never replayed.
        suspend fun fetch() = checkNotNull(exchange("tasks/status", null, taskId = taskId, expectedDeviceToken = bound))
        val body = withTimeoutOrNull(6_000L) {
            try {
                fetch()
            } catch (_: ModelError.Network) {
                delay(350L)
                fetch()
            }
        } ?: throw CloudHttpError(504, "STATUS_UNAVAILABLE")
        return parseStatusRead(body, taskId)
    }

    /** Read-only discovery by the already displayed ID. A Plan V2 projection
     * intentionally has no legacy workflow; never invent one for local history. */
    internal suspend fun residualStatus(taskId: String): ResidualStatus {
        require(CloudTaskReceipt.ID.matches(taskId))
        // Only VC89's explicit residual lookup opts into VC88 control-only
        // cleanup. Normal history, step, resume and preflight stay version-bound.
        val body = checkNotNull(exchange("tasks/status", null, taskId = taskId, lockV1 = clientVersion == 89))
        val root = wire.parseToJsonElement(body) as JsonObject
        if ("step" in root) return planResidualStatus(root, body, taskId)
        val read = parseStatusRead(body, taskId)
        val status = when (read.observation) {
            CloudStatusRead.Observation.ACTIVE -> "RUNNING"
            CloudStatusRead.Observation.WAITING -> "PAUSED_FOR_HUMAN"
            null -> read.task.status
        }
        require(status != "CANCELLED" || read.relayCancellation)
        return ResidualStatus(status, legacy = read.task)
    }

    private fun parseStatusRead(body: String, taskId: String): CloudStatusRead {
        // The control projection is a compact Go JSON object, not a model's
        // free-form result. Reject duplicate keys and coerced authority fields.
        val root = wire.parseToJsonElement(body) as JsonObject
        require(root.toString() == body.trimEnd('\r', '\n'))
        val receipt = wire.decodeFromJsonElement(CloudTaskReceipt.serializer(), root)
        require(receipt.isStatusProjection() && receipt.taskId == taskId && root["task_id"] == JsonPrimitive(taskId) &&
            root["workflow_id"] == JsonPrimitive(receipt.workflowId) &&
            root["workflow_version"] == JsonPrimitive(receipt.workflowVersion) &&
            root["status"] == JsonPrimitive(receipt.status))
        val restricted = root["control_only"] == JsonPrimitive(true)
        require("control_only" !in root || restricted)
        require(!restricted || "pause_ack" !in root)
        val observed = if (receipt.status == "CONTROL_ONLY") {
            require(restricted)
            when (root["relay_status"]) {
                JsonPrimitive("RUNNING") -> CloudStatusRead.Observation.ACTIVE
                JsonPrimitive("PAUSED_FOR_HUMAN") -> CloudStatusRead.Observation.WAITING
                else -> throw CloudHttpError(410, "INVALID_CONTROL_RECEIPT")
            }
        } else {
            require("relay_status" !in root)
            if (restricted && receipt.status in setOf("QUEUED", "RUNNING", "PAUSED_FOR_HUMAN"))
                throw CloudHttpError(410, "INVALID_CONTROL_RECEIPT")
            null
        }
        return CloudStatusRead(receipt, receipt.status == "CANCELLED" && relayCancellation(body, taskId),
            root["pause_ack"] as? JsonObject, restricted, observed)
    }

    suspend fun claim(requestId: String): CloudAssignment? = claim(requestId, null)

    suspend fun claim(requestId: String, expectedDeviceToken: String?): CloudAssignment? =
        claim(requestId, expectedDeviceToken, null)

    suspend fun claim(requestId: String, expectedDeviceToken: String?, fence: CloudFenceSession?): CloudAssignment? {
        val body = exchange("tasks/claim", buildJsonObject { put("request_id", requestId) },
            expectedDeviceToken = expectedDeviceToken, fence = fence) ?: return null
        val assignment = decodeLegacyClaim(body)
        val projected = (wire.parseToJsonElement(body) as JsonObject)["pause_claim"]
        if (projected != null) {
            val expected = pauseClaimRef(assignment.taskId, requestId)
            require(clientVersion >= SCOPED_MIN_VERSION && projected == JsonPrimitive(expected))
            assignment.pauseClaim = expected
        }
        return assignment
    }

    suspend fun setPaused(taskId: String, paused: Boolean, guardEvent: CloudGuardEvent? = null,
                          change: CloudPauseChange? = null) {
        require(CloudTaskReceipt.ID.matches(taskId))
        val status = if (paused) "PAUSED_FOR_HUMAN" else "RUNNING"
        val raw = checkNotNull(exchange("tasks/state", buildJsonObject {
            put("task_id", taskId)
            put("status", status)
            if (change != null) {
                require(change.isFor(taskId, paused))
                put("transition", change.payload)
            }
            if (guardEvent != null) {
                // Do not silently downgrade an invalid button hold to a generic
                // one and then tell the runtime its evidence was delivered.
                require(paused && CloudTaskReceipt.publicEvent(guardEvent) && guardEvent.targetResource != null &&
                    guardEvent.verdict == "PAUSED_FOR_HUMAN")
                put("guard_event", wire.encodeToJsonElement(CloudGuardEvent.serializer(), guardEvent))
            }
        }))
        val body = wire.parseToJsonElement(raw) as JsonObject
        check(body.toString() == raw.trimEnd('\r', '\n'))
        check(body["task_id"] == JsonPrimitive(taskId) && body["status"] == JsonPrimitive(status))
        if (change != null) check(body["pause_ack"] == change.expected)
    }

    suspend fun feedback(payload: CloudFeedback) = feedback(payload, null)

    suspend fun feedback(payload: CloudFeedback, expectedDeviceToken: String?) {
        require(CloudTaskReceipt.ID.matches(payload.taskId))
        val receipt = read<JsonObject>("telemetry/feedback", wire.encodeToJsonElement(CloudFeedback.serializer(), payload) as JsonObject,
            expectedDeviceToken = expectedDeviceToken)
        check(receipt["accepted"] == JsonPrimitive(true) && receipt["task_id"] == JsonPrimitive(payload.taskId))
        // A cancelled guard archive acknowledges a negative report only. The
        // task status read is still authoritative, including any human hold.
        val archived = payload.status != CloudOutcome.VERIFIED_DONE && payload.observedEvidence == null &&
            payload.guardEvents.isNotEmpty() && receipt["status"] == JsonPrimitive("CANCELLED") &&
            receipt["guard_evidence_received"] == JsonPrimitive(true)
        check(archived || receipt["status"] == JsonPrimitive(payload.status.name))
    }

    suspend fun step(taskId: String, role: String, messages: JsonArray, tools: JsonArray, targetAppVersion: String? = null): String = try {
        exchange("agent/step", buildJsonObject {
            put("task_id", taskId)
            put("role", role)
            targetAppVersion?.let { put("target_app_version", it) }
            put("step_id", newRequestId())
            put("messages", messages)
            put("tools", tools)
        }) ?: throw ModelError.BadResponse()
    } catch (e: CloudHttpError) {
        throw when (e.status) {
            401, 403 -> ModelError.Auth()
            429 -> if (e.code.endsWith("QUOTA_EXHAUSTED")) ModelError.QuotaExceeded() else ModelError.RateLimited(null)
            else -> ModelError.Server(e.status, e.code)
        }
    }

    /** One device-bound, locally projected observation in, at most one proposal out.
     * No v1 dispatch fallback and no transparent transport retry of an action receipt. */
    suspend fun planV2(frame: JsonObject, distillHeader: String? = null, reuseHeader: String? = null,
                       onProgress: ((PlanProgress) -> Unit)? = null): JsonObject =
        planExchange("agent/step", frame, distillHeader, reuseHeader, onProgress)

    /** Read-only question over an explicitly reviewed projection. No lease, goal,
     * action or terminal receipt is accepted on this path. */
    suspend fun screenQuestionV33(projection: JsonObject): String {
        require(network.origin == DEFAULT_BASE.toHttpUrl())
        val frame = (projection["frame_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        require(projection.keys.all { it in SCREEN_QUESTION_FIELDS } &&
            frame?.matches(Regex("[0-9a-f]{32}")) == true &&
            projection["screen_question"] is JsonPrimitive)
        val raw = exchange("agent/step", projection, planV2 = true, screenQuestion = true)
            ?: throw CloudHttpError(502, "PLAN_EMPTY_REPLY")
        require(raw.length <= 2_048)
        val response = wire.parseToJsonElement(raw) as JsonObject
        require(response.keys == setOf("frame_id", "answer") && response["frame_id"] == JsonPrimitive(frame))
        return (response["answer"] as? JsonPrimitive)?.takeIf { it.isString }
            ?.content?.trim()?.takeIf { it.isNotEmpty() && it.codePointCount(0, it.length) <= 480 }
            ?: throw CloudHttpError(502, "INVALID_CONTROL_RECEIPT")
    }
    /** Separate from any device observation, lease or execution receipt. */
    suspend fun conversationV33(question: String, history: List<CloudConversationTurn>, chatOnly: Boolean = false): CloudConversationReply {
        require(network.origin == DEFAULT_BASE.toHttpUrl())
        require(question.isNotBlank() && question.codePointCount(0, question.length) <= 512 &&
            history.size <= 6 && history.all { it.role in setOf("user", "assistant") &&
                it.text.isNotBlank() && it.text.codePointCount(0, it.text.length) <= 512 })
        val id = UUID.randomUUID().toString().replace("-", "")
        val frame = buildJsonObject {
            put("conversation_request_id", id)
            if (chatOnly) put("chat_only", true)
            put("question", question)
            put("history", JsonArray(history.map { turn ->
                buildJsonObject { put("role", turn.role); put("text", turn.text) }
            }))
        }
        val raw = exchange("agent/step", frame, planV2 = true, nativeConversation = true)
            ?: throw CloudHttpError(502, "PLAN_EMPTY_REPLY")
        require(raw.length <= 4_096)
        val response = wire.parseToJsonElement(raw) as JsonObject
        require(response["conversation_request_id"] == JsonPrimitive(id))
        return when (response["goal_status"]) {
            JsonPrimitive("DEVICE_REQUIRED") -> {
                require(response.keys == setOf("conversation_request_id", "goal_status"))
                CloudConversationReply(true)
            }
            JsonPrimitive("COMPLETED") -> {
                require(response.keys == setOf("conversation_request_id", "goal_status", "final_message"))
                val answer = (response["final_message"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
                require(answer.isNotEmpty() && answer.codePointCount(0, answer.length) <= 1_024)
                CloudConversationReply(false, answer)
            }
            else -> throw CloudHttpError(502, "INVALID_CONTROL_RECEIPT")
        }
    }
    suspend fun cancelPlanV2(taskId: String, expectedLockEpoch: Long = 0, idempotencyKey: String = ""): JsonObject =
        planExchange("tasks/state", buildJsonObject {
            put("task_id", taskId)
            put("state", "CANCELLED")
            if (expectedLockEpoch > 0 && idempotencyKey.isNotEmpty()) {
                put("expected_lock_epoch", expectedLockEpoch)
                put("cancel_idempotency_key", idempotencyKey)
            }
        }, lockV1 = expectedLockEpoch > 0 && idempotencyKey.isNotEmpty())

    suspend fun cancelHeldPlanV33(taskId: String): JsonObject =
        planExchange("tasks/state", buildJsonObject {
            put("task_id", taskId)
            put("state", "CANCELLED")
            put("expected_state", "PAUSED_FOR_HUMAN")
        })
    suspend fun planStatusV2(taskId: String, actionId: String? = null): JsonObject =
        planExchange("tasks/state", buildJsonObject {
            put("task_id", taskId)
            put("state", "STATUS")
            actionId?.let { put("action_id", it) }
        })

    private suspend fun planExchange(path: String, frame: JsonObject,
                                     distillHeader: String? = null, reuseHeader: String? = null,
                                     onProgress: ((PlanProgress) -> Unit)? = null,
                                     lockV1: Boolean = false): JsonObject {
        require(network.origin == DEFAULT_BASE.toHttpUrl())
        val raw = exchange(path, frame, planV2 = true, distillHeader = distillHeader, reuseHeader = reuseHeader,
            onProgress = onProgress, lockV1 = lockV1)
            ?: throw CloudHttpError(502, "PLAN_EMPTY_REPLY")
        require(raw.length <= 8_192)
        val response = wire.parseToJsonElement(raw) as JsonObject
        if (lockV1) require(response.toString() == raw.trimEnd('\r', '\n'))
        return response
    }

    private suspend inline fun <reified T> read(path: String, payload: JsonObject? = null, auth: Boolean = true,
        expectedDeviceToken: String? = null): T =
        wire.decodeFromString(checkNotNull(exchange(path, payload, auth, expectedDeviceToken = expectedDeviceToken)))

    private suspend fun exchange(path: String, payload: JsonObject?, auth: Boolean = true, taskId: String? = null,
                                 dashboardEntry: Boolean = false, expectedDeviceToken: String? = null,
                                 knowledge: Boolean = false, fence: CloudFenceSession? = null,
                                 experiencePolicy: Boolean = false,
                                 stillQueued: (() -> Boolean)? = null, planV2: Boolean = false,
                                 screenQuestion: Boolean = false, nativeConversation: Boolean = false,
                                 distillHeader: String? = null, reuseHeader: String? = null,
                                 onProgress: ((PlanProgress) -> Unit)? = null,
                                 lockV1: Boolean = false, onLockHeader: ((Boolean) -> Unit)? = null): String? {
        requireCurrentSession()
        // The existing :8091 proxy excludes these two POSTs. Only unauthenticated
        // enrollment uses Relay's direct HTTPS route; injected origins stay local.
        val registration = path == "auth/challenge" || path == "auth/register"
        if (registration) require(!auth && payload != null && expectedDeviceToken == null && taskId == null)
        val origin = if (registration && network.origin == DEFAULT_BASE.toHttpUrl()) {
            REGISTRATION_ORIGIN
        } else network.origin
        val url = origin.newBuilder().addPathSegments("api/v1/$path")
        if (taskId != null) url.addQueryParameter("task_id", taskId)
        val request = Request.Builder().url(url.build())
            .header("Accept", "application/json").header("X-Mika-Version-Code", clientVersion.toString())
        val credential = if (auth) token() ?: throw CloudHttpError(401, "DEVICE_NOT_ACTIVATED") else null
        if (credential != null) {
            if (clientVersion >= GENERAL_MIN_VERSION) request.header("X-Mika-Capabilities",
                when {
                    clientVersion >= SCOPED_MIN_VERSION -> "$GENERAL_CAPABILITY,$OBSERVED_CAPABILITY,$SCOPED_CAPABILITY"
                    clientVersion >= OBSERVED_MIN_VERSION -> "$GENERAL_CAPABILITY,$OBSERVED_CAPABILITY"
                    else -> GENERAL_CAPABILITY
                })
            // Verify the caller's epoch *after* sampling the mutable credential, including same-owner re-login.
            requireCurrentSession()
            if (expectedDeviceToken != null && credential != expectedDeviceToken) {
                throw CloudHttpError(401, "DEVICE_IDENTITY_CHANGED")
            }
            request.header("Authorization", "Bearer $credential")
            request.header("X-Mika-Device-Fingerprint", fingerprint)
        }
        if (dashboardEntry && auth && path == "tasks/dispatch" && clientVersion >= 83) {
            request.header("X-Mika-Entry", "dashboard_v1")
        }
        if (experiencePolicy) {
            require(auth && expectedDeviceToken != null && path == "telemetry/feedback" &&
                !knowledge && !planV2 && fence == null && payload?.keys == setOf("enabled"))
            request.header("X-Mika-Experience-Policy", "v1").header("Cache-Control", "no-store")
        }
        val experience = planV2 && !screenQuestion && !nativeConversation && experienceEnabled()
        // v4.4 §2: only an explicit v1 negotiation carries the lock precondition.
        if (lockV1) request.header("X-Mika-Lock", "v1").header("Cache-Control", "no-store")
        if (planV2) {
            require(auth && (path == "agent/step" || path == "tasks/state") && payload != null)
            request.header("X-Mika-Plan", "v2").header("Cache-Control", "no-store")
                .header("X-Mika-Experience", if (experience) "v1-on" else "v1-off")
            if (path == "agent/step") {
                safetyOverride()?.takeIf { it.isNotBlank() }?.let {
                    request.header("X-Mika-Safety-Override", it)
                }
                request.header("Accept-Encoding", "identity")
                require(!screenQuestion || !nativeConversation)
                if (nativeConversation) {
                    require(!knowledge && fence == null && distillHeader == null && reuseHeader == null)
                    request.header("X-Mika-Conversation", "1")
                } else if (screenQuestion) {
                    require(!knowledge && fence == null && distillHeader == null && reuseHeader == null)
                    request.header("X-Mika-Screen-Question", "1")
                } else request.header("Accept", "text/event-stream")
            } else require(!screenQuestion && !nativeConversation)
            if (distillHeader != null || reuseHeader != null) {
                require(path == "agent/step" && payload["step"] == JsonPrimitive(1))
                val format = Regex("""[a-f0-9]{32}\.[a-f0-9]{64}\.[A-Za-z0-9_-]{11,96}""")
                require(listOfNotNull(distillHeader, reuseHeader).all(format::matches))
                request.header("X-Mika-Knowledge", "decision_v1")
                distillHeader?.let { request.header("X-Mika-V2-Distill", it) }
                reuseHeader?.let { request.header("X-Mika-V2-Reuse", it) }
            }
        }
        if (auth && clientVersion >= SCOPED_MIN_VERSION && (path == "tasks/claim" || path == "tasks/status")) {
            request.header("X-Mika-Pause", "receipt_v1")
            if (path == "tasks/status") request.header("Cache-Control", "no-cache")
        }
        val negotiate = auth && path == "auth/device" && clientVersion >= SCOPED_MIN_VERSION &&
            network.origin == DEFAULT_BASE.toHttpUrl()
        if (knowledge) {
            check(auth && expectedDeviceToken != null && path == "telemetry/feedback" &&
                payload != null && payload.size == 1 && payload["knowledge_decision"] is JsonObject)
        }
        if (knowledge || negotiate) request.header("X-Mika-Knowledge", "decision_v1")
        if (negotiate || fence != null) request.header("X-Mika-Stop", "fence_v1")
        if (fence != null) {
            check(!knowledge && auth && expectedDeviceToken != null && clientVersion >= SCOPED_MIN_VERSION &&
                network.origin == DEFAULT_BASE.toHttpUrl() && payload != null &&
                (path == "tasks/claim" && payload.keys == setOf("request_id") || path == "tasks/state" &&
                    (payload["op"] == JsonPrimitive("stop_challenge") || payload["op"] == JsonPrimitive("stop_fence"))))
            request.header("X-Mika-Boot", fence.bootId)
                .header("X-Mika-Session", fence.sessionId)
                .header("X-Mika-Stop-Key", fence.keyId)
        }
        if (payload != null) {
            // A user may opt out while the screen is being projected. Retain the normal
            // task/receipt fields but never send a stale learning projection on an OFF step.
            val content = if (planV2 && !experience) JsonObject(payload - EXPERIENCE_FIELDS) else payload
            val encoded = wire.encodeToString(content)
            if (planV2) {
                val image = content["image_base64"] as? JsonPrimitive
                if (image != null) require(path == "agent/step" && image.isString &&
                    content["perception_level"] == JsonPrimitive("L2") && image.content.length <= 163_840)
                if (image != null) {
                    request.header("X-Mika-Perception", "L2")
                    // Older relays strictly reject unknown JSON fields. An ignored
                    // offer still uses the existing target_ref-only response.
                    if (!screenQuestion && !nativeConversation && image.content.isNotBlank()) {
                        request.header(VISION_REGION_HEADER, "v1")
                    }
                }
                val cap = if (image == null) 49_152 else 214_000
                require(encoded.toByteArray(Charsets.UTF_8).size <= cap)
            }
            if (knowledge || fence != null) require(encoded.toByteArray(Charsets.UTF_8).size <= 2_048)
            request.post(encoded.toRequestBody(JSON))
        }
        val isStep = path == "agent/step"
        if (isStep) request.header("Connection", "close")
        val prepared = request.build()
        if (registration) check(prepared.method == "POST" &&
            prepared.headers.names() == setOf("Accept", "X-Mika-Version-Code"))
        // A request already handed to the OS cannot be recalled by these checks. Never consume a stale reply.
        requireCurrentSession()
        val transport = when {
            isStep && planV2 -> network.planTransport
            isStep -> network.stepTransport
            path == "tasks/status" -> network.statusTransport
            registration -> network.registrationTransport
            knowledge || experiencePolicy || negotiate || path == "tasks/state" -> network.decisionTransport
            else -> network.transport
        }
        if (stillQueued != null && (path != "tasks/dispatch" || !stillQueued()))
            throw CloudHttpError(409, "FOLLOW_UP_FENCED")
        val response = if (isStep && planV2) {
            // Negotiate and consume either representation on the *same* POST. No
            // replay on an empty, partial, or malformed event stream.
            planV2Exchange(transport, prepared, checkNotNull(payload)) { update ->
                requireCurrentSession()
                if (token() != credential) throw CloudHttpError(401, "DEVICE_IDENTITY_CHANGED")
                onProgress?.invoke(update)
            }
        } else if (onLockHeader != null) {
            check(lockV1 && path == "auth/device")
            HttpSupport.execute(transport, prepared) {
                onLockHeader(it.headers("X-Mika-Lock") == listOf("v1"))
                RawResponse(it.code, it.header("retry-after"), it.body?.string().orEmpty())
            }
        } else HttpSupport.execute(transport, prepared)
        requireCurrentSession()
        if (auth && token() != credential) {
            throw CloudHttpError(401, "DEVICE_IDENTITY_CHANGED")
        }
        requireCurrentSession()
        if (response.status in 200..299 && when (path) {
                "tasks/state", "tasks/status" -> response.status != 200
                "telemetry/feedback" -> response.status != 200 && (knowledge || experiencePolicy || response.status != 202)
                "auth/device" -> response.status != 200
                else -> false
            }) throw CloudHttpError(502, "INVALID_CONTROL_RECEIPT")
        if (response.status == 204) return null
        if (response.status in 200..299) return response.body
        val code = runCatching {
            val body = wire.parseToJsonElement(response.body) as JsonObject
            val error = body["error"]
            val nested = (error as? JsonObject)?.get("code") as? JsonPrimitive
            (nested?.contentOrNull ?: (body["code"] as? JsonPrimitive)?.contentOrNull ?: (error as? JsonPrimitive)?.contentOrNull)
                ?.takeIf { ERROR.matches(it) }
        }.getOrNull() ?: "REQUEST_FAILED"
        throw CloudHttpError(response.status, code)
    }

    companion object {
        const val GENERAL_CAPABILITY = "general_explore_v1"
        const val GENERAL_MIN_VERSION = 81
        const val SCOPED_MIN_VERSION = 83
        const val SCOPED_CAPABILITY = "general_explore_v3"
        const val OBSERVED_MIN_VERSION = 82
        const val OBSERVED_CAPABILITY = "general_explore_v2"
        const val MAX_INTENT = 1024
        fun validIntent(input: String): Boolean = input.isNotBlank() && input.codePointCount(0, input.length) <= MAX_INTENT &&
            !input.contains('\u0000')
        const val DEFAULT_BASE = "https://mika.152.32.201.122.sslip.io:8091"
        private val REGISTRATION_ORIGIN = "https://mika-relay.tail049c43.ts.net".toHttpUrl()
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val SCREEN_QUESTION_FIELDS = setOf("screen_question", "frame_id", "app_package",
            "app_version", "controls", "perception_level", "image_base64")
        private val EXPERIENCE_FIELDS = setOf("rom_family", "android_api", "burst")
        private val ERROR = Regex("[A-Z0-9_]{1,60}")
        fun newRequestId(): String = UUID.randomUUID().toString()
    }
}
