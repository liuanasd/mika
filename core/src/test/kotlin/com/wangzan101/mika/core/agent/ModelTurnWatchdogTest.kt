package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.run.RunInbox
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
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

    @Test fun recordedRateLimitRetriesCountAsActivityButStillHonorHardDeadline() = runTest {
        val result = runCatching {
            awaitModelTurn<String>(null, idleMs = 60, totalMs = 180) { _, _ ->
                val evidence = currentCoroutineContext()[ModelWaitEvidence]!!
                repeat(20) {
                    delay(40)
                    evidence.note(ModelError.RateLimited(null))
                }
                "too late"
            }
        }
        val stopped = result.exceptionOrNull() as ModelWaitTimedOut
        assertEquals("deadline", stopped.boundary)
    }

    @Test fun recordedRateLimitRetriesKeepWaitingPastIdleWindow() = runTest {
        val result = awaitModelTurn<String>(null, idleMs = 60, totalMs = 600) { _, _ ->
            val evidence = currentCoroutineContext()[ModelWaitEvidence]!!
            repeat(3) {
                delay(40)
                evidence.note(ModelError.RateLimited(null))
            }
            "answered after rotation"
        }
        assertEquals("answered after rotation", result)
    }

    @Test fun continuingStreamStillHonorsHardDeadline() = runTest {
        val result = runCatching {
            awaitModelTurn<String>(null, idleMs = 60, totalMs = 180) { text, _ ->
                currentCoroutineContext()[ModelWaitEvidence]!!.note(ModelError.Network(UnknownHostException("private.invalid")))
                repeat(20) {
                    text("partial-$it")
                    delay(20)
                }
                "too late"
            }
        }
        val stopped = result.exceptionOrNull() as ModelWaitTimedOut
        assertEquals("deadline", stopped.boundary)
        assertEquals("MODEL_WAIT_DEADLINE_LAST_NET_DNS", stopped.detail.feedbackCode)
    }

    @Test fun networkClassificationOnlyUsesClosedCategoriesEvenForWrappedOrOpaqueErrors() {
        val evidence = ModelWaitEvidence()
        val sensitive = "private.invalid/account?id=12345"
        val cases = listOf(
            UnknownHostException(sensitive) to "NET_DNS", SSLHandshakeException(sensitive) to "NET_TLS",
            SocketTimeoutException(sensitive) to "NET_SOCKET_TIMEOUT", NoRouteToHostException(sensitive) to "NET_NO_ROUTE",
            ConnectException(sensitive) to "NET_CONNECT", EOFException(sensitive) to "NET_EOF",
            InterruptedIOException("timeout") to "NET_IO_TIMEOUT", IOException(sensitive) to "NET_IO",
        )
        for ((cause, category) in cases) {
            evidence.note(ModelError.Network(IOException(sensitive, cause)))
            assertEquals(category, evidence.lastRetry)
            val failure = ModelWaitFailure(ModelWaitLimit.INACTIVITY, evidence)
            assertTrue(Regex("[A-Z][A-Z0-9_]{0,63}").matches(failure.feedbackCode))
            assertTrue(sensitive !in failure.taskState().reason)
        }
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
