package com.wangzan101.mika.core.run

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceTaskAdmissionTest {
    @Test fun twoParallelDispatchesCanOnlyAdmitOne() {
        val gate = DeviceTaskAdmission()
        val callers = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val results = listOf(
                callers.submit<String?> { start.await(); gate.reserve() },
                callers.submit<String?> { start.await(); gate.claim() },
            )
            start.countDown()
            assertEquals(1, results.mapNotNull { it.get(5L, TimeUnit.SECONDS) }.size)
        } finally {
            callers.shutdownNow()
        }
    }

    @Test fun aClaimSurvivesIntentCleanupAndUntilActualTaskTeardown() {
        val gate = DeviceTaskAdmission()
        val first = checkNotNull(gate.reserve())
        assertNull(gate.claim())
        assertEquals(first, gate.claim(first))
        assertNull(gate.claim(first))
        gate.releaseReservation(first)
        assertTrue(gate.isBusy())
        assertNull(gate.reserve())
        gate.finish(first)
        assertFalse(gate.isBusy())

        val next = checkNotNull(gate.reserve())
        gate.finish(first)
        assertNull(gate.claim(first))
        assertEquals(next, gate.claim(next))
    }

    @Test fun abandonedDispatchCanReleaseItsReservation() {
        val gate = DeviceTaskAdmission()
        val ticket = checkNotNull(gate.reserve())
        gate.releaseReservation(ticket)
        assertNull(gate.claim(ticket))
        assertNotNull(gate.claim())
    }
}
