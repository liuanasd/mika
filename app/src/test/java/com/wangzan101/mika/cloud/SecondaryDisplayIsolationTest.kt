package com.wangzan101.mika.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondaryDisplayIsolationTest {
    @Test
    fun rejectsMainDisplayLeakage() {
        assertTrue(SecondaryGuard.verifyActionDisplay(2, 2))
        assertFalse(SecondaryGuard.verifyActionDisplay(2, 0))
        assertFalse(SecondaryGuard.verifyActionDisplay(0, 0))
        assertFalse(SecondaryGuard.verifyActionDisplay(2, 3))
        assertFalse(SecondaryGuard.verifyActionDisplay(-1, -1))
    }

    @Test
    fun reportsUnsupportedHonestyWithoutFaking() {
        fun held(expected: String, result: SecondarySupportResult) {
            val unsupported = result as SecondarySupportResult.Unsupported
            assertEquals("UNSUPPORTED_SECONDARY_DISPLAY", unsupported.status)
            assertEquals(expected, unsupported.code)
            val halt = unsupported.hold()
            assertEquals("NATIVE_HOLD", halt.reason)
            assertEquals("HELD", halt.verdict)
            assertEquals(unsupported.fallbackHint, halt.userMessage)
            assertTrue(halt.userMessage.contains("点继续可改用主屏"))
        }

        for (sdk in 29..33) held("SDK_TOO_OLD", SecondaryGuard.checkSupport(sdk, true))
        held("SHELL_HELPER_UNAVAILABLE", SecondaryGuard.checkSupport(34, false))
        held("ROM_UNSUPPORTED", SecondaryGuard.checkSupport(34, true, supportsActivities = false))
        held("ROM_UNCONFIRMED", SecondaryGuard.checkSupport(34, true, supportsActivities = null))
        held("ISLAND_DISABLED", SecondaryGuard.checkSupport(36, true, islandEnabled = false))
        assertTrue(SecondaryGuard.checkSupport(34, true) is SecondarySupportResult.Supported)
        assertTrue(SecondaryGuard.checkSupport(36, true) is SecondarySupportResult.Supported)

        // The probe can pass and the subsequent display allocation, launch,
        // or independent focus proof can still fail. None implies main-screen consent.
        held("DISPLAY_UNAVAILABLE", SecondaryGuard.noDisplay)
        held("LAUNCH_DECLINED", SecondaryGuard.declined)
        val uncertain = SecondaryGuard.uncertainLaunch()
        assertEquals("SECONDARY_HANDOFF", uncertain.reason)
        assertEquals("HELD", uncertain.verdict)
        assertFalse(uncertain.userMessage.contains("点继续"))
        held("FOCUS_UNCONFIRMED", SecondaryGuard.noFocus)
    }
}
