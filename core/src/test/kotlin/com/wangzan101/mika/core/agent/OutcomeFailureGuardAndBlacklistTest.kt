package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.action.ActionExecutor
import com.wangzan101.mika.core.action.ActionRecorder
import com.wangzan101.mika.core.action.Origin
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.learn.memory.PortraitSessionTriggerTracker
import com.wangzan101.mika.core.learn.memory.PortraitTriggerKind
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.run.ManualControl
import com.wangzan101.mika.core.run.record.RunSink
import com.wangzan101.mika.core.safety.guard.OperationGuards
import com.wangzan101.mika.core.screen.uistate.ActionResult
import com.wangzan101.mika.core.screen.uistate.ScreenPort
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.VisibleTextLine
import com.wangzan101.mika.core.testing.answerReply
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.tool.execute
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class OutcomeFailureGuardAndBlacklistTest {
    private fun scriptedModel(vararg replies: ModelReply): ChatModel = object : ChatModel {
        private var idx = 0
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 128_000, reasoning = false)
        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
            replies.getOrElse(idx++) { replies.last() }
    }

    @Test
    fun consecutiveLaunchFailuresCannotBeMarkedSucceeded() = runTest {
        val screen = object : ScreenPort by FakeScreen() {
            override suspend fun openApp(packageName: String, cold: Boolean): ActionResult =
                ActionResult.Failed("app_not_in_front", "In the foreground now: com.bbk.launcher2.")
        }
        val model = scriptedModel(
            ModelReply(listOf(Part.ToolCall("l1", "phone_launch_app", """{"package":"com.demo.app"}""")), StopReason.ToolUse, null),
            ModelReply(listOf(Part.ToolCall("l2", "phone_launch_app", """{"package":"com.demo.app"}""")), StopReason.ToolUse, null),
            ModelReply(listOf(Part.ToolCall("l3", "phone_launch_app", """{"package":"com.demo.app"}""")), StopReason.ToolUse, null),
            answerReply("我尝试了3次启动该应用，依然在桌面，无法完成任务。"),
        )
        val end = AgentLoop(model, toolDispatcher(screen), "BASE", maxSteps = 10, reviewFinalAnswer = false)
            .run("打开测试 App")
        assertTrue("Expected Failed, got $end", end is TaskState.Failed)
        end as TaskState.Failed
        assertEquals(FailKind.GaveUp, end.kind)
    }

    @Test
    fun launchFailureRecoveredLaterStillAllowsSuccess() = runTest {
        var attempt = 0
        val screen = object : ScreenPort by FakeScreen() {
            override suspend fun openApp(packageName: String, cold: Boolean): ActionResult =
                if (++attempt == 1) ActionResult.Failed("app_not_in_front", "In the foreground now: com.bbk.launcher2.")
                else ActionResult.Ok(changed = true)
        }
        val model = scriptedModel(
            ModelReply(listOf(Part.ToolCall("l1", "phone_launch_app", """{"package":"com.demo.app"}""")), StopReason.ToolUse, null),
            ModelReply(listOf(Part.ToolCall("l2", "phone_launch_app", """{"package":"com.demo.app"}""")), StopReason.ToolUse, null),
            answerReply("已成功打开测试 App 并完成操作。"),
        )
        val end = AgentLoop(model, toolDispatcher(screen), "BASE", maxSteps = 10, reviewFinalAnswer = false)
            .run("打开测试 App")
        assertTrue("Expected Succeeded after recovery, got $end", end is TaskState.Succeeded)
    }

    @Test
    fun explicitFailureReplyWithoutToolErrorsStillForcesFailed() = runTest {
        val model = scriptedModel(
            answerReply("这个应用一直打不开，操作失败。"),
        )
        val end = AgentLoop(model, toolDispatcher(FakeScreen()), "BASE", maxSteps = 10, reviewFinalAnswer = false)
            .run("打开这个 App")
        assertTrue("Expected Failed for explicit failure reply, got $end", end is TaskState.Failed)
    }

    @Test
    fun tapBlacklistBlocksAfterTwoUnchangedTapsAndImmediateWrongJump() = runTest {
        var tapCalls = 0
        var nextOk = ActionResult.Ok(changed = false)
        val screen = object : ScreenPort by FakeScreen() {
            override suspend fun snapshot(): ScreenSnapshot =
                ScreenSnapshot("s1", "com.target.app", emptyList(), 1080, 2400)

            override suspend fun peek(): ScreenSnapshot = snapshot()

            override suspend fun tapXY(x: Int, y: Int): ActionResult {
                tapCalls++
                return nextOk
            }
        }
        val d = toolDispatcher(screen)
        // First observe so snapshot is recorded
        d.execute(Part.ToolCall("o1", "phone_observe", "{}"))

        val first = d.execute(Part.ToolCall("t1", "phone_tap", """{"x":500,"y":600}""")).content
        assertEquals(JsonPrimitive(true), first["ok"])
        assertEquals(1, tapCalls)

        val second = d.execute(Part.ToolCall("t2", "phone_tap", """{"x":505,"y":602}""")).content
        assertEquals(JsonPrimitive(true), second["ok"])
        assertEquals(JsonPrimitive(true), second["tapBlacklisted"])
        assertEquals(2, tapCalls)

        val blocked = d.execute(Part.ToolCall("t3", "phone_tap", """{"x":502,"y":601}""")).content
        assertEquals(JsonPrimitive(false), blocked["ok"])
        assertEquals(JsonPrimitive("tap_blacklisted"), blocked["error"])
        assertEquals(2, tapCalls)

        // Wrong app jump at a different point blacklists immediately on first tap
        nextOk = ActionResult.Ok(changed = true, appSwitched = "com.unrelated.ad", switchedByTarget = false)
        val jumped = d.execute(Part.ToolCall("t4", "phone_tap", """{"x":200,"y":200}""")).content
        assertEquals(JsonPrimitive(true), jumped["tapBlacklisted"])
        assertEquals(3, tapCalls)

        val blockedJump = d.execute(Part.ToolCall("t5", "phone_tap", """{"x":205,"y":205}""")).content
        assertEquals(JsonPrimitive("tap_blacklisted"), blockedJump["error"])
        assertEquals(3, tapCalls)
    }

    @Test
    fun describedTapFallsBackToOnDeviceOcrWhenTreeIsBlind() = runTest {
        val tappedCoords = mutableListOf<Pair<Int, Int>>()
        val screen = object : ScreenPort by FakeScreen() {
            override suspend fun snapshot(): ScreenSnapshot =
                ScreenSnapshot("s1", "com.custom.canvas", emptyList(), 1080, 2400)

            override suspend fun peek(): ScreenSnapshot = snapshot()

            override suspend fun readVisibleText(): List<VisibleTextLine> = listOf(
                VisibleTextLine("立即登录", listOf(400, 700, 600, 760)),
            )

            override suspend fun tapXY(x: Int, y: Int): ActionResult {
                tappedCoords += x to y
                return ActionResult.Ok(changed = true)
            }
        }
        val executor = ActionExecutor(
            toolDispatcher(screen),
            OperationGuards(),
            null,
            gate = {},
            recorder = ActionRecorder(RunSink.NONE),
        )
        val outcome = executor.run(Part.ToolCall("t1", "phone_tap", """{"element":"立即登录"}"""), Origin.Model(1))
        val res = (outcome as com.wangzan101.mika.core.action.ActionOutcome.Ran).exec
        assertEquals(JsonPrimitive(true), res.content["ok"])
        assertEquals(1, tappedCoords.size)
        // Center of [400..600, 700..760] in 0..999 is (500, 730)
        assertTrue(tappedCoords[0].first in 535..545)
        assertTrue(tappedCoords[0].second in 1745..1760)
    }

    @Test
    fun manualControlPauseForSteerSuspendsWithoutIncrementingVersion() = runTest {
        val control = ManualControl()
        val initialVersion = control.version
        control.pauseForSteer()
        var resumed = false
        val job = async {
            control.awaitAutomatic()
            resumed = true
        }
        yield()
        assertFalse(resumed)
        control.resumeAfterSteer()
        job.await()
        assertTrue(resumed)
        assertEquals(initialVersion, control.version)
    }

    @Test
    fun portraitTriggerPolicyHandlesExplicitTurnCadenceIdleAndDedup() {
        val tracker = PortraitSessionTriggerTracker(
            turnCadence = 4,
            explicitDebounceMs = 150L,
            turnCadenceDebounceMs = 600L,
            idleDebounceMs = 20_000L,
        )
        // Explicit command triggers immediately (150ms)
        val explicitPlan = tracker.recordTurn("c1", listOf("记住，以后默认用深色模式"), "done")
        assertEquals(PortraitTriggerKind.ExplicitImmediate, explicitPlan.kind)
        assertEquals(150L, explicitPlan.debounceMs)
        tracker.markDistilled("c1", explicitPlan.fingerprint)

        // Exact repeat is deduplicated
        val dupPlan = tracker.recordTurn("c1", listOf("记住，以后默认用深色模式"), "done")
        assertEquals(PortraitTriggerKind.None, dupPlan.kind)

        // Turns 1..3 use 20s idle debounce; Turn 4 triggers TurnCadence (600ms)
        val p1 = tracker.recordTurn("c2", listOf("帮我看一下快递"), "ok1")
        val p2 = tracker.recordTurn("c2", listOf("顺便打开备忘录"), "ok2")
        val p3 = tracker.recordTurn("c2", listOf("新建一个待办"), "ok3")
        val p4 = tracker.recordTurn("c2", listOf("设置明天提醒"), "ok4")
        assertEquals(PortraitTriggerKind.IdleTimeout, p1.kind)
        assertEquals(20_000L, p1.debounceMs)
        assertEquals(PortraitTriggerKind.IdleTimeout, p2.kind)
        assertEquals(PortraitTriggerKind.IdleTimeout, p3.kind)
        assertEquals(PortraitTriggerKind.TurnCadence, p4.kind)
        assertEquals(4, p4.utterances.size)
        assertEquals(600L, p4.debounceMs)

        // SystemPrompt.refreshUserPortrait preserves reference when unchanged and updates when changed
        val base = "SYS\n\n${SystemPrompt.USER_PORTRAIT_HEADER}\n旧偏好"
        assertSame(base, SystemPrompt.refreshUserPortrait(base, "旧偏好"))
        val updated = SystemPrompt.refreshUserPortrait(base, "新偏好")
        assertEquals("SYS\n\n${SystemPrompt.USER_PORTRAIT_HEADER}\n新偏好", updated)
    }
}
