package com.wangzan101.mika.cloud

import com.wangzan101.mika.core.cloud.CloudTaskReceipt
import org.junit.Assert.*
import org.junit.Test

class CloudReceiptHistoryTest {
    private val disk = mutableMapOf<String, String>()
    private fun book() = CloudReceiptHistory({ disk[it] }, { k, v -> disk[k] = v })
    private fun row(id: String = "task_1", status: String = "QUEUED") = CloudTaskReceipt(id, "workflow_1", 3, status)

    @Test fun survivesReloadOnlyForTheSameAuthorizedDevice() {
        val history = book(); history.bind("device-A")
        history.record("device-A", row(), 1000)
        history.record("another-device", row("task_other"), 1001)
        val second = book()
        second.restoreCached(CloudReceiptHistory.scopeKey("device-A"))
        assertEquals("task_1", second.entries.value.single().taskId)
        second.record("device-A", row(status = "VERIFIED_DONE"), 2000)
        assertEquals("QUEUED", second.entries.value.single().status)
        second.bind(null); assertTrue(second.entries.value.isEmpty())
        second.bind("device-B"); assertTrue(second.entries.value.isEmpty())
        second.bind("device-A"); assertEquals("task_1", second.entries.value.single().taskId)
        second.bind(null); assertTrue(second.entries.value.isEmpty())
        assertFalse(disk.keys.single().contains("device-A"))
    }

    @Test fun acceptedThenClaimedThenTerminalCannotBeReversedByALateStatusRead() {
        val history = book(); history.bind("A")
        history.record("A", row(), 1000); history.record("A", row(status = "RUNNING"), 1100)
        history.record("A", row(), 1200); assertEquals("RUNNING", history.entries.value.single().status)
        history.record("A", row(status = "PAUSED_FOR_HUMAN"), 1200)
        history.record("A", row(status = "RUNNING"), 1300)
        history.record("A", row(status = "PARTIAL_DONE"), 1400)
        history.record("A", row(status = "RUNNING"), 1500)
        assertEquals("PARTIAL_DONE", history.entries.value.single().status)
        assertEquals(1000L, history.entries.value.single().receivedAtMs)
        assertEquals(1400L, history.entries.value.single().checkedAtMs)
    }

    @Test fun unreadableStatusKeepsLastServerReceiptNotFabricatedFailure() {
        val history = book(); history.bind("A")
        history.record("A", row(), 500); history.unavailable("A", "task_1", 600)
        val old = history.entries.value.single()
        assertTrue(old.refreshUnavailable); assertEquals("QUEUED", old.status); assertEquals(500L, old.checkedAtMs)
        history.record("A", row(status = "RUNNING"), 700)
        assertFalse(history.entries.value.single().refreshUnavailable)
        history.unavailable("A", "task_1", 550)
        assertFalse(history.entries.value.single().refreshUnavailable)
    }

    @Test fun limitedNewestFirstRejectsUnboundedTextAndUnknownStatuses() {
        val history = book(); history.bind("A")
        for (i in 1..55) history.record("A", row("task_" + i), i.toLong())
        history.record("A", row("not a valid ID"), 6000)
        history.record("A", row(status = "unexpected private text"), 7000)
        val rows = history.entries.value
        assertEquals(50, rows.size); assertEquals("task_55", rows.first().taskId)
        assertEquals("task_6", rows.last().taskId)
        assertFalse(disk.values.single().contains("unexpected")); assertFalse(disk.values.single().contains("not a valid"))
    }
}
