package com.wangzan101.mika.cloud

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Controlled elapsedRealtime samples, not an eight-hour device endurance test. */
class V2PlanSessionRolloverTest {
    private val start = 100L
    private val hour = 3_600_000L
    private val task = "task_" + "a".repeat(32)
    private fun response(step: Int, rev: Int, serial: Int = step, owner: String = task) = buildJsonObject {
        put("task_id", owner)
        put("step", step)
        put("goal_revision_id", rev)
        put("checkpoint_id", "cp_" + serial.toString(16).padStart(32, '0'))
    }

    @Test fun activeTaskCrossesBothWindowsWithRotatingRevisions() {
        val r = V2PlanRecovery(task, start)
        for (step in 1..2_100) {
            if (step in 2..34) r.enqueue("Read page $step, do not send")
            val revision = minOf(step, 34)
            val now = start + step * 14_000L
            val updated = r.accept(response(step, revision), step, step in 2..34, now)
            assertEquals(step in 2..34, updated)
            assertTrue(r.expires > now)
            assertEquals(step, r.acceptedStep)
            assertEquals(revision, r.revision)
            assertTrue(r.note.isEmpty())
        }
        assertTrue(r.expires > start + 8 * hour)
    }

    @Test fun statusAndSameStepReplanCannotExtendWatchdog() {
        val r = V2PlanRecovery(task, start)
        r.accept(response(1, 1), 1, false, start)
        val expiry = r.expires
        repeat(10) { r.accept(response(1, 1), 1, false) }
        r.accept(response(1, 1, 2), 1, false, expiry - 1)
        r.accept(response(2, 1, 3), 2, false)
        assertEquals(expiry, r.expires)
        assertThrows(IllegalArgumentException::class.java) {
            r.accept(response(3, 1, 4), 3, false, expiry)
        }
        assertEquals(expiry, r.expires)
        assertEquals(2, r.acceptedStep)
    }

    @Test fun identityReplayGapAndClockRollbackCannotRefresh() {
        val r = V2PlanRecovery(task, start)
        r.accept(response(1, 1), 1, false, start + 1)
        val expiry = r.expires
        r.enqueue("Read only")
        for (bad in listOf(response(2, 2, 1), response(2, 2, owner = "other"), response(2, 1), response(2, 3))) {
            assertThrows(IllegalArgumentException::class.java) { r.accept(bad, 2, true, expiry - 1) }
        }
        assertThrows(IllegalArgumentException::class.java) { r.accept(response(3, 2), 3, true, expiry - 1) }
        assertThrows(IllegalArgumentException::class.java) { r.accept(response(2, 2), 2, true, start) }
        assertEquals("Read only", r.note)
        assertEquals(1, r.acceptedStep)
        assertEquals(expiry, r.expires)
    }
}
