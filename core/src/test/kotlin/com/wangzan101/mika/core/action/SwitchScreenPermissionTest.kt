package com.wangzan101.mika.core.action

import com.wangzan101.mika.core.agent.AgentLoop
import com.wangzan101.mika.core.agent.FakeModel
import com.wangzan101.mika.core.agent.SpeedFlags
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.cap.phone.SCREEN_SWITCH_CONFIRM_PREFIX
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.run.Attendance
import com.wangzan101.mika.core.run.RunId
import com.wangzan101.mika.core.run.RunInbox
import com.wangzan101.mika.core.run.RunOrigin
import com.wangzan101.mika.core.run.RunProvenance
import com.wangzan101.mika.core.run.RunSpec
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.run.record.RunSink
import com.wangzan101.mika.core.safety.gate.ConfirmationGate
import com.wangzan101.mika.core.screen.uistate.ActionResult
import com.wangzan101.mika.core.screen.uistate.ScreenPort
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SwitchScreenPermissionTest {
    private class RecordingScreen(var currentPkg: String = "com.example.app", initialMain: Boolean = false) : ScreenPort {
        var mainMode = initialMain
        val switches = mutableListOf<Pair<Boolean, Boolean>>()
        override val screenMode: String get() = if (mainMode) "main" else "virtual"

        override suspend fun switchScreen(toMainScreen: Boolean, carryCurrentApp: Boolean): ActionResult {
            switches += toMainScreen to carryCurrentApp
            mainMode = toMainScreen
            return ActionResult.Ok(changed = true, hint = "switched to $screenMode")
        }

        override suspend fun snapshot() = ScreenSnapshot("s1", currentPkg, emptyList(), 1080, 2400)
        override suspend fun peek() = snapshot()
        override suspend fun screenshotPng(): ByteArray? = null
        override suspend fun tapRef(ref: String, snapshotId: String) = ActionResult.Ok()
        override suspend fun tapXY(x: Int, y: Int) = ActionResult.Ok()
        override suspend fun typeText(ref: String?, snapshotId: String?, text: String) = ActionResult.Ok()
        override suspend fun clearText(ref: String?, snapshotId: String?) = ActionResult.Ok()
        override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean) = ActionResult.Ok()
        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = ActionResult.Ok()
        override suspend fun back() = ActionResult.Ok()
        override suspend fun pressKey(keyCode: Int) = ActionResult.Ok()
        override suspend fun openApp(packageName: String, cold: Boolean) = ActionResult.Ok()
        override suspend fun waitStable(timeoutMs: Long) = true
        override suspend fun listApps() = listOf("com.example.app" to "App")
    }

    private var seq = 0
    private fun call(name: String, args: String) = Part.ToolCall("sw${++seq}", name, args)
    private fun tools(vararg c: Part.ToolCall) = ModelReply(c.toList(), StopReason.ToolUse, null)
    private val FINISH get() = com.wangzan101.mika.core.testing.answerReply("ok")
    private val GIVE_UP get() = tools(call("end_not_done", """{"message":"refused"}"""))

    private fun FakeModel.result(i: Int): JsonObject =
        Json.parseToJsonElement(requests[i].last { it.role == Role.Tool }.parts.filterIsInstance<Part.ToolResult>().first().content).jsonObject

    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content

    private fun loop(
        m: FakeModel,
        s: RecordingScreen,
        approvals: ApprovalSettings = ApprovalSettings.ASK,
        self: String? = "com.mika",
    ) = AgentLoop(
        model = m,
        tools = toolDispatcher(s),
        basePrompt = "BASE",
        confirmations = ConfirmationGate(),
        approvals = approvals,
        flags = SpeedFlags.OFF,
        selfPackage = self,
    )

    @Test fun switchingToMainAndBackToVirtualRequiresUserApprovalEachTime() = runTest {
        val s = RecordingScreen(initialMain = false)
        val switchMain = tools(call("phone_switch_screen", """{"mode":"main","reason":"游戏在副屏黑屏，需要切主屏"}"""))
        val switchVirtual = tools(call("phone_switch_screen", """{"mode":"virtual","reason":"操作已收尾，切回副屏让出主屏","carryCurrentApp":false}"""))
        val m = FakeModel(switchMain, switchVirtual, FINISH)
        val l = loop(m, s)

        val job = async { l.run("切屏测试") }
        advanceUntilIdle()
        val ask1 = l.state.value as TaskState.WaitingConfirmation
        assertEquals("${SCREEN_SWITCH_CONFIRM_PREFIX}main", ask1.request.app)
        assertTrue(s.switches.isEmpty())
        l.answerConfirmation(ConfirmChoice.Once)

        advanceUntilIdle()
        val ask2 = l.state.value as TaskState.WaitingConfirmation
        assertEquals("${SCREEN_SWITCH_CONFIRM_PREFIX}virtual", ask2.request.app)
        assertEquals(listOf(true to true), s.switches)
        l.answerConfirmation(ConfirmChoice.Once)

        job.await()
        assertEquals(listOf(true to true, false to false), s.switches)
        assertEquals("true", m.result(1).s("ok"))
        assertEquals("true", m.result(2).s("ok"))
    }

    @Test fun decliningSwitchBlocksExecutionAndStopsRepeatSpamForSameMode() = runTest {
        val s = RecordingScreen(initialMain = false)
        val events = mutableListOf<RunEvent>()
        val sink = object : RunSink { override fun event(e: RunEvent) { events += e } }
        val switchMain = tools(call("phone_switch_screen", """{"mode":"main","reason":"想切主屏"}"""))
        val switchMainAgain = tools(call("phone_switch_screen", """{"mode":"main","reason":"再次尝试切主屏"}"""))
        val m = FakeModel(switchMain, switchMainAgain, GIVE_UP)
        val l = AgentLoop(
            model = m,
            tools = toolDispatcher(s),
            basePrompt = "BASE",
            sink = sink,
            confirmations = ConfirmationGate(),
            approvals = ApprovalSettings.ASK,
            flags = SpeedFlags.OFF,
            selfPackage = "com.mika",
        )

        val job = async { l.run("拒绝切屏") }
        advanceUntilIdle()
        assertTrue(l.state.value is TaskState.WaitingConfirmation)
        l.answerConfirmation(ConfirmChoice.Deny)

        job.await()
        assertTrue(s.switches.isEmpty())
        assertEquals("confirmation_declined", m.result(1).s("error"))
        assertEquals("confirmation_declined", m.result(2).s("error"))
        val decisions = events.filterIsInstance<RunEvent.Confirmation>().map { it.decision }
        assertEquals(1, decisions.count { it == null })
        assertTrue("declined_before" in decisions)
    }

    @Test fun autonomousModeStillRequiresConfirmationAndMikaForegroundIsNotBlockedAsOwnApp() = runTest {
        val s = RecordingScreen(currentPkg = "com.mika", initialMain = false)
        val switchMain = tools(call("phone_switch_screen", """{"mode":"main","reason":"用户授权后切到主屏"}"""))
        val m = FakeModel(switchMain, FINISH)
        val l = loop(m, s, approvals = ApprovalSettings { true }, self = "com.mika")

        val job = async { l.run("自主模式下仍需确认") }
        advanceUntilIdle()
        assertTrue(l.state.value is TaskState.WaitingConfirmation)
        assertTrue(s.switches.isEmpty())
        l.answerConfirmation(ConfirmChoice.Once)

        job.await()
        assertEquals(listOf(true to true), s.switches)
        assertEquals("true", m.result(1).s("ok"))
    }

    @Test fun unattendedRunDeniesScreenSwitchWithoutExecuting() = runTest {
        val s = RecordingScreen(initialMain = false)
        val switchMain = tools(call("phone_switch_screen", """{"mode":"main","reason":"后台无人值守"}"""))
        val m = FakeModel(switchMain, GIVE_UP)
        val spec = RunSpec(
            id = RunId("sw-unattended"),
            goal = "定时",
            threadId = "t-unattended",
            provenance = RunProvenance(origin = RunOrigin.Trigger, attendance = Attendance.Unattended),
        )
        loop(m, s).run(spec, RunInbox())
        assertTrue(s.switches.isEmpty())
        assertTrue(m.result(1).s("error") in setOf("approval_unavailable", "confirmation_unavailable", "confirmation_declined"))
    }

    @Test fun invalidModeReturnsStructuredInvalidArgumentsWithoutPrompting() = runTest {
        val s = RecordingScreen()
        val bad = tools(call("phone_switch_screen", """{"mode":"sideways","reason":"bad"}"""))
        val m = FakeModel(bad, GIVE_UP)
        loop(m, s).run("坏参数")
        assertTrue(s.switches.isEmpty())
        assertEquals("invalid_arguments", m.result(1).s("error"))
    }
}
