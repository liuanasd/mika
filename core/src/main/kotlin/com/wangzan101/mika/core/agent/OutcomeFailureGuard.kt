package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.device.access.AppAccessDenied
import com.wangzan101.mika.core.tool.Verb
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * 严格终态防虚假成功守卫：
 * 只要任务中核心动作（如打开目标 App）连续失败且最终未恢复、最后一步关键执行失败无补救、
 * 或模型最终回复明确声明“打不开 / 无法完成 / 失败”，严禁标为 [TaskState.Succeeded]（「已完成」）。
 */
internal class OutcomeFailureGuard {
    private var consecutiveLaunchFailures = 0
    private var unrecoveredLaunchFailure = false
    private var lastLaunchError: String? = null

    private var lastToolFailed = false
    private var lastToolError: String? = null

    private var appAccessRefused = false

    fun reset() {
        consecutiveLaunchFailures = 0
        unrecoveredLaunchFailure = false
        lastLaunchError = null
        lastToolFailed = false
        lastToolError = null
        appAccessRefused = false
    }

    /** 用户中途补充/纠偏后，清理上一阶段的失败残留状态，重新开始判断本轮动作结局。 */
    fun onUserSteer() {
        consecutiveLaunchFailures = 0
        unrecoveredLaunchFailure = false
        lastLaunchError = null
        lastToolFailed = false
        lastToolError = null
    }

    fun recordAppAccessRefusal() {
        appAccessRefused = true
    }

    fun recordToolOutcome(
        verb: Verb?,
        toolName: String,
        ok: Boolean,
        errorCode: String? = null,
        message: String? = null,
        currentApp: String? = null,
        countsAsFailure: Boolean = true,
        recoverable: Boolean? = null,
    ) {
        if (!ok) {
            if (!countsAsFailure || isNonFailingControlVerb(verb) || errorCode in RECOVERABLE_OR_CONTROL_CODES) {
                return
            }
            val summary = formatError(toolName, errorCode, message)
            if (isLaunchVerb(verb)) {
                consecutiveLaunchFailures++
                lastLaunchError = summary
                lastToolFailed = true
                lastToolError = summary
                if (consecutiveLaunchFailures >= 2) {
                    unrecoveredLaunchFailure = true
                }
            } else if (errorCode in HARD_EXECUTION_ERROR_CODES || recoverable == false) {
                lastToolFailed = true
                lastToolError = summary
            }
            return
        }

        lastToolFailed = false
        lastToolError = null
        if (isLaunchVerb(verb)) {
            consecutiveLaunchFailures = 0
            unrecoveredLaunchFailure = false
            lastLaunchError = null
        } else if (!isPassiveReadVerb(verb) && !currentApp.isNullOrBlank()) {
            // 仅当后续真正切换并停留在有效应用窗口内完成交互时，才清除启动失败标记；
            // 被动截图/读屏不能视为“启动失败已恢复”。
            consecutiveLaunchFailures = 0
            unrecoveredLaunchFailure = false
            lastLaunchError = null
        }
    }

