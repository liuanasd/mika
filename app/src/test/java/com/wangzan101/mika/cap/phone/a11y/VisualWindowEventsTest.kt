package com.wangzan101.mika.cap.phone.a11y

import org.junit.Assert.assertEquals
import org.junit.Test

class VisualWindowEventsTest {
    private val changes = VisualWindowEvents(3)
    private val own = setOf(50)
    private val bars = setOf(51)
    @Test fun provedChromeCanRefreshButNotChangeStructure() {
        changes.record(1,50,VisualWindowEvents.Kind.OWN_STATE)
        changes.record(2,51,VisualWindowEvents.Kind.TITLE_ONLY)
        assertEquals(VisualWindowEvents.Check.MASKED_CHROME,changes.check(0,2,own,bars))
        assertEquals(VisualWindowEvents.Check.UNPROVEN_EVENT,changes.check(0,2,emptySet(),bars))
        changes.record(3,51,VisualWindowEvents.Kind.STRUCTURAL)
        assertEquals(VisualWindowEvents.Check.UNPROVEN_EVENT,changes.check(0,3,own,bars))
    }
    @Test fun unknownIdAndTargetTitleNeverExempt() {
        for(id in listOf(-1,42)) {
            changes.record(1,id,VisualWindowEvents.Kind.TITLE_ONLY)
            assertEquals(VisualWindowEvents.Check.UNPROVEN_EVENT, changes.check(0,1,own,bars))
        }
    }
    @Test fun incompleteJournalNeverExtendsAFrame() {
        changes.record(2,51,VisualWindowEvents.Kind.TITLE_ONLY)
        assertEquals(VisualWindowEvents.Check.HISTORY_LOST,changes.check(0,2,own,bars))
        for(n in 3L..5L) changes.record(n,51,VisualWindowEvents.Kind.TITLE_ONLY)
        assertEquals(VisualWindowEvents.Check.HISTORY_LOST,changes.check(1,5,own,bars))
        assertEquals(VisualWindowEvents.Check.MASKED_CHROME,changes.check(2,5,own,bars))
    }
}
