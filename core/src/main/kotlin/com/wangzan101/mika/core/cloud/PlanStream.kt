package com.wangzan101.mika.core.cloud

import com.wangzan101.mika.core.model.HttpSupport
import com.wangzan101.mika.core.model.RawResponse
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.EOFException

/** Display metadata only. actionType is just a public verb, never a proposal,
 * target or argument. A non-empty goalStatus marks the result envelope. */
data class PlanProgress(
    val step: Int, val stageLabel: String, val thoughtSummary: String,
    val goalStatus: String = "", val actionType: String = "",
    val webSearchStatus: String = "", val modelSummary: Boolean = false,
)

internal const val VISION_REGION_HEADER = "X-Mika-Vision-Region"
private const val MAX_PACKET_BYTES = 32_768L
private const val MAX_STREAM_BYTES = 96_000
private val publicLabel = Regex("[一-鿿A-Za-z0-9]{2,16}")
private val publicSummary = Regex("[^\\p{Cc}\\p{Cf}]{1,360}")
private val publicStatus = Regex("CONTINUE|COMPLETED|NEED_USER|FAILED")
private val publicAction = Regex("open_app|tap|double_tap|long_press|swipe|drag|multi_touch|input_text|scroll|back|home|wait|observe|finish|fail")

private fun JsonObject.publicString(key: String, pattern: Regex) =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(pattern::matches)

// Progress events may carry server-owned phase updates (including deep research
// and multi-AI collaboration) or model-authored natural Chinese chain-of-thought.
internal fun JsonObject.planProgress(index: Int): PlanProgress? {
    val stage = publicString("stage_label", publicLabel) ?: return null
    val summary = if (stage == "深度探索") {
        if ("summary_source" in this) return null
        val expected = when (this["web_search_status"]) {
            JsonPrimitive("searching") -> "云端深度探索中（1/3），正在拆分查证目标。"
            JsonPrimitive("fetching") -> "云端深度探索中（2/3），正在交叉查证公开资料。"
            null -> "云端深度探索中（3/3），正在汇总可用线索。"
            else -> return null
        }
        if (this["thought_summary"] != JsonPrimitive(expected)) return null
        expected
    } else publicString("thought_summary", publicSummary) ?: return null
    val search = publicString("web_search_status", Regex("searching|fetching|found|unavailable"))
    return PlanProgress(index, stage, summary, webSearchStatus = search.orEmpty(),
        modelSummary = this["summary_source"] == JsonPrimitive("model"))
}

/**
 * Only a result event for this submission can carry a plan. The outer status,
 * action and final_message are presentation fields, never evidence or authority.
 * The existing engine rebinds the inner proposal to the exact live frame before
 * it can be used. A progress event (including a partial one) is never a receipt.
 */
internal suspend fun planV2Exchange(
    http: OkHttpClient, req: Request, frame: JsonObject, progress: (PlanProgress) -> Unit,
): RawResponse = HttpSupport.execute(http, req) { response ->
    val source = response.body?.source() ?: throw CloudHttpError(502, "PLAN_EMPTY_REPLY")
    // HTTP-only negotiation applies to this physical request, not an earlier
    // device status or stream. Absence keeps legacy refs valid, never boxes.
    fun checkRegion(result: JsonObject) {
        if ("vision_region" in result &&
            (req.headers(VISION_REGION_HEADER) != listOf("v1") ||
                response.headers(VISION_REGION_HEADER) != listOf("v1"))) {
            throw CloudHttpError(502, "VISION_REGION_NOT_NEGOTIATED")
        }
    }
    val retryAfter = response.header("Retry-After")
    val contentType = response.header("Content-Type").orEmpty().substringBefore(';').trim()
    if (!response.isSuccessful || !contentType.equals("text/event-stream", ignoreCase = true)) {
        // Old servers and errors raised before switching to SSE use JSON. Bound
        // chunked as well as fixed-size bodies before allocating a String.
        if (source.request(MAX_PACKET_BYTES + 1)) throw CloudHttpError(502, "PLAN_REPLY_TOO_LARGE")
        val body = source.readUtf8()
        if (response.isSuccessful && body.isNotBlank()) {
            checkRegion(CloudWorkflow.wire.parseToJsonElement(body) as JsonObject)
        }
        return@execute RawResponse(response.code, retryAfter, body)
    }
    val index = requireNotNull((frame["step"] as? JsonPrimitive)?.intOrNull)
    var event = ""
    val data = StringBuilder()
    var bytes = 0
    var lines = 0
    while (!source.exhausted()) {
        val line = source.readUtf8LineStrict(MAX_PACKET_BYTES)
        bytes += line.toByteArray().size + 1
        if (++lines > 512 || bytes > MAX_STREAM_BYTES) throw CloudHttpError(502, "PLAN_STREAM_TOO_LARGE")
        when {
            line.startsWith(':') -> continue // Relay heartbeat, never step progress.
            line.startsWith("event:") -> event = line.substringAfter(':').trim()
            line.startsWith("data:") -> {
                if (data.isNotEmpty()) data.append('\n')
                data.append(line.substringAfter(':').removePrefix(" "))
                if (data.length > MAX_PACKET_BYTES) throw CloudHttpError(502, "PLAN_PACKET_TOO_LARGE")
            }
            line.isEmpty() -> {
                val kind = event
                event = ""
                if (data.isEmpty()) continue
                val body = data.toString()
                data.clear()
                if (kind !in setOf("progress", "result", "error")) continue
                val payload = CloudWorkflow.wire.parseToJsonElement(body) as JsonObject
                if (kind == "error") {
                    // Preserve the JSON error shape so status handling, explicit
                    // checkpoint recovery and provider refusal behave identically.
                    val status = (payload["http_status"] as? JsonPrimitive)?.intOrNull
                    require(status != null && status in 400..599)
                    val retry = (payload["retry_after_seconds"] as? JsonPrimitive)?.intOrNull
                    return@execute RawResponse(status, retry?.takeIf { it >= 0 }?.toString(), body)
                }
                require(payload["step_index"] == JsonPrimitive(index))
                if (kind == "result") {
                    val result = payload["result"] as JsonObject
                    checkRegion(result)
                    require(result["task_id"] == frame["task_id"] && result["step"] == frame["step"])
                    val stage = payload.publicString("stage_label", publicLabel)
                    val status = payload.publicString("goal_status", publicStatus)
                    val action = payload.publicString("action", publicAction)
                    if (stage != null && status != null && payload["action"] == result["action_type"] &&
                        ("action" !in payload || action != null)) {
                        progress(PlanProgress(index, stage, "", status, action.orEmpty()))
                    }
                    return@execute RawResponse(response.code, retryAfter, result.toString())
                }
                payload.planProgress(index)?.let(progress)
            }
        }
    }
    // A cut stream is not permission to replay the POST. Only the original
    // status-based recovery protocol may authorize a fresh observation.
    throw EOFException("PLAN_STREAM_INCOMPLETE")
}
