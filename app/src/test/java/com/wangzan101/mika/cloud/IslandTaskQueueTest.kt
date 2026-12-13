package com.wangzan101.mika.cloud

import org.junit.Assert.*
import org.junit.Test

class IslandTaskQueueTest {
    @Test fun verifiedTaskIsRequiredAndCannotSpendTheRequestTwice() {
        val queue = IslandTaskQueue { 100L }
        assertTrue(queue.enqueue("previous", "device", "next"))
        assertFalse(queue.request("device", explicit = true))
        assertNull(queue.take("device"))
        queue.settle("other", "device", verified = true)
        assertFalse(queue.taskReady.value)
        queue.settle("previous", "device", verified = true)
        assertTrue(queue.taskReady.value)
        assertFalse(queue.request("other", explicit = true))
        assertTrue(queue.request("device", explicit = true))
        assertEquals("next", queue.take("device"))
        assertNull(queue.take("device"))
    }

    @Test fun failureScopeChangeAndExpiryDiscardTheVolatileGoal() {
        var time = 100L
        val queue = IslandTaskQueue { time }
        assertTrue(queue.enqueue("previous", "device", "next"))
        assertFalse(queue.enqueue("previous", "device", "replacement"))
        queue.settle("previous", "device", verified = false)
        assertFalse(queue.taskReady.value)
        assertTrue(queue.voice("device", "voice"))
        assertNull(queue.take("other"))
        assertFalse(queue.dashboardRequested.value)
        assertTrue(queue.voice("device", "new voice"))
        time += 30_001
        queue.expire()
        assertNull(queue.take("device"))
        assertFalse(queue.taskReady.value)
    }

    @Test fun stoppedParentClearsOnlyItsOwnQueue() {
        val queue = IslandTaskQueue { 100L }
        assertTrue(queue.enqueue("previous", "device", "next"))
        queue.clear("other")
        queue.settle("previous", "device", verified = true)
        assertTrue(queue.taskReady.value)
        queue.clear("previous")
        assertFalse(queue.taskReady.value)
    }
}
