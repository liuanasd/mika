package com.wangzan101.mika.hotupdate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OtaAndABSlotTest {
    @Test
    fun sameVersionNameHigherVersionCodeTriggersUpdate() {
        assertTrue(isNewerOtaVersion(84, 85))
        assertFalse(isNewerOtaVersion(85, 85))
    }

    @Test
    fun abSlotRejectsBadHashAndRollsBackCleanly() {
        val mgr = ABSlotManager("A")
        assertFalse(mgr.commitInactiveSlot("a".repeat(64), "b".repeat(64)))
        assertEquals("A", mgr.activeSlot)
        assertTrue(mgr.commitInactiveSlot("a".repeat(64), "a".repeat(64)))
        assertEquals("B", mgr.activeSlot)
        mgr.rollbackSlot()
        assertEquals("A", mgr.activeSlot)
    }
}
