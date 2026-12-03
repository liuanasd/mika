package com.wangzan101.mika.core.agent

import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.Assert.assertTrue

class UiSettledWaiterTest {

    private fun waiter(pollMs: Long = 10L, stableMs: Long = 20L, timeoutMs: Long = 100L) =
        UiSettledWaiter(pollMs = pollMs, stableMs = stableMs, timeoutMs = timeoutMs)

    @Test
    fun alreadySettledReturnsSettledQuickly() = runBlocking {
        val result = waiter().awaitSettled { true }
        assertTrue(result is UiSettledWaiter.Result.Settled)
        result as UiSettledWaiter.Result.Settled
        assertTrue(result.waitedMs < 100)
    }

    @Test
    fun settlesOnlyAfterSignalStaysTrue() = runBlocking {
        val w = waiter()
        var calls = 0
        val result = w.awaitSettled {
            calls++
            // 先 false 两次,之后一直 true
            calls > 2
        }
        assertTrue(result is UiSettledWaiter.Result.Settled)
        result as UiSettledWaiter.Result.Settled
        assertTrue(result.waitedMs >= w.stableMs)
    }

    @Test
    fun neverSettlesReturnsTimeout() = runBlocking {
        val w = waiter()
        val result = w.awaitSettled { false }
        assertTrue(result is UiSettledWaiter.Result.Timeout)
        result as UiSettledWaiter.Result.Timeout
        assertTrue(result.waitedMs >= w.timeoutMs)
    }
}
