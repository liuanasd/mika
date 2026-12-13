package com.wangzan101.mika.cloud

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondaryDisplayIsolationTest {
    @Test
    fun rejectsMainDisplayLeakage() {
        assertTrue(SecondaryGuard.verifyActionDisplay(2, 2))
        assertFalse(SecondaryGuard.verifyActionDisplay(2, 0))
        assertFalse(SecondaryGuard.verifyActionDisplay(0, 0))
    }

    @Test
    fun reportsUnsupportedHonestyWithoutFaking() {
        assertTrue(SecondaryGuard.checkSupport(29, true) is SecondarySupportResult.Unsupported)
        assertTrue(SecondaryGuard.checkSupport(34, false) is SecondarySupportResult.Unsupported)
        assertTrue(SecondaryGuard.checkSupport(34, true) is SecondarySupportResult.Supported)
    }
}