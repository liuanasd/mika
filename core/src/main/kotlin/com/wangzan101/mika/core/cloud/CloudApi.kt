package com.wangzan101.mika.core.cloud

import com.wangzan101.mika.core.model.HttpSupport
import com.wangzan101.mika.core.model.ModelError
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

@Serializable
data class CloudDevice(
    @SerialName("device_id") val id: String,
    @SerialName("remaining_tasks") val remaining: Int,
    @SerialName("daily_quota") val quota: Int,
    @SerialName("knowledge_capability") val knowledgeCapability: Boolean = false,
)

@Serializable
data class CloudActivation(
    @SerialName("device_token") val token: String,
    @SerialName("device_id") val id: String,
    @SerialName("remaining_tasks") val remaining: Int,
    @SerialName("daily_quota") val quota: Int,
) {
    fun device() = CloudDevice(id, remaining, quota)
    override fun toString() = "CloudActivation(id=$id)"
}

@Serializable
data class CloudAssignment(
    @SerialName("task_id") val taskId: String,
    val input: String = "",
    val workflow: CloudWorkflow,
    val status: String = "",
)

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
    fun isValid() = ID.matches(taskId) && ID.matches(workflowId) && workflowVersion > 0 && status in STATUSES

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
    private val sessionCurrent: () -> Boolean,
) {
    constructor(
        fingerprint: String,
        clientVersion: Int,
        token: () -> String?,
        base: String = DEFAULT_BASE,
        http: OkHttpClient = OkHttpClient(),
    ) : this(fingerprint, clientVersion, token, Network(base, http), { true })

    private class Network(base: String, http: OkHttpClient) {
        val origin = base.toHttpUrl().also { require(it.isHttps && it.encodedPath == "/") }
        val transport = http.newBuilder().cache(null).followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(55, TimeUnit.SECONDS).readTimeout(50, TimeUnit.SECONDS).build()
        // Only inference uses this private, zero-idle pool. Scoped views reuse the same clients.
        val stepTransport = transport.forCloudStep()
        // Do not allow an optional privacy operation to occupy an unbounded
        // exchange. Check even decompressed/chunked responses before string().
        val decisionTransport = transport.newBuilder()
            .callTimeout(7, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val response = chain.proceed(chain.request())
                try {
                    if (response.peekBody(2_049L).use { it.contentLength() > 2_048L }) {
                        throw IOException("KNOWLEDGE_RESPONSE_TOO_LARGE")
                    }
                    response
                } catch (e: IOException) {
                    response.close()
                    throw e
                }
            }.build()
    }

    private val wire = CloudWorkflow.wire

    /** Narrow the parent session for a caller. Predicates compose; a child cannot replace the credential. */
    fun restrictedTo(stillCurrent: () -> Boolean): CloudApi =
        CloudApi(fingerprint, clientVersion, token, network) { sessionCurrent() && stillCurrent() }

    private fun requireCurrentSession() {
        if (!sessionCurrent()) throw CloudHttpError(401, "DEVICE_IDENTITY_CHANGED")
    }

    suspend fun redeem(invite: String): CloudActivation = read("auth/redeem", buildJsonObject {
        put("invite_code", invite.trim())
        put("device_fingerprint", fingerprint)
        put("client_version_code", clientVersion)
    }, auth = false)

    /** 不用邀请码登记设备，拿到免费额度；同一设备重复登记返回原设备。 */
    suspend fun register(): CloudActivation = read("auth/register", buildJsonObject {
        put("device_fingerprint", fingerprint)
        put("client_version_code", clientVersion)
    }, auth = false)

    /** 已登记设备提交邀请码增加额度。 */
    suspend fun topUp(invite: String): CloudDevice = topUp(invite, null)

    suspend fun topUp(invite: String, expectedDeviceToken: String?): CloudDevice =
        read("auth/topup", buildJsonObject {
            put("invite_code", invite.trim())
        }, expectedDeviceToken = expectedDeviceToken)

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

    suspend fun latest(): CloudOta = read("app/latest", auth = false)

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
    suspend fun dispatchIntent(input: String, requestId: String = newRequestId(), dashboardEntry: Boolean = false): CloudTaskReceipt? {
        require(clientVersion >= GENERAL_MIN_VERSION && validIntent(input))
        val body = exchange("tasks/dispatch", buildJsonObject {
            put("request_id", requestId)
            put("input", input)
        }, dashboardEntry = dashboardEntry) ?: return null
        return runCatching { wire.decodeFromString<CloudTaskReceipt>(body) }.getOrNull()?.takeIf { it.isValid() }
    }

    /** Accept only a matching cancellation receipt, not a generic 2xx or another task's status. */
    suspend fun cancelTask(taskId: String) {
        require(CloudTaskReceipt.ID.matches(taskId))
        val body = read<JsonObject>("tasks/state", buildJsonObject { put("task_id", taskId); put("status", "CANCELLED") })
        check(body["task_id"] == JsonPrimitive(taskId) && body["status"] == JsonPrimitive("CANCELLED"))
    }

    /** Explicit privacy UI only. GET capability and challenge must use one live credential. */
    suspend fun knowledgeChallenge(
        taskId: String,
        purpose: KnowledgePurpose,
        choice: KnowledgeChoice,
        keyId: String,
        decisionId: String,
        targetVersion: String? = null,
    ): KnowledgeChallenge {
        val payload = KnowledgeChallenge.request(taskId, purpose, choice, keyId, decisionId, targetVersion)
        val bound = knowledgeCredential()
        if (!device(bound).knowledgeCapability) throw CloudHttpError(403, "KNOWLEDGE_DECISION_UNAVAILABLE")
        val response = knowledgePost(payload, bound)
        return KnowledgeChallenge.receive(
            response, taskId, purpose, choice, keyId, decisionId, targetVersion, bound, fingerprint,
        )
    }

    /** Never queue, sign, auto-retry or infer a user decision in this transport. */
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
        return wire.parseToJsonElement(raw) as JsonObject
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
    suspend fun taskStatus(taskId: String): CloudTaskReceipt {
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
        return wire.decodeFromString<CloudTaskReceipt>(body).also { require(it.isValid() && it.taskId == taskId) }
    }

    suspend fun claim(requestId: String): CloudAssignment? = claim(requestId, null)

    suspend fun claim(requestId: String, expectedDeviceToken: String?): CloudAssignment? {
        val body = exchange("tasks/claim", buildJsonObject { put("request_id", requestId) },
            expectedDeviceToken = expectedDeviceToken) ?: return null
        return decodeLegacyClaim(body)
    }

    suspend fun setPaused(taskId: String, paused: Boolean, guardEvent: CloudGuardEvent? = null) {
        require(CloudTaskReceipt.ID.matches(taskId))
        val status = if (paused) "PAUSED_FOR_HUMAN" else "RUNNING"
        val body = read<JsonObject>("tasks/state", buildJsonObject {
            put("task_id", taskId)
            put("status", status)
            if (guardEvent != null) {
                // Do not silently downgrade an invalid button hold to a generic
                // one and then tell the runtime its evidence was delivered.
                require(paused && CloudTaskReceipt.publicEvent(guardEvent) && guardEvent.targetResource != null &&
                    guardEvent.verdict == "PAUSED_FOR_HUMAN")
                put("guard_event", wire.encodeToJsonElement(CloudGuardEvent.serializer(), guardEvent))
            }
        })
        check(body["task_id"] == JsonPrimitive(taskId) && body["status"] == JsonPrimitive(status))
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

    private suspend inline fun <reified T> read(path: String, payload: JsonObject? = null, auth: Boolean = true,
        expectedDeviceToken: String? = null): T =
        wire.decodeFromString(checkNotNull(exchange(path, payload, auth, expectedDeviceToken = expectedDeviceToken)))

    private suspend fun exchange(path: String, payload: JsonObject?, auth: Boolean = true, taskId: String? = null, dashboardEntry: Boolean = false, expectedDeviceToken: String? = null, knowledge: Boolean = false): String? {
        requireCurrentSession()
        val url = network.origin.newBuilder().addPathSegments("api/v1/$path")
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
        val negotiate = auth && path == "auth/device" && clientVersion >= SCOPED_MIN_VERSION &&
            network.origin == DEFAULT_BASE.toHttpUrl()
        if (knowledge) {
            check(auth && expectedDeviceToken != null && path == "telemetry/feedback" &&
                payload != null && payload.size == 1 && payload["knowledge_decision"] is JsonObject)
        }
        if (knowledge || negotiate) request.header("X-Mika-Knowledge", "decision_v1")
        if (payload != null) {
            val encoded = wire.encodeToString(payload)
            if (knowledge) require(encoded.toByteArray(Charsets.UTF_8).size <= 2_048)
            request.post(encoded.toRequestBody(JSON))
        }
        val isStep = path == "agent/step"
        if (isStep) request.header("Connection", "close")
        val prepared = request.build()
        // A request already handed to the OS cannot be recalled by these checks. Never consume a stale reply.
        requireCurrentSession()
        val transport = when {
            isStep -> network.stepTransport
            knowledge || negotiate -> network.decisionTransport
            else -> network.transport
        }
        val response = HttpSupport.execute(transport, prepared)
        requireCurrentSession()
        if (auth && token() != credential) {
            throw CloudHttpError(401, "DEVICE_IDENTITY_CHANGED")
        }
        requireCurrentSession()
        if (response.status in 200..299 && when (path) {
                "tasks/state", "tasks/status" -> response.status != 200
                "telemetry/feedback" -> response.status != 200 && (knowledge || response.status != 202)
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
        const val MAX_INTENT = 320
        fun validIntent(input: String): Boolean = input.isNotBlank() && input.codePointCount(0, input.length) <= MAX_INTENT &&
            !input.contains('\u0000')
        const val DEFAULT_BASE = "https://mika.152.32.201.122.sslip.io:8091"
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val ERROR = Regex("[A-Z0-9_]{1,60}")
        fun newRequestId(): String = UUID.randomUUID().toString()
    }
}
