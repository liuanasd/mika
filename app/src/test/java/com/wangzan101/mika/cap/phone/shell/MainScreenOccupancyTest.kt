package com.wangzan101.mika.cap.phone.shell

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainScreenOccupancyTest {
    @Test fun fullscreenTranslucentAppOnTopDoesNotMarkBuriedAppAsInUse() {
        // OriginOS / Android 16: Douyin + Mika fullscreen tasks carry translucent=true,
        // causing WindowManager to report isVisible=true on background BOSS Zhipin underneath.
        val rows = listOf(
            MainScreenTaskRow(matchesTarget = false, isVisible = true, isFullscreen = true, isSystemOverlay = false), // Douyin
            MainScreenTaskRow(matchesTarget = false, isVisible = true, isFullscreen = true, isSystemOverlay = false), // Mika
            MainScreenTaskRow(matchesTarget = true, isVisible = true, isFullscreen = true, isSystemOverlay = false),  // BOSS Zhipin buried
        )
        assertFalse(MainScreenOccupancy.isPackageInUse(rows))
    }

    @Test fun targetAppAtTopOfMainScreenIsInUse() {
        val rows = listOf(
            MainScreenTaskRow(matchesTarget = true, isVisible = true, isFullscreen = true, isSystemOverlay = false),
            MainScreenTaskRow(matchesTarget = false, isVisible = false, isFullscreen = true, isSystemOverlay = false),
        )
        assertTrue(MainScreenOccupancy.isPackageInUse(rows))
    }

    @Test fun targetAppVisibleInSplitScreenWithAnotherAppIsStillInUse() {
        val rows = listOf(
            MainScreenTaskRow(matchesTarget = false, isVisible = true, isFullscreen = false, isSystemOverlay = false), // Douyin split-screen
            MainScreenTaskRow(matchesTarget = true, isVisible = true, isFullscreen = false, isSystemOverlay = false),  // BOSS split-screen
        )
        assertTrue(MainScreenOccupancy.isPackageInUse(rows))
    }

    @Test fun targetAppBeneathSystemOverlayRemainsInUse() {
        val rows = listOf(
            MainScreenTaskRow(matchesTarget = false, isVisible = true, isFullscreen = true, isSystemOverlay = true),  // SystemUI / permission overlay
            MainScreenTaskRow(matchesTarget = true, isVisible = true, isFullscreen = true, isSystemOverlay = false),  // BOSS Zhipin
        )
        assertTrue(MainScreenOccupancy.isPackageInUse(rows))
    }

    @Test fun homeLauncherOnTopReleasesBuriedTargetApp() {
        val rows = listOf(
            MainScreenTaskRow(matchesTarget = false, isVisible = true, isFullscreen = true, isSystemOverlay = false), // Launcher
            MainScreenTaskRow(matchesTarget = true, isVisible = true, isFullscreen = true, isSystemOverlay = false),  // BOSS Zhipin
        )
        assertFalse(MainScreenOccupancy.isPackageInUse(rows))
    }
}
