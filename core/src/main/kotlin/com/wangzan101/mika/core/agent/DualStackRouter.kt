package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.model.ChatModel

/**
 * 快慢双栈 + 按需多模态角色路由器：
 * - `PLANNER`：首步、复杂决策、恢复/卡住纠偏；
 * - `FAST`：常规高频页内步骤（纯文本无障碍树优先）；
 * - `VISION`：命中盲区触发器时按需路由到具备视觉能力的多模态模型；
 * - 视觉通道遇 429/异常自动标记降级并退回纯文本，不中断任务；常规通道保留备援池降级切换能力。
 */
enum class ModelStackRole { PLANNER, FAST, VISION }

data class DualStackRoleConfig(
    val plannerModel: String? = null,
    val fastModel: String? = null,
    val visionModel: String? = null,
    val rotationPool: List<String> = emptyList(),
)

data class RoleSelection(
    val model: ChatModel,
    val role: ModelStackRole,
    val attachImage: Boolean,
    val degradedFromVision: Boolean = false,
)

class DualStackRouter(
    private val planner: ChatModel,
    private val fast: ChatModel? = null,
    private val vision: ChatModel? = null,
    private val fallbacks: List<ChatModel> = emptyList(),
) {
    private val baseRouter = ModelRouter(planner, fast, fallbacks = fallbacks)
    private var visionCooldownSteps = 0
    private var fallbackCursor = 0

    val currentVisionCooldown: Int get() = visionCooldownSteps

    fun select(ctx: StepContext, visionDecision: VisionOnDemandPolicy.Decision): RoleSelection {
        val wantVision = visionDecision.shouldAttachScreenshot || ctx.hasImages
        if (wantVision) {
            val allowVision = visionCooldownSteps <= 0 || visionDecision.reason == VisionOnDemandPolicy.TriggerReason.EXPLICIT_VISUAL_REQUEST
            if (allowVision) {
                if (vision != null && vision.capabilities.vision) {
                    return RoleSelection(vision, ModelStackRole.VISION, attachImage = true)
                }
                if (planner.capabilities.vision) {
                    return RoleSelection(planner, ModelStackRole.PLANNER, attachImage = true)
                }
                if (fast != null && fast.capabilities.vision) {
                    return RoleSelection(fast, ModelStackRole.FAST, attachImage = true)
                }
            }
            // 无可用视觉模型或视觉通道处于 429 冷却期 -> 优雅降级纯文本
            return RoleSelection(planner, ModelStackRole.PLANNER, attachImage = false, degradedFromVision = true)
        }

        if (visionCooldownSteps > 0) visionCooldownSteps--
        val picked = baseRouter.pick(ctx.copy(hasImages = false))
        val role = if (fast != null && baseRouter.isLight(picked)) ModelStackRole.FAST else ModelStackRole.PLANNER
        return RoleSelection(picked, role, attachImage = false)
    }

    /** 视觉通道发生 429 或异常：进入短暂冷却并返回一个立即可用的纯文本降级选择，绝不中断任务。 */
    fun degradeVisionToText(cooldownSteps: Int = VisionOnDemandPolicy.DEFAULT_RATE_LIMIT_COOLDOWN_STEPS): RoleSelection {
        visionCooldownSteps = maxOf(visionCooldownSteps, cooldownSteps)
        return RoleSelection(
            model = planner,
            role = ModelStackRole.PLANNER,
            attachImage = false,
            degradedFromVision = true,
        )
    }

    /** 按轮换池切换到下一个备援模型（遇 429 / 超时 / 不可用）。 */
    fun nextFallback(currentFailed: ChatModel): ChatModel? {
        if (fallbacks.isEmpty()) return null
        while (fallbackCursor < fallbacks.size) {
            val candidate = fallbacks[fallbackCursor++]
            if (candidate !== currentFailed) return candidate
        }
        return null
    }

    fun noteTrouble() {
        baseRouter.noteTrouble()
    }
}
