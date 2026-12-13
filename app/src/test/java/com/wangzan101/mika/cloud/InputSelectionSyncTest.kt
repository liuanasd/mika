package com.wangzan101.mika.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InputSelectionSyncTest {
    @Test
    fun autoTalkAutoRejectsStaleSelection() {
        val coord = SharedInputCoordinator(InputMode.Auto)
        val first = coord.selection.value
        coord.selectMode(InputMode.Talk)
        val third = coord.selectMode(InputMode.Auto)
        assertFalse(first.canStart(coord.selection.value))
        assertTrue(third.canStart(coord.selection.value))
    }

    @Test
    fun draftExceedingLimitIsSafelyCapped() {
        val coord = SharedInputCoordinator()
        coord.updateDraft("a".repeat(5000))
        assertEquals(MAX_WISH_DRAFT_CHARS, coord.draft.value.length)
    }
}