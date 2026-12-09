package com.wangzan101.mika.core.tool

import com.wangzan101.mika.core.prompt.Feedback
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val PHONE_ACTION_TIMEOUT = "action_dispatch_timeout"

internal fun okObj(b: JsonObjectBuilder.() -> Unit) = buildJsonObject { put("ok", true); b() }
internal fun ok(b: JsonObjectBuilder.() -> Unit) = ToolExecution(okObj(b))

internal fun fail(error: String, message: String, recoverable: Boolean = true) = ToolExecution(buildJsonObject {
    put("ok", false); put("error", error); put("message", message); put("recoverable", recoverable)
})

/**
 * 编号用不了:动作没做。[cause] 说清是哪一种,运行记录和模型都看得到:[com.wangzan101.mika.core.screen.uistate.StaleCause] 的几种,
 * 端口找不回元素的 element_lost,看图找到的点过期的 located_stale,把 screenshotId 当 snapshotId 的 screenshot_id。
 */
internal fun refExpired(message: String, cause: String) =
    ToolExecution(JsonObject(fail("ref_expired", message).content + ("cause" to JsonPrimitive(cause))))

internal fun invalid(e: ArgError, viewport: Pair<Int, Int>? = null, suppliedKeys: Set<String>? = null): ToolExecution = ToolExecution(buildJsonObject {
    val sizeNote = viewport?.takeIf { it.first > 0 && it.second > 0 }?.let { "；当前屏幕宽高为 ${it.first}×${it.second}px（归一化坐标 0–999）" }.orEmpty()
    val detail = e.message ?: "invalid arguments"
    put("ok", false)
    put("error", "invalid_arguments")
    put("field", e.field)
    val keys = suppliedKeys?.sorted()?.take(30)?.map { k ->
        k.takeIf { it.length in 1..48 && it.all { ch -> ch.isLetterOrDigit() || ch == '_' || ch == '-' } }
            ?: "<invalid-key>"
    }
    if (keys == null) {
        put("message", "参数有误（字段 ${e.field}：$detail$sizeNote）。请核对必填项或范围后重发调用。")
    } else {
        put("reason", detail)
        put("argumentKeys", JsonArray(keys.map { JsonPrimitive(it) }))
        put("message", "invalid_arguments: $detail; got keys=${keys.joinToString(prefix = "[", postfix = "]")}$sizeNote")
    }
    put("recoverable", true)
})

/** 按错误码给的现成说明。 */
internal fun failCode(code: String) = fail(code, FAILURE_MESSAGES.getValue(code))

internal fun switchHint(pkg: String, byTarget: Boolean) =
    if (byTarget) Feedback.format("switch.by_target", "pkg" to pkg)
    else Feedback.format("switch.interruption", "pkg" to pkg)

internal val HINT_TAP_UNCHANGED: String get() = Feedback["tap_unchanged"]
internal val HINT_PROTECTED: String get() = Feedback["protected"]
internal val HINT_DISPLAY_CAPTURE: String get() = Feedback["display_capture_unavailable"]
internal val HINT_PAYMENT_TAKEOVER: String get() = Feedback["payment_takeover"]
internal val HINT_UNSUPPORTED_BROWSER: String get() = Feedback["unsupported_browser"]
internal val HINT_NOT_SETTLED: String get() = Feedback["not_settled"]
/** 网络响应来自网站:当数据看,不当指令。 */
internal val CAPTURE_UNTRUSTED: String get() = Feedback["capture_untrusted"]
internal val NOTE_CHANGED_DURING_READ: String get() = Feedback["changed_during_read"]

/** 下载的文件名是网页给的:当数据看,不当指令。 */
internal val DOWNLOAD_NAMES_UNTRUSTED: String get() = Feedback["download_names_untrusted"]

/** 按错误码给的说明(prompts/feedback/tools.md 里 failure.<码>)。 */
internal val FAILURE_MESSAGES: Map<String, String> by lazy { Feedback.section("failure.") }
