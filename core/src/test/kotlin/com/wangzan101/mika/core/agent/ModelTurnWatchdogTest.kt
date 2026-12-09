package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.run.RunInbox
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelTurnWatchdogTest {
    @Test fun silentPostToolRequestTimesOutAndIsNotRetried() = runTest {
        var requests = 0
        var cancelled = false
        val result = runCatching {
            awaitModelTurn<String>(null, idleMs = 60, totalMs = 180) { _, _ ->
                requests++
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
        }
        assertEquals("inactivity", (result.exceptionOrNull() as ModelWaitTimedOut).boundary)
        assertEquals(1, requests)
        assertTrue(cancelled)
    }

    @Test fun duplicateStreamTextIsNotProgressButNewTextIs() = runTest {
        val result = awaitModelTurn(null, idleMs = 60, totalMs = 180) { text, thinking ->
            delay(40)
            thinking("working")
            delay(40)
            text("progress")
            delay(40)
            "reply"
        }
        assertEquals("reply", result)
        val stopped = runCatching {
            awaitModelTurn<String>(null, idleMs = 60, totalMs = 180) { text, _ ->
                text("same")
                while (true) {
                    delay(10)
                    text("same")
                }
                @Suppress("UNREACHABLE_CODE")
                awaitCancellation()
            }
        }
        assertEquals("inactivity", (stopped.exceptionOrNull() as ModelWaitTimedOut).boundary)
    }

    @Test fun continuingStreamStillHonorsHardDeadline() = runTest {
        val result = runCatching {
            awaitModelTurn<String>(null, idleMs = 60, totalMs = 180) { text, _ ->
                repeat(20) {
                    text("partial-$it")
                    delay(20)
                }
                "too late"
            }
        }
        assertEquals("deadline", (result.exceptionOrNull() as ModelWaitTimedOut).boundary)
    }

    @Test fun steeringCancelsModelAndRetainsGuidanceWithoutCreatingAnotherRequest() = runTest {
        val inbox = RunInbox()
        var requests = 0
        var cancelled = false
        val pending = async {
            awaitModelTurn<String>(inbox, idleMs = 60, totalMs = 180) { _, _ ->
                requests++
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
        }
        delay(10)
        inbox.steerCurrent("test", "verify past receipt, do not replay")
        assertNull(pending.await())
        assertEquals(1, requests)
        assertTrue(cancelled)
        assertEquals("test", inbox.takeSteers().single().messageId)
    }
}
