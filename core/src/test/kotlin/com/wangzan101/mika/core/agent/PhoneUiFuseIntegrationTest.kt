package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.run.record.RunSink
import com.wangzan101.mika.core.safety.guard.PhoneUiFuse
import com.wangzan101.mika.core.screen.uistate.ActionResult
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.testing.answerReply
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneUiFuseIntegrationTest {
    @Test fun aBatchCannotRunItsFourthActionBeforeOrAfterManualResume() = runTest {
        val screen = FakeScreen().apply { result = ActionResult.Ok(changed = false); png = null }
        val reachedPause = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val events = mutableListOf<RunEvent>()
        val script = """{"steps":[{"tool":"phone_back","args":{}},{"tool":"phone_scroll","args":{"direction":"down"}},{"tool":"phone_scroll","args":{"direction":"up"}},{"tool":"phone_back","args":{}}]}"""
        val model = FakeModel(ModelReply(listOf(Part.ToolCall("batch", "do_steps", script)), StopReason.ToolUse, null), answerReply("结束"))
        val loop = AgentLoop(model, toolDispatcher(screen), "BASE", flags = SpeedFlags(batchSteps = true),
            sink = object : RunSink { override fun event(e: RunEvent) { events += e } },
            pauseForUiFuse = { why, state ->
                state(TaskState.Held(GateReason("paused", why, resumable = true)))
                reachedPause.complete(Unit)
                resume.await()
            },
        )
        val end = async { loop.run("运行手机 App 测试") }
        withTimeout(10_000) { reachedPause.await() }
        assertEquals(listOf("back", "scroll", "scroll"), screen.calls)
        assertEquals(1, model.requests.size)
        assertTrue(loop.state.value is TaskState.Held)
        assertEquals(1, events.filterIsInstance<RunEvent.State>().count { it.name == PhoneUiFuse.CODE })
        resume.complete(Unit)
        assertTrue(end.await() is TaskState.Succeeded)
        assertEquals(listOf("back", "scroll", "scroll"), screen.calls)
        assertEquals(2, model.requests.size)
    }
}
