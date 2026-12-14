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

    @Test fun shortBoostExpiresToStreamAndIdleDoesNotKeepADeadline() {
        val pulse = PacingPulse()
        pulse.visible = true
        assertEquals(PacingWorkload.IDLE, pulse.workload(20))
        pulse.base = PacingWorkload.STREAMING
        pulse.interact(30, 260)
        assertEquals(PacingWorkload.INTERACTING, pulse.workload(289))
        pulse.interact(289, 260)
        assertEquals(259L, pulse.remaining(290))
        assertEquals(PacingWorkload.STREAMING, pulse.workload(549))
        assertEquals(0L, pulse.remaining(549))
        pulse.base = PacingWorkload.IDLE
        assertEquals(PacingWorkload.IDLE, pulse.workload(550))
    }

    @Test fun hideAndDetachCancelEvenOngoingInputAndRejectHiddenTouches() {
        val pulse = PacingPulse()
        pulse.base = PacingWorkload.AMBIENT
        pulse.visible = true
        pulse.interact(10, 540)
        pulse.visible = false
        pulse.interact(20, 540)
        assertEquals(0L, pulse.remaining(20))
        assertEquals(PacingWorkload.IDLE, pulse.workload(20))
        pulse.visible = true
        assertEquals(PacingWorkload.AMBIENT, pulse.workload(21))
    }

    @Test fun streamAndAmbientRespectEvenSlowDisplaysAndThermalPriority() {
        val stream = PacingSignals(PacingWorkload.STREAMING)
        assertEquals(60, FramePacingPolicy.targetFps(stream, 144f))
        assertEquals(30, FramePacingPolicy.targetFps(stream.copy(powerSave = true, thermalSevereOrAbove = true), 144f))
        assertEquals(24, FramePacingPolicy.targetFps(PacingSignals(PacingWorkload.AMBIENT), 120f))
        assertEquals(15, FramePacingPolicy.targetFps(stream, 15f))
        assertEquals(0, FramePacingPolicy.targetFps(stream, Float.NaN))
        assertEquals(0, FramePacingPolicy.targetFps(stream, 0f))
    }

    @Test fun onlyOurApplicationSubPanelGetsTheMenuVote() {
        val app = "com.wangzan101.mika.dev"
        val panel = android.view.WindowManager.LayoutParams.TYPE_APPLICATION_SUB_PANEL
        org.junit.Assert.assertTrue(isMikaMenuWindow(panel, app, app))
        org.junit.Assert.assertFalse(isMikaMenuWindow(panel, "android", app))
        org.junit.Assert.assertFalse(isMikaMenuWindow(panel, null, app))
        org.junit.Assert.assertFalse(isMikaMenuWindow(panel, "", ""))
        for (type in listOf(
            android.view.WindowManager.LayoutParams.TYPE_APPLICATION,
            android.view.WindowManager.LayoutParams.TYPE_INPUT_METHOD,
            android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        )) org.junit.Assert.assertFalse(isMikaMenuWindow(type, app, app))
    }
}
