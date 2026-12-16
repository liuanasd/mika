package com.wangzan101.mika.capsule

import org.junit.Assert.*
import org.junit.Test

class IslandDockTest {
    @Test fun leftAndRightHolesMirrorTheSameSafeTopDock() {
        val left = IslandDock.place(2400,1080,120,0,0,48,3f,null,0,null)
        val right = IslandDock.place(2400,1080,0,0,120,48,3f,null,0,null)
        assertTrue(left.landscape)
        assertEquals(60, left.x)
        assertEquals(-left.x, right.x)
        assertEquals(6,left.top)
        assertEquals(left.top,right.top)
        assertEquals(0f,left.gapDp,0f)
        assertTrue(left.heightDp * 3 + left.top <= 540)
        assertTrue(left.widthDp * 3 < 2400 - 120)
    }

    @Test fun landscapeAvoidsActualTopNotchAndBoundsUserOffset() {
        val dock = IslandDock.place(3200,1440,96,120,96,72,4f,
            IslandDock.Camera(1560,1640,120),32,null)
        assertTrue(dock.landscape)
        assertEquals(0f,dock.gapDp,0f)
        assertEquals(0,dock.x)
        assertEquals(160,dock.top)
    }

    @Test fun portraitKeepsSmallCameraLaneAndLargeNotchUsesFullInset() {
        val small = IslandDock.place(1080,2400,0,120,0,66,3f,
            IslandDock.Camera(497,583,102),0,null)
        val wide = IslandDock.place(1080,2400,0,120,0,66,3f,
            IslandDock.Camera(270,810,120),0,null)
        assertFalse(small.landscape)
        assertTrue(small.gapDp > 0 && small.top < 120)
        assertEquals(0f,wide.gapDp,0f)
        assertTrue(wide.top >= 120)
    }

    @Test fun keyboardCannotMoveTheCardTowardCenter() {
        val dock = IslandDock.place(2400,1080,120,0,0,48,3f,null,0,395)
        assertEquals(6,dock.top)
        assertTrue(dock.heightDp * 3 + dock.top <= 395)
    }

    @Test fun keyboardTakesPriorityOverDesignPaddingAndMinimumPanelHeight() {
        val fullHeader = IslandDock.place(2400, 1080, 120, 48, 0, 48, 3f, null, 8, 270)
        assertEquals(54, fullHeader.top)
        assertEquals(72f, fullHeader.heightDp, 0f)
        val tight = IslandDock.place(2400, 1080, 120, 48, 0, 48, 3f, null, 8, 222)
        assertEquals(48, tight.top)
        assertEquals(58f, tight.heightDp, 0f)
        val covered = IslandDock.place(2400, 1080, 120, 48, 0, 48, 3f, null, 8, 0)
        assertEquals(48, covered.top)
        assertEquals(46f, covered.heightDp, 0f)
    }

    @Test fun shortLandscapePanelStillStaysInTheTopHalf() {
        val dock = IslandDock.place(1280, 480, 60, 60, 0, 30, 3f, null, 8, null)
        assertEquals(60, dock.top)
        assertEquals(60f, dock.heightDp, 0f)
    }

    @Test fun zeroA11yAppOverlayDocksBelowStatusBarWithoutCameraGap() {
        // iQOO 11S portrait: 1440x3200 @ 640dpi (density 4f), status bar insetTop=144.
        // TYPE_APPLICATION_OVERLAY passes camera=null so it sits strictly below StatusBar.
        val dock = IslandDock.place(1440, 3200, 0, 144, 0, 96, 4f, null, 0, null)
        assertFalse(dock.landscape)
        assertEquals(0f, dock.gapDp, 0f)
        assertTrue("Expected top >= 144 below StatusBar, got ${dock.top}", dock.top >= 144)
        assertEquals(156, dock.top)
    }
}
