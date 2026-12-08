package com.wangzan101.mika.task

import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.cap.phone.SCREEN_SWITCH_CONFIRM_PREFIX
import com.wangzan101.mika.core.run.ExecutionMode
import com.wangzan101.mika.takeover.Takeover

/**
 * 全局顶部灵动岛式状态提示栏的统一状态（应用内 + 主屏直控悬浮顶栏共用）。
 */
sealed interface GlobalBannerState {
    data object Hidden : GlobalBannerState

    data class Running(
        val mode: ExecutionMode,
        val stepLabel: String,
        val startedAtMs: Long,
        val conversationId: String?,
        val step: Int = 0,
    ) : GlobalBannerState

    data class Completed(
        val summary: String,
        val elapsedMs: Long,
        val conversationId: String?,
        val completedAtMs: Long,
    ) : GlobalBannerState

    data class Alert(
        val kind: AlertKind,
        val title: String,
        val detail: String,
        val conversationId: String?,
        val retryGoal: String? = null,
        val blankPackage: String? = null,
        val confirmationKey: Int? = null,
    ) : GlobalBannerState
}

enum class AlertKind { Error, TakeoverNeeded, TakeoverActive, Paused, VirtualDisplayBlank, ConfirmationNeeded }

/** 纯函数状态归约：根据当前任务、接管阶段与虚拟屏白屏信号推导出全局顶部状态栏显示状态。 */
object GlobalBannerReducer {
    fun derive(
        state: TaskState,
        takeoverStage: Takeover.Stage,
        mode: ExecutionMode,
        goal: String?,
        stepLabel: String?,
        startedAtMs: Long,
        conversationId: String?,
        blankPackage: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): GlobalBannerState {
        if (state is TaskState.WaitingConfirmation) {
            val isSwitch = state.request.app.startsWith(SCREEN_SWITCH_CONFIRM_PREFIX)
            return GlobalBannerState.Alert(
                kind = AlertKind.ConfirmationNeeded,
                title = if (isSwitch) "AI 请求${state.request.target}" else "需要你确认敏感操作",
                detail = state.request.content.ifBlank {
                    if (isSwitch) "需要你的允许才会切换执行屏幕" else "${state.request.app}：${state.request.action}"
                },
                conversationId = conversationId,
                confirmationKey = ConfirmationNotifier.requestKey(state),
            )
        }
        if (!blankPackage.isNullOrBlank()) {
            return GlobalBannerState.Alert(
                kind = AlertKind.VirtualDisplayBlank,
                title = "虚拟副屏持续白屏受限",
                detail = "当前应用无法在虚拟副屏正常渲染，建议一键切到主屏继续。",
                conversationId = conversationId,
                retryGoal = goal,
                blankPackage = blankPackage,
            )
        }
        if (takeoverStage == Takeover.Stage.HandedOver) {
            val detail = (state as? TaskState.WaitingTakeover)?.message?.takeIf { it.isNotBlank() }
                ?: "完成手动操作后点击继续"
            return GlobalBannerState.Alert(
                kind = AlertKind.TakeoverActive,
                title = "等待你处理",
                detail = detail,
                conversationId = conversationId,
            )
        }
        if (takeoverStage == Takeover.Stage.Waiting || state is TaskState.WaitingTakeover) {
            val detail = (state as? TaskState.WaitingTakeover)?.message?.takeIf { it.isNotBlank() }
                ?: "需要你接管或完成验证后继续"
            return GlobalBannerState.Alert(
                kind = AlertKind.TakeoverNeeded,
                title = "需要人工接管",
                detail = detail,
                conversationId = conversationId,
            )
        }
        return when (state) {
            is TaskState.Running -> GlobalBannerState.Running(
                mode = mode,
                stepLabel = stepLabel?.takeIf { it.isNotBlank() }
                    ?: state.narration?.takeIf { it.isNotBlank() }
                    ?: state.note.takeIf { it.isNotBlank() }
                    ?: "正在执行任务…",
                startedAtMs = if (startedAtMs > 0L) startedAtMs else nowMs,
                conversationId = conversationId,
                step = state.step,
            )
            is TaskState.WaitingInput -> GlobalBannerState.Alert(
                kind = AlertKind.TakeoverNeeded,
                title = "等待你的回复",
                detail = state.prompt.take(72),
                conversationId = conversationId,
            )
            is TaskState.WaitingConfirmation -> GlobalBannerState.Alert(
                kind = AlertKind.TakeoverNeeded,
                title = "需要你确认敏感操作",
                detail = "${state.request.app}：${state.request.action}",
                conversationId = conversationId,
            )
            is TaskState.WaitingTakeover -> GlobalBannerState.Alert(
                kind = AlertKind.TakeoverNeeded,
                title = "需要人工接管",
                detail = state.message.takeIf { it.isNotBlank() } ?: "需要你接管或完成验证后继续",
                conversationId = conversationId,
            )
            is TaskState.Held -> if (state.reason.resumable) {
                GlobalBannerState.Alert(
                    kind = AlertKind.Paused,
                    title = "任务已暂停",
                    detail = state.reason.why.take(72).ifBlank { "点击「继续」恢复执行" },
                    conversationId = conversationId,
                )
            } else {
                GlobalBannerState.Running(
                    mode = mode,
                    stepLabel = state.reason.why.ifBlank { "准备中…" },
                    startedAtMs = if (startedAtMs > 0L) startedAtMs else nowMs,
                    conversationId = conversationId,
                )
            }
            is TaskState.Succeeded -> {
                val summary = state.answer.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(48)
                    ?: "任务已完成"
                val elapsed = if (startedAtMs > 0L) (nowMs - startedAtMs).coerceAtLeast(0L) else 0L
                GlobalBannerState.Completed(
                    summary = summary,
                    elapsedMs = elapsed,
                    conversationId = conversationId,
                    completedAtMs = nowMs,
                )
            }
            is TaskState.Failed -> GlobalBannerState.Alert(
                kind = AlertKind.Error,
                title = "任务中断或出错",
                detail = state.reason.take(96),
                conversationId = conversationId,
                retryGoal = goal,
            )
            TaskState.Idle, TaskState.Cancelled -> GlobalBannerState.Hidden
        }
    }

    fun formatElapsed(ms: Long): String {
        val sec = (ms / 1000L).coerceAtLeast(0L)
        return "%02d:%02d".format(sec / 60L, sec % 60L)
    }
}