    fun recordBatchOutcome(
        content: JsonObject,
        confirmHold: Boolean,
        verbOf: (String) -> Verb?,
        currentApp: String?,
    ) {
        if (confirmHold) return
        val countsAsFailure = (content["counts_as_failure"] as? JsonPrimitive)?.booleanOrNull != false
        if (!countsAsFailure) return
        val stopReason = (content["reason"] as? JsonPrimitive)?.contentOrNull
        if (stopReason != null && AppAccessDenied.isAppAccessCode(stopReason)) {
            appAccessRefused = true
            return
        }
        val steps = content["steps"] as? JsonArray
        var recordedAny = false
        if (steps != null) {
            for (el in steps) {
                val obj = el as? JsonObject ?: continue
                val executed = (obj["executed"] as? JsonPrimitive)?.booleanOrNull ?: true
                if (!executed) continue
                val tool = (obj["tool"] as? JsonPrimitive)?.contentOrNull ?: continue
                val ok = (obj["ok"] as? JsonPrimitive)?.booleanOrNull ?: false
                val errCode = (obj["error"] as? JsonPrimitive)?.contentOrNull
                val msg = (obj["message"] as? JsonPrimitive)?.contentOrNull
                val stepCountsAsFailure = (obj["counts_as_failure"] as? JsonPrimitive)?.booleanOrNull != false
                val stepRecoverable = (obj["recoverable"] as? JsonPrimitive)?.booleanOrNull
                recordToolOutcome(
                    verb = verbOf(tool),
                    toolName = tool,
                    ok = ok,
                    errorCode = errCode,
                    message = msg,
                    currentApp = currentApp,
                    countsAsFailure = stepCountsAsFailure,
                    recoverable = stepRecoverable,
                )
                recordedAny = true
            }
        }
        if (!recordedAny) {
            val ok = (content["ok"] as? JsonPrimitive)?.booleanOrNull == true
            val errCode = (content["error"] as? JsonPrimitive)?.contentOrNull
            val msg = (content["message"] as? JsonPrimitive)?.contentOrNull
            val recoverable = (content["recoverable"] as? JsonPrimitive)?.booleanOrNull
            recordToolOutcome(
                verb = null,
                toolName = "do_steps",
                ok = ok,
                errorCode = errCode,
                message = msg,
                currentApp = currentApp,
                countsAsFailure = countsAsFailure,
                recoverable = recoverable,
            )
        }
    }

    /**
     * 即将以普通文本回复结案前调用。
     * 返回非 null 表示必须强制标为 [TaskState.Failed]；返回 null 才允许进入 [TaskState.Succeeded]。
     */
    fun forcedFailureReason(answer: String): String? {
        val trimmed = answer.trim()
        if (unrecoveredLaunchFailure) {
            val detail = lastLaunchError ?: "应用多次启动失败"
            return if (trimmed.isNotEmpty()) trimmed else "核心应用启动连续失败且未恢复：$detail"
        }
        if (lastToolFailed) {
            val detail = lastToolError ?: "最后一步关键操作失败"
            return if (trimmed.isNotEmpty()) trimmed else "最后一步操作失败且无补救：$detail"
        }
        if (!appAccessRefused && isExplicitFailureAnswer(trimmed)) {
            return trimmed
        }
        if (!appAccessRefused && isIncompleteChecklistAnswer(trimmed)) {
            return trimmed
        }
        return null
    }

