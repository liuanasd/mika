package com.wangzan101.mika.core.action

import com.wangzan101.mika.core.agent.AgentLoop
import com.wangzan101.mika.core.agent.FakeModel
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.run.record.RunSink
import com.wangzan101.mika.core.screen.uistate.ScreenPort
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.tool.PHONE_ACTION_TIMEOUT
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneDispatchTimeoutTest {
    @Test fun returnsSuccessWithinDeadline() = runTest {
        assertEquals("done", boundedPhoneAction(30) { delay(5); "done" })
    }

    @Test fun cooperativeTimeoutCancelsBodyWithoutReplay() = runTest {
        var starts = 0
        var closed = false
        assertNull(boundedPhoneAction(20) {
            starts++
            try { delay(100); "late" } finally { closed = true }
        })
        assertEquals(1, starts)
        assertTrue(closed)
    }

    @Test fun agentStopsAfterPhoneDispatchTimesOutWithoutRetrying() = runTest {
        var reads = 0
        val fake = FakeScreen()
        val screen = object : ScreenPort by fake {
            override suspend fun snapshot() = fake.snapshot().also {
                reads++
                delay(70_000)
            }
        }
        val events = mutableListOf<RunEvent>()
        val sink = object : RunSink {
            override fun event(e: RunEvent) { events += e }
            override fun media(mediaId: Int, png: ByteArray) = Unit
        }
        val reply = ModelReply(listOf(Part.ToolCall("q", "phone_query", "{}")), StopReason.ToolUse, null)
        AgentLoop(FakeModel(reply, reply), toolDispatcher(screen, false), "BASE", sink = sink).run("Read the phone screen")
        assertEquals(1, reads)
        assertEquals(1, events.filterIsInstance<RunEvent.State>().count { it.name == PHONE_ACTION_TIMEOUT })
        assertEquals("failed", events.filterIsInstance<RunEvent.TaskEnded>().single().outcome)
        assertEquals(1, events.filterIsInstance<RunEvent.ToolResult>().count { it.tool == "phone_query" })
    }

    @Test(expected = CancellationException::class)
    fun userCancellationIsNotConvertedToTimeout() { runTest {
        boundedPhoneAction<String>(20) { throw CancellationException("user stopped") }
    } }
}
