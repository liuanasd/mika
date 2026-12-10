package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class VisionDualStackTest {

    private fun fakeModel(modelName: String, vision: Boolean): ChatModel = object : ChatModel {
        override val name: String = modelName
        override val capabilities = Capabilities(toolCalls = true, vision = vision, contextTokens = 64_000, reasoning = false)
        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
            ModelReply(listOf(Part.Text("ok")), StopReason.EndTurn, null)
    }

    @Test
    fun normalA11yTreeSuppressesScreenshotAttachment() {
        val decision = VisionOnDemandPolicy.evaluate(
            VisionOnDemandPolicy.Signals(
                interactiveNodeCount = 14,
                hasNonEmptyApp = true,
                consecutiveUnchangedClicks = 0,
                openedElsewhere = false,
                goalText = "打开系统设置并查看显示选项",
            ),
        )
        assertFalse(decision.shouldAttachScreenshot)
        assertEquals(VisionOnDemandPolicy.TriggerReason.NONE, decision.reason)
    }

    @Test
    fun blindSpotAndStuckAndExplicitRequestsTriggerOnDemandVision() {
        val sparse = VisionOnDemandPolicy.evaluate(
            VisionOnDemandPolicy.Signals(
                interactiveNodeCount = 1,
                hasNonEmptyApp = true,
                consecutiveUnchangedClicks = 0,
                openedElsewhere = false,
                goalText = "进入设置页",
            ),
        )
        assertTrue(sparse.shouldAttachScreenshot)
        assertEquals(VisionOnDemandPolicy.TriggerReason.SPARSE_A11Y_TREE, sparse.reason)

        val stuck = VisionOnDemandPolicy.evaluate(
            VisionOnDemandPolicy.Signals(
                interactiveNodeCount = 12,
                hasNonEmptyApp = true,
                consecutiveUnchangedClicks = 2,
                openedElsewhere = false,
                goalText = "继续导航",
            ),
        )
        assertTrue(stuck.shouldAttachScreenshot)
        assertEquals(VisionOnDemandPolicy.TriggerReason.STUCK_NO_CHANGE, stuck.reason)

        val elsewhere = VisionOnDemandPolicy.evaluate(
            VisionOnDemandPolicy.Signals(
                interactiveNodeCount = 12,
                hasNonEmptyApp = true,
                consecutiveUnchangedClicks = 0,
                openedElsewhere = true,
                goalText = "打开设置",
            ),
        )
        assertTrue(elsewhere.shouldAttachScreenshot)
        assertEquals(VisionOnDemandPolicy.TriggerReason.OPENED_ELSEWHERE, elsewhere.reason)

        val explicit = VisionOnDemandPolicy.evaluate(
            VisionOnDemandPolicy.Signals(
                interactiveNodeCount = 20,
                hasNonEmptyApp = true,
                consecutiveUnchangedClicks = 0,
                openedElsewhere = false,
                goalText = "请看图确认当前页面的图标样式",
                visionCooldownSteps = 2,
            ),
        )
        assertTrue(explicit.shouldAttachScreenshot)
        assertEquals(VisionOnDemandPolicy.TriggerReason.EXPLICIT_VISUAL_REQUEST, explicit.reason)
    }

    @Test
    fun visionRateLimitDegradesGracefullyToTextWithoutAborting() {
        val planner = fakeModel("cn:deepseek-v4.1-flash", vision = false)
        val fast = fakeModel("cn:glm-5.4", vision = false)
        val vision = fakeModel("global:hy4flash-free", vision = true)
        val router = DualStackRouter(planner = planner, fast = fast, vision = vision)

        assertTrue(VisionOnDemandPolicy.isVisionOrRateLimitError(ModelError.RateLimited(5000L)))

        val fallbackSelection = router.degradeVisionToText(cooldownSteps = 2)
        assertSame(planner, fallbackSelection.model)
        assertEquals(ModelStackRole.PLANNER, fallbackSelection.role)
        assertFalse(fallbackSelection.attachImage)
        assertTrue(fallbackSelection.degradedFromVision)
        assertEquals(2, router.currentVisionCooldown)

        val history = listOf(
            Message(Role.User, listOf(Part.Text("check"), Part.Image(pngBase64 = "AQID", mime = "image/jpeg", width = 100, height = 100)), Author.Mika),
        )
        val stripped = VisionOnDemandPolicy.stripImagesForTextFallback(history, "429")
        assertTrue(stripped.all { m -> m.parts.none { it is Part.Image } })
        assertTrue(stripped.first().parts.any { it is Part.Text && it.text.contains("vision_degraded_to_text") })
    }

    @Test
    fun dualStackRouterSwitchesBetweenFastPlannerVisionAndFallbacks() {
        val planner = fakeModel("cn:deepseek-v4.1-flash", vision = false)
        val fast = fakeModel("cn:hy4flash-free", vision = false)
        val vision = fakeModel("global:hy4flash-free", vision = true)
        val fb1 = fakeModel("cn:glm-5.4", vision = false)
        val router = DualStackRouter(planner = planner, fast = fast, vision = vision, fallbacks = listOf(fb1))

        val noVision = VisionOnDemandPolicy.Decision(false, VisionOnDemandPolicy.TriggerReason.NONE)
        val needVision = VisionOnDemandPolicy.Decision(true, VisionOnDemandPolicy.TriggerReason.SPARSE_A11Y_TREE)

        val s1 = router.select(
            StepContext(step = 1, lastOk = true, lastHadGuard = false, lastChanged = true, lastWasRecovery = false, sameAppAsLast = false),
            noVision,
        )
        assertSame(planner, s1.model)
        assertEquals(ModelStackRole.PLANNER, s1.role)
        assertFalse(s1.attachImage)

        val s2 = router.select(
            StepContext(step = 2, lastOk = true, lastHadGuard = false, lastChanged = true, lastWasRecovery = false, sameAppAsLast = true),
            noVision,
        )
        assertSame(fast, s2.model)
        assertEquals(ModelStackRole.FAST, s2.role)
        assertFalse(s2.attachImage)

        val s3 = router.select(
            StepContext(step = 3, lastOk = true, lastHadGuard = false, lastChanged = true, lastWasRecovery = false, sameAppAsLast = true),
            needVision,
        )
        assertSame(vision, s3.model)
        assertEquals(ModelStackRole.VISION, s3.role)
        assertTrue(s3.attachImage)

        val s4 = router.select(
            StepContext(step = 4, lastOk = false, lastHadGuard = true, lastChanged = false, lastWasRecovery = true, sameAppAsLast = true),
            noVision,
        )
        assertSame(planner, s4.model)
        assertEquals(ModelStackRole.PLANNER, s4.role)

        assertSame(fb1, router.nextFallback(fast))
    }
}
