package com.wangzan101.mika.core.supervise

import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.run.record.RunSink
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 将 `AgentLoop` 的真实运行事件实时映射进 [SupervisionStore] 的三态生命周期：
 * - `steer_received` -> `joined`
 * - `Activity` / `ToolResult` / 最终回答 -> `acted`（并附带脱敏后的具体行动证据）
 */
class SupervisionTracker(
    private val store: SupervisionStore,
    private val taskIds: () -> List<String>,
) : RunSink {
    override fun event(e: RunEvent) {
        val ids = taskIds().distinct().filter { it.isNotBlank() }
        if (ids.isEmpty()) return
        when (e) {
            is RunEvent.State -> if (e.name == "steer_received") {
                ids.forEach { id -> store.markJoined(id, e.detail, e.atMs) }
            }
            is RunEvent.Activity -> {
                val summary = listOfNotNull(e.label, e.target?.takeIf { it.isNotBlank() }, e.title?.takeIf { it.isNotBlank() }).joinToString(": ")
                ids.forEach { id -> store.markActed(id, e.step, e.label, summary, e.atMs) }
            }
            is RunEvent.ToolResult -> {
                val isErr = "\"ok\":false" in e.resultJson
                val summary = if (isErr) {
                    if (e.tool == "phone_tap") tapArgumentFailure(e.resultJson) ?: "${e.tool} failed"
                    else "${e.tool} failed"
                } else "${e.tool} ok"
                ids.forEach { id -> store.markActed(id, e.step, e.tool, summary, e.atMs) }
            }
            is RunEvent.ModelReply -> if (e.tool == null && e.text.isNotBlank()) {
                ids.forEach { id -> store.markActed(id, e.step, "final_reply", e.text, e.atMs) }
            }
            else -> Unit
        }
    }
}

private fun tapArgumentFailure(result: String): String? {
    val obj = runCatching { Json.parseToJsonElement(result) as? JsonObject }.getOrNull() ?: return null
    val error = (obj["error"] as? JsonPrimitive)?.content
    if (error != "invalid_arguments") return null
    val field = (obj["field"] as? JsonPrimitive)?.content?.take(48) ?: "arguments"
    val reason = (obj["reason"] as? JsonPrimitive)?.content?.take(145) ?: return "invalid_arguments: $field"
    val keys = (obj["argumentKeys"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
    return "invalid_arguments: $reason; keys=${keys.joinToString(prefix = "[", postfix = "]")}".take(240)
}

/** 仅在卡住、需要手机审批或任务准备结束时建议唤起监督模型；正常执行返回 [WakeReason.NONE]。 */
object SupervisionWakePolicy {
    fun evaluate(state: TaskState?, recentFailures: Int = 0): Pair<WakeReason, String?> = when (state) {
        null, TaskState.Idle -> WakeReason.NONE to null
        is TaskState.Running -> if (recentFailures >= 2) {
            WakeReason.STUCK to "连续失败 $recentFailures 次，建议监督 AI 核对根因并决定是否纠偏"
        } else {
            WakeReason.NONE to null
        }
        is TaskState.Held -> when {
            state.reason.needsYou -> WakeReason.APPROVAL_NEEDED to state.reason.why.ifBlank { state.reason.code }
            state.reason.queued || state.reason.waitingSeat -> if (recentFailures >= 2) {
                WakeReason.STUCK to "连续失败 $recentFailures 次"
            } else {
                WakeReason.NONE to null
            }
            else -> WakeReason.STUCK to state.reason.why.ifBlank { state.reason.code }
        }
        is TaskState.WaitingInput -> WakeReason.APPROVAL_NEEDED to state.prompt
        is TaskState.WaitingConfirmation -> WakeReason.APPROVAL_NEEDED to "${state.request.app}: 需机主在手机确认敏感操作"
        is TaskState.WaitingTakeover -> WakeReason.APPROVAL_NEEDED to state.message.ifBlank { state.reason }
        is TaskState.Succeeded -> WakeReason.READY_TO_FINISH to (state.note ?: "任务产出待监督验收")
        is TaskState.Failed -> WakeReason.READY_TO_FINISH to state.reason
        TaskState.Cancelled -> WakeReason.READY_TO_FINISH to "任务已中止"
    }
}
