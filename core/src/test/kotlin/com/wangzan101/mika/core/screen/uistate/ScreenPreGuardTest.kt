package com.wangzan101.mika.core.screen.uistate

import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenPreGuardTest {
    @Test
    fun toPxSafeAgainstZeroAndOutOfRangeCoords() {
        assertEquals(0, toPx(500, 0))
        assertEquals(0, toPx(-20, 1080))
        assertEquals(1079, toPx(1200, 1080))
        assertEquals(1079, toPx(999, 1080))
    }
}
