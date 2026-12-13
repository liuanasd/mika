package com.wangzan101.mika.cloud

import com.wangzan101.mika.cap.phone.a11y.VisualWindowEvents
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V36NativeReadTest {
    private val initial = VisualWindowEvents.Box(0, 0, 1440, 3200)
    private val safe = VisualWindowEvents.Check.MASKED_CHROME
    private val read = PlanControl("r1", "", "Article title", "TextView", false, false, false,
        "", null, false, "0/1", false, "")
    private fun permitted(verdict: VisualWindowEvents.Check = safe, focus: Int = 3,
                          bounds: VisualWindowEvents.Box = initial, from: Long? = 10,
                          end: Long = 11, latest: Long = end) =
        V36NativeRead.matches(verdict, focus, initial, bounds, from, end, latest)

    @Test fun onlyInertNativeTextCanUseThisProof() {
        assertTrue(V36NativeRead.passive(listOf(read)))
        assertFalse(V36NativeRead.passive(emptyList()))
        for (bad in listOf(read.copy(text = " "), read.copy(clickable = true), read.copy(editable = true),
                read.copy(scrollable = true), read.copy(checked = false), read.copy(protectedParent = true),
                read.copy(bounds1000 = listOf(1,2,3,4)), read.copy(actionLabel = "open"))) {
            assertFalse(V36NativeRead.passive(listOf(read, bad)))
        }
    }

    @Test fun targetMotionForeignOverlayAndMissingHistoryRemainRejected() {
        val log = VisualWindowEvents()
        val target = 42
        val bar = 51
        val area = VisualWindowEvents.Box(0, 144, 1440, 3128)
        val edge = VisualWindowEvents.Box(0, 3128, 1440, 3200)
        fun check(id: Int, type: VisualWindowEvents.Type, kind: VisualWindowEvents.Kind): Boolean {
            log.record(11, id, kind, VisualWindowEvents.Geometry(type, false, true, edge), 1)
            return permitted(log.check(10, 11, emptySet(), setOf(bar), target, area, 1))
        }
        assertTrue(check(bar, VisualWindowEvents.Type.SYSTEM, VisualWindowEvents.Kind.GEOMETRY))
        assertFalse(check(target, VisualWindowEvents.Type.APP, VisualWindowEvents.Kind.GEOMETRY))
        assertFalse(check(77, VisualWindowEvents.Type.SYSTEM, VisualWindowEvents.Kind.GEOMETRY))
        assertFalse(check(77, VisualWindowEvents.Type.ACCESSIBILITY_OVERLAY, VisualWindowEvents.Kind.GEOMETRY))
        assertFalse(check(bar, VisualWindowEvents.Type.SYSTEM, VisualWindowEvents.Kind.FOCUS))
        for (v in VisualWindowEvents.Check.entries) if (v != safe) assertFalse(permitted(v))
    }

    @Test fun exactFocusGeometryAndLatestGenerationAreRequired() {
        assertTrue(permitted())
        for (x in 0..2) assertFalse(permitted(focus = x))
        assertFalse(permitted(bounds = initial.copy(right = 1439)))
        assertFalse(permitted(from = null))
        assertFalse(permitted(from = -1))
        assertFalse(permitted(from = 11))
        assertFalse(permitted(latest = 12))
    }
}
