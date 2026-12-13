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
    @Test fun geometryNeedsKnownOwnerExactFlagsAndEventBoundsOutsideCrop() {
        val bounds=VisualWindowEvents.Box(0,0,200,30)
        val area=VisualWindowEvents.Box(0,31,200,300)
        fun proof(id:Int,type:VisualWindowEvents.Type,island:Boolean,passive:Boolean,flags:Int,
                  box:VisualWindowEvents.Box=bounds):VisualWindowEvents.Check {
            changes.record(1,id,VisualWindowEvents.Kind.GEOMETRY,
                VisualWindowEvents.Geometry(type,island,passive,box),flags)
            return changes.check(0,1,own,bars,42,area,3)
        }
        val overlay=VisualWindowEvents.Type.ACCESSIBILITY_OVERLAY
        val system=VisualWindowEvents.Type.SYSTEM
        assertEquals(VisualWindowEvents.Check.MASKED_CHROME,proof(50,overlay,true,true,3))
        assertEquals(VisualWindowEvents.Check.MASKED_CHROME,proof(51,system,false,true,2))
        assertEquals(VisualWindowEvents.Check.OTHER_GEOMETRY,proof(99,overlay,true,true,1))
        assertEquals(VisualWindowEvents.Check.ISLAND_EVENT,proof(50,overlay,false,true,1))
        assertEquals(VisualWindowEvents.Check.ISLAND_EVENT,proof(50,overlay,true,true,5))
        assertEquals(VisualWindowEvents.Check.ISLAND_EVENT,proof(50,overlay,true,true,1,
            VisualWindowEvents.Box(0,25,200,60)))
        assertEquals(VisualWindowEvents.Check.TARGET_EVENT,proof(42,system,false,true,1))
        assertEquals(VisualWindowEvents.Check.BAR_EVENT,proof(51,system,false,false,1))
    }

    @Test fun paintOnlyGenerationMustBeAttestedTwiceAndCannotExcuseAnotherWindow() {
        val area = VisualWindowEvents.Box(0,31,200,300)
        val full = VisualWindowEvents.Box(0,0,200,400)
        val attached = VisualWindowEvents.Border(71,8)
        fun check(id: Int = 71, kind: VisualWindowEvents.Kind = VisualWindowEvents.Kind.GEOMETRY,
                  seen: VisualWindowEvents.Border? = attached, active: Boolean = false,
                  type: VisualWindowEvents.Type = VisualWindowEvents.Type.ACCESSIBILITY_OVERLAY,
                  flags: Int = 3, latest: VisualWindowEvents.Border? = attached): VisualWindowEvents.Check {
            changes.record(1,id,kind,VisualWindowEvents.Geometry(type,false,!active,full,seen),flags)
            return changes.check(0,1,own,bars,42,area,3,border=latest)
        }
        val ok = VisualWindowEvents.Check.MASKED_CHROME
        assertEquals(ok, check())
        assertEquals(ok, check(kind=VisualWindowEvents.Kind.OWN_STATE))
        assertEquals(VisualWindowEvents.Check.TARGET_EVENT, check(id=42))
        for (bad in listOf(check(id=77), check(seen=null), check(latest=null),
            check(latest=attached.copy(attachment=9)), check(active=true),
            check(type=VisualWindowEvents.Type.SYSTEM), check(flags=4),
            check(kind=VisualWindowEvents.Kind.FOCUS), check(kind=VisualWindowEvents.Kind.TOPOLOGY))) {
            org.junit.Assert.assertNotEquals(ok,bad)
        }
    }
}
