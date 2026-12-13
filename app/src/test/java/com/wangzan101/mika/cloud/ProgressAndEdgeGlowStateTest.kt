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
}