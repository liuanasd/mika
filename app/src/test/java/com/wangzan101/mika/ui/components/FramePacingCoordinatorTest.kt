package com.wangzan101.mika.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class FramePacingCoordinatorTest {
    @Test
    fun idleReturnsZeroActiveRedraw() {
        assertEquals(0, FramePacingPolicy.targetFps(PacingSignals(PacingWorkload.IDLE), 120f))
    }

    @Test
    fun thermalAndPowerSaveCapFrameRate() {
        assertEquals(30, FramePacingPolicy.targetFps(PacingSignals(PacingWorkload.INTERACTING, thermalSevereOrAbove = true), 120f))
        assertEquals(60, FramePacingPolicy.targetFps(PacingSignals(PacingWorkload.INTERACTING, powerSave = true), 120f))
    }

    @Test
    fun interactingUsesPanelCap() {
        assertEquals(120, FramePacingPolicy.targetFps(PacingSignals(PacingWorkload.INTERACTING), 120f))
    }
}