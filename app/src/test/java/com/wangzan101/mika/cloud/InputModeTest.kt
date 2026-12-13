package com.wangzan101.mika.cloud

import com.wangzan101.mika.ui.components.RefreshPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InputModeTest {
    @Test fun chatOnlyNeverMintsOrInheritsDeviceGrant() {
        val talk = InputSelection(InputMode.Talk)
        assertFalse(talk.mode.directDevice)
        assertFalse(talk.canStart(talk))
        assertFalse(talk.allowHandoff(talk))
        for (mode in InputMode.entries) {
            val next = InputSelection(mode)
            assertFalse(talk.canStart(next))
            assertFalse(next.canStart(talk))
            assertFalse(next.allowHandoff(talk))
        }
    }

    @Test fun autoMayHandoffOnlyWhileTheExactSubmissionIsCurrent() {
        val auto = InputSelection(InputMode.Auto)
        assertTrue(auto.allowHandoff(auto))
        assertFalse(auto.mode.directDevice)
        assertFalse(auto.allowHandoff(InputSelection(InputMode.Auto)))
        assertFalse(auto.canStart(InputSelection(InputMode.Control)))
    }

    @Test fun phoneBypassesClassifierButStillFencesSelectionChanges() {
        val phone = InputSelection(InputMode.Control)
        assertTrue(phone.mode.directDevice)
        assertTrue(phone.canStart(phone))
        assertFalse(phone.allowHandoff(phone))
        assertFalse(phone.canStart(InputSelection(InputMode.Control)))
    }

    @Test fun quietStatesClearEvenOnHighRefreshDisplays() {
        for (state in RefreshPolicy.Activity.entries)
            assertEquals(0f, RefreshPolicy.requested(state, 144f, true), 0f)
        assertEquals(0f, RefreshPolicy.requested(RefreshPolicy.Activity.Idle, 144f, false), 0f)
        assertEquals(0f, RefreshPolicy.requested(RefreshPolicy.Activity.Touch, Float.NaN, false), 0f)
    }

    @Test fun islandAndRimShareAQuietBudgetWithoutRaisingSlowPanels() {
        assertEquals(24f, RefreshPolicy.requested(RefreshPolicy.Activity.Ambient, 144f, false), 0f)
        assertEquals(15f, RefreshPolicy.requested(RefreshPolicy.Activity.Ambient, 15f, false), 0f)
        assertEquals(0f, RefreshPolicy.requested(RefreshPolicy.Activity.Ambient, 144f, true), 0f)
    }

    @Test fun interactiveMotionUsesTheCurrentPanelAndStreamIsBounded() {
        for (hz in listOf(60f, 90f, 120f, 144f)) {
            assertEquals(hz, RefreshPolicy.requested(RefreshPolicy.Activity.Touch, hz, false), 0f)
            assertTrue(RefreshPolicy.requested(RefreshPolicy.Activity.Stream, hz, false) in 30f..60f)
        }
        assertEquals(0f, RefreshPolicy.phase(3500L), 0f)
        assertEquals(.5f, RefreshPolicy.phase(5250L), 0f)
    }
}
