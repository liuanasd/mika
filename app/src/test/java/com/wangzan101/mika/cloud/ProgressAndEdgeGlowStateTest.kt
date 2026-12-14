package com.wangzan101.mika.cloud

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressAndEdgeGlowStateTest {
    @Test
    fun terminalStateAutoCollapsesProgress() {
        val active = LiveProgressUiState("t1", "投递简历", "点击发送", "已进入详情", "验证回执", null, false, true)
        val done = active.onTerminalReached()
        assertTrue(done.isTerminal)
        assertFalse(done.expanded)
    }

    @Test
    fun mainAndSecondaryEdgeGlowAreIndependent() {
        val reg = DisplayEdgeGlowRegistry()
        reg.setGlow(2, true)
        assertTrue(reg.isGlowActive(2))
        assertFalse(reg.isGlowActive(0))
        reg.setGlow(2, false)
        assertFalse(reg.isGlowActive(2))
    }

    @Test fun reserveBeforeLaunchAndRevokeBeforeTeardownKeepPrimaryDark() {
        val reg = DisplayEdgeGlowRegistry()
        reg.setGlow(0, true)
        assertTrue(reg.reserve(7))
        assertFalse(reg.isGlowActive(0))
        assertFalse(reg.isGlowActive(7)) // still waiting for dual-focus proof
        reg.setBoundGlow(7, true)
        reg.setGlow(0, true) // delayed default-window render
        assertTrue(reg.isGlowActive(7))
        assertFalse(reg.isGlowActive(0))
        reg.setBoundGlow(7, false) // protected page / cancellation
        reg.setGlow(0, true)
        assertFalse(reg.isGlowActive(0))
        reg.release(7)
        reg.setGlow(0, true)
        assertTrue(reg.isGlowActive(0))
    }

    @Test fun staleCleanupCannotRemoveAnotherSideSession() {
        val reg = DisplayEdgeGlowRegistry()
        assertFalse(reg.reserve(-1))
        assertFalse(reg.reserve(0))
        assertTrue(reg.reserve(2))
        reg.release(2) // failed launch
        assertTrue(reg.reserve(3))
        assertFalse(reg.reserve(4))
        reg.setBoundGlow(3, true)
        reg.setGlow(2, false)
        reg.setBoundGlow(4, true)
        reg.release(2)
        assertTrue(reg.isGlowActive(3))
        assertFalse(reg.isGlowActive(4))
        reg.clearAll()
        reg.setBoundGlow(3, true) // delayed admission after service teardown
        assertFalse(reg.isGlowActive(3))
        assertTrue(reg.reserve(5))
    }
}
