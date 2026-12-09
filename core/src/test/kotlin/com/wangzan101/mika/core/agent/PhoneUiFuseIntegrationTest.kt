package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.run.record.RunSink
import com.wangzan101.mika.core.safety.guard.PhoneUiFuse
import com.wangzan101.mika.core.screen.uistate.ScreenPort
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiElement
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
    @Test fun twoHopPageCycleStopsBatchBeforeThirdWriteWithoutReplaying() = runTest {
        val fake = FakeScreen().apply { png = null }
        val screen = object : ScreenPort by fake {
            private var current = "List"
            private fun page(id: String) = ScreenSnapshot(id, "sample.app", listOf(
                UiElement("@e1", "button", current, 540, 120, listOf(0, 0, 999, 100), "item", true, false, false)
            ), 1080, 2400)

            override suspend fun peek() = page("peek")
            override suspend fun snapshot() = page("snap${++fake.snapshots}")
            override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean): ActionResult {
                fake.calls += "scroll"
                current = "Detail"
                return ActionResult.Ok(changed = true)
            }
            override suspend fun back(): ActionResult {
                fake.calls += "back"
                current = "List"
                return ActionResult.Ok(changed = true)
            }
        }
        val events = mutableListOf<RunEvent>()
        val script = """{"steps":[{"tool":"phone_scroll","args":{"direction":"down"}},{"tool":"phone_back","args":{}},{"tool":"phone_back","args":{}}]}"""
        val model = FakeModel(ModelReply(listOf(Part.ToolCall("batch", "do_steps", script)), StopReason.ToolUse, null), answerReply("结束"))
        val loop = AgentLoop(model, toolDispatcher(screen), "BASE", flags = SpeedFlags(batchSteps = true),
            sink = object : RunSink { override fun event(e: RunEvent) { events += e } },
            enablePhoneUiFuse = true,
        )
        assertTrue(loop.run("运行手机 App 测试") is TaskState.Succeeded)
        assertEquals(listOf("scroll", "back"), fake.calls)
        assertEquals(2, model.requests.size)
        assertEquals(1, events.filterIsInstance<RunEvent.State>().count { it.name == "phone_exploration_stop" })
    }
}
