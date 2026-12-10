package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiStates

/**
 * 免费多模态省配额策略（Tree-First, Vision-On-Demand）：
 * 1. 正常页面无障碍树完整时坚决只走纯文本控件树，不附带大图，省 Token 防 429；
 * 2. 仅在命中 3 类确定性盲区条件时按需附带 1 张压缩截图触发多模态识图：
 *    ① 当前非空页面有效可交互无障碍节点过少（纯图形/WebView/Canvas/广告遮罩盲区）；
 *    ② 连续 2 次动作确认无页面变化；
 *    ③ 用户指令显式要求视觉确认。
 * 3. 若视觉通道遇 429 或异常，剥离图片优雅降级回纯文本重试，不中断任务。
 */
object VisionOnDemandPolicy {

    const val DEFAULT_SPARSE_NODE_THRESHOLD = 1
    const val DEFAULT_UNCHANGED_CLICK_THRESHOLD = 2
    const val DEFAULT_RATE_LIMIT_COOLDOWN_STEPS = 2

    enum class TriggerReason {
        NONE,
        SPARSE_A11Y_TREE,
        STUCK_NO_CHANGE,
        EXPLICIT_VISUAL_REQUEST,
    }

    data class Signals(
        val interactiveNodeCount: Int,
        val hasNonEmptyApp: Boolean,
        val consecutiveUnchangedClicks: Int,
        val goalText: String,
        val visionCooldownSteps: Int = 0,
    )

    fun signalsFor(screen: ScreenSnapshot, unchangedActions: Int, goal: String, cooldown: Int): Signals {
        val usable = screen.elements.count { element ->
            UiStates.DISABLED !in element.states && !element.secret &&
                (element.editable || (element.clickable && element.name.isNotBlank() && !isOpaqueSurface(element.role)))
        }
        return Signals(
            interactiveNodeCount = usable,
            hasNonEmptyApp = screen.hasWindow && screen.packageName != null,
            consecutiveUnchangedClicks = unchangedActions,
            goalText = goal,
            visionCooldownSteps = cooldown,
        )
    }

    private fun isOpaqueSurface(role: String): Boolean = when (role.substringAfterLast('.').lowercase()) {
        "webview", "canvas", "surfaceview", "textureview", "glsurfaceview" -> true
        else -> false
    }

    data class Decision(
        val shouldAttachScreenshot: Boolean,
        val reason: TriggerReason,
    )

    private val EXPLICIT_VISUAL_REGEX = Regex(
        "(?i)(看图|截图确认|视觉确认|识别图片|画面颜色|图标样式|检查界面截图|look at the (screen|image)|visual(ly)? (check|verify|confirm)|screenshot)",
    )

    fun evaluate(
        signals: Signals,
        sparseNodeThreshold: Int = DEFAULT_SPARSE_NODE_THRESHOLD,
        unchangedClickThreshold: Int = DEFAULT_UNCHANGED_CLICK_THRESHOLD,
    ): Decision {
        if (signals.visionCooldownSteps > 0) {
            return Decision(shouldAttachScreenshot = false, reason = TriggerReason.NONE)
        }
        if (EXPLICIT_VISUAL_REGEX.containsMatchIn(signals.goalText)) {
            return Decision(shouldAttachScreenshot = true, reason = TriggerReason.EXPLICIT_VISUAL_REQUEST)
        }
        if (signals.consecutiveUnchangedClicks >= unchangedClickThreshold) {
            return Decision(shouldAttachScreenshot = true, reason = TriggerReason.STUCK_NO_CHANGE)
        }
        if (signals.hasNonEmptyApp && signals.interactiveNodeCount <= sparseNodeThreshold) {
            return Decision(shouldAttachScreenshot = true, reason = TriggerReason.SPARSE_A11Y_TREE)
        }
        return Decision(shouldAttachScreenshot = false, reason = TriggerReason.NONE)
    }

    fun isVisionOrRateLimitError(error: Throwable): Boolean {
        val msg = (error.message.orEmpty() + " " + error::class.simpleName.orEmpty()).lowercase()
        return "429" in msg ||
            "rate" in msg ||
            "too many requests" in msg ||
            "vision" in msg ||
            "image" in msg ||
            "multimodal" in msg ||
            "unsupported" in msg
    }

    /** 视觉通道 429/报错时，从历史中剥离附带的截图并保留纯文本降级提示，供立即纯文本重试。 */
    fun stripImagesForTextFallback(history: List<Message>, reason: String = "vision_rate_limited"): List<Message> {
        return history.map { msg ->
            if (msg.role != Role.User || msg.parts.none { it is Part.Image }) {
                msg
            } else {
                val kept = msg.parts.filterNot { it is Part.Image }.toMutableList()
                kept += Part.Text("[vision_degraded_to_text:$reason] Screenshot omitted; continue using the accessibility UI tree.")
                msg.copy(parts = kept)
            }
        }
    }
}