    companion object {
        private val RECOVERABLE_OR_CONTROL_CODES = setOf(
            "unknown_tool",
            "invalid_arguments",
            "ref_expired",
            "located_stale",
            "confirmation_required",
            "confirmation_mismatch",
            "payment_requires_takeover",
            "app_blocked",
            "not_a_read",
            "sandbox_budget_exhausted",
            "element_not_found",
            "element_ambiguous",
            "ask_timeout",
        )

        private val HARD_EXECUTION_ERROR_CODES = setOf(
            "app_not_found",
            "app_not_in_front",
            "launch_failed",
            "screen_not_ready",
            "virtual_display_blank",
            "copy_not_opened",
            "copy_not_found",
            "tap_blacklisted",
            "action_failed",
            "display_dead",
            "phone_unavailable",
            "navigation_failed",
            "point_not_typed",
            "cannot_share",
            "calendar_permission_required",
            "no_writable_calendar",
            "calendar_unavailable",
            "sandbox_failed",
            "command_failed",
        )

        private val FAILURE_PHRASES = listOf(
            "打不开",
            "无法打开",
            "未能打开",
            "无法启动",
            "启动失败",
            "一直无法启动",
            "无法完成",
            "未能完成",
            "任务失败",
            "执行失败",
            "操作失败",
            "均失败",
            "均未成功",
            "没能成功",
            "仍然失败",
            "还是失败",
            "放弃执行",
            "无法继续执行",
            "做不到",
            "cannot open",
            "failed to open",
            "failed to launch",
            "unable to launch",
            "unable to complete",
            "cannot complete",
            "task failed",
        )

        private val RECOVERY_OVERRIDE_PHRASES = listOf(
            "已成功打开",
            "已经打开",
            "已帮您打开",
            "已为您打开",
            "已经完成",
            "已成功完成",
            "已为您完成",
            "已帮您完成",
            "已重试成功",
        )

        private val INCOMPLETE_LINE_RE = Regex(
            """^\s*(?:[-*•]|\d+[.)、])?\s*(?:\*{1,2})?(?:未完成(?:项|或漏掉(?:项)?)?|未达成(?:项)?|漏掉(?:项)?|遗漏(?:项)?|仍缺|missing|incomplete|uncompleted)(?:\s*及原因)?(?:\*{1,2})?\s*[:：]\s*(.+)$""",
            RegexOption.IGNORE_CASE,
        )
        private val EMPTY_OMISSION_RE = Regex(
            """^(?:无|无漏项|无遗漏|没有|暂无|均已完成|全部完成|none|n/?a|nil|0|-)[.。；;！!]*$""",
            RegexOption.IGNORE_CASE,
        )

        /** 识别收尾自检清单中明确存在尚未完成/遗漏的核心项，防止仍被误标为全部完成的绿色笑脸。 */
        fun isIncompleteChecklistAnswer(answer: String): Boolean {
            if (answer.isBlank()) return false
            for (rawLine in answer.lineSequence()) {
                val m = INCOMPLETE_LINE_RE.matchEntire(rawLine) ?: continue
                val value = m.groupValues[1].trim().trim('*', '`', ' ', '。', '.', '；', ';')
                if (value.isNotEmpty() && !EMPTY_OMISSION_RE.matches(value)) {
                    return true
                }
            }
            return false
        }

        fun isExplicitFailureAnswer(answer: String): Boolean {
            if (answer.isBlank()) return false
            val lower = answer.lowercase()
            val hasFailure = FAILURE_PHRASES.any { phrase -> phrase in lower }
            if (!hasFailure) return false
            val hasRecovery = RECOVERY_OVERRIDE_PHRASES.any { phrase -> phrase in lower }
            return !hasRecovery
        }

        private fun isLaunchVerb(verb: Verb?): Boolean =
            verb == Verb.LaunchApp || verb == Verb.OpenLink

        private fun isNonFailingControlVerb(verb: Verb?): Boolean =
            verb == Verb.MemorySave ||
                verb == Verb.MemoryEdit ||
                verb == Verb.SkillSave ||
                verb == Verb.AskUser ||
                verb == Verb.RequestConfirmation ||
                verb == Verb.HandToUser ||
                verb == Verb.EndNotDone ||
                verb == Verb.ReadFile ||
                verb == Verb.WriteFile ||
                verb == Verb.SandboxExec ||
                verb == Verb.SandboxRunPython ||
                verb == Verb.SandboxWriteFile ||
                verb == Verb.SandboxEditFile ||
                verb == Verb.SandboxReadFile ||
                verb == Verb.RunCommand

        private fun isPassiveReadVerb(verb: Verb?): Boolean =
            verb == Verb.Observe ||
                verb == Verb.ListElements ||
                verb == Verb.Query ||
                verb == Verb.Diagnose ||
                verb == Verb.Describe ||
                verb == Verb.FindVisually ||
                verb == Verb.Screenshot ||
                verb == Verb.ViewPastScreens ||
                verb == Verb.ViewUserScreen ||
                verb == Verb.Wait ||
                verb == Verb.ListApps

        private fun formatError(toolName: String, errorCode: String?, message: String?): String =
            listOfNotNull(
                toolName.takeIf { it.isNotBlank() },
                errorCode?.takeIf { it.isNotBlank() },
                message?.takeIf { it.isNotBlank() }?.take(120),
            ).joinToString(" · ")
    }
}
