package com.wangzan101.mika.core.cap.phone

import com.wangzan101.mika.core.action.ActionExecutor
import com.wangzan101.mika.core.action.ActionRecorder
import com.wangzan101.mika.core.action.Origin
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.run.InputReceipt
import com.wangzan101.mika.core.run.RunInbox
import com.wangzan101.mika.core.run.RunInput
import com.wangzan101.mika.core.run.SKIPPED_FOR_NEW_MESSAGE
import com.wangzan101.mika.core.run.record.RunSink
import com.wangzan101.mika.core.safety.gate.ConfirmationGate
import com.wangzan101.mika.core.safety.guard.OperationGuards
import com.wangzan101.mika.core.screen.uistate.ActionResult
import com.wangzan101.mika.core.screen.uistate.ScreenPort
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiElement
import com.wangzan101.mika.core.tool.FakeScreen
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class CompositeSteerTest {
    private class ScriptScreen(private val inbox: RunInbox) : ScreenPort by FakeScreen() {
        var backCalls = 0
        var tapCalls = 0
        private val items = listOf(
            UiElement("@e1", "button", "职位A", 300, 300, listOf(100, 250, 500, 350), null, true, false, false),
            UiElement("@e2", "button", "职位B", 300, 500, listOf(100, 450, 500, 550), null, true, false, false),
        )
        override suspend fun snapshot() = ScreenSnapshot("s1", "com.jobs", items, 1080, 2400)
        override suspend fun peek() = snapshot()
        override suspend fun back(): ActionResult {
            backCalls++
            // 第一步执行完成后立刻投入插话，后续步骤必须在执行前立即中断。
            inbox.send(RunInput.Steer("m1", "换搜前端"))
            return ActionResult.Ok(changed = true)
        }
        override suspend fun tapRef(ref: String, snapshotId: String): ActionResult {
            tapCalls++
            return ActionResult.Ok(changed = true)
        }
    }

    @Test
    fun phoneRunAbortsRemainingCommandsWhenSteerArrivesMidSequence() = runTest {
        val inbox = RunInbox()
        val screen = ScriptScreen(inbox)
        val tools = toolDispatcher(screen)
        val executor = ActionExecutor(tools, OperationGuards(), ConfirmationGate(), gate = {}, recorder = ActionRecorder(RunSink.NONE))
        val args = """{"commands":[{"op":"back"},{"op":"back"},{"op":"back"}]}"""
        val out = withContext(inbox.signal) {
            executor.run(Part.ToolCall("pr1", "phone_run", args), Origin.Model(1))
        }
        val exec = (out as com.wangzan101.mika.core.action.ActionOutcome.Ran).exec.content
        assertEquals(1, screen.backCalls)
        assertEquals(JsonPrimitive(false), exec["ok"])
        assertEquals(JsonPrimitive(SKIPPED_FOR_NEW_MESSAGE), exec["error"])
        assertEquals(1, exec["completed"]!!.jsonPrimitive.int)
    }

    @Test
    fun doEachStopsBeforeSecondItemWhenSteerArrivesDuringFirstBody() = runTest {
        val inbox = RunInbox()
        val screen = ScriptScreen(inbox)
        val tools = toolDispatcher(screen)
        val executor = ActionExecutor(tools, OperationGuards(), ConfirmationGate(), gate = {}, recorder = ActionRecorder(RunSink.NONE))
        val args = """{
            "item":{"role":"button","text":"职位"},
            "body":[{"op":"tap","targetText":"@item"},{"op":"back"}],
            "on_error":"skip"
        }""".trimIndent()
        val out = withContext(inbox.signal) {
            executor.run(Part.ToolCall("de1", "do_each", args), Origin.Model(1))
        }
        val exec = (out as com.wangzan101.mika.core.action.ActionOutcome.Ran).exec.content
        assertEquals(1, screen.tapCalls)
        assertEquals(1, screen.backCalls)
        assertEquals(JsonPrimitive(false), exec["ok"])
        assertEquals(JsonPrimitive(SKIPPED_FOR_NEW_MESSAGE), exec["error"])
        assertEquals(JsonPrimitive(SKIPPED_FOR_NEW_MESSAGE), exec["reason"])
    }
}
