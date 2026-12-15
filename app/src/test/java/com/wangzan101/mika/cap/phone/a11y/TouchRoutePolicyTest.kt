package com.wangzan101.mika.cap.phone.a11y

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchRoutePolicyTest {
    @Test fun detectsGameAndCanvasTreesWithoutBlockingNormalApps() {
        assertTrue(TouchRoutePolicy.isGameOrCanvasTree(0, emptyList()))
        assertTrue(TouchRoutePolicy.isGameOrCanvasTree(2, listOf("android.widget.FrameLayout", "android.view.SurfaceView")))
        assertTrue(TouchRoutePolicy.isGameOrCanvasTree(1, listOf("android.opengl.GLSurfaceView")))
        assertFalse(TouchRoutePolicy.isGameOrCanvasTree(12, listOf("android.widget.FrameLayout", "android.view.SurfaceView")))
        assertFalse(TouchRoutePolicy.isGameOrCanvasTree(3, listOf("android.widget.FrameLayout", "android.widget.TextView", "android.widget.Button")))
    }

    @Test fun prefersShellTouchInLandscapeOrGameOrCarefulAppWhenShellAlive() {
        assertTrue(TouchRoutePolicy.shouldPreferShellTouch(5, true, carefulApp = false, screenWidth = 1600, screenHeight = 720, hasGameOrCanvasSurface = false))
        assertTrue(TouchRoutePolicy.shouldPreferShellTouch(5, true, carefulApp = false, screenWidth = 720, screenHeight = 1600, hasGameOrCanvasSurface = true))
        assertTrue(TouchRoutePolicy.shouldPreferShellTouch(5, true, carefulApp = true, screenWidth = 720, screenHeight = 1600, hasGameOrCanvasSurface = false))
        assertTrue(TouchRoutePolicy.shouldPreferShellTouch(5, true, carefulApp = false, screenWidth = 720, screenHeight = 1600, hasGameOrCanvasSurface = false))
        assertFalse(TouchRoutePolicy.shouldPreferShellTouch(5, false, carefulApp = true, screenWidth = 1600, screenHeight = 720, hasGameOrCanvasSurface = true))
        assertTrue(TouchRoutePolicy.shouldPreferShellTouch(0, true, carefulApp = true, screenWidth = 1600, screenHeight = 720, hasGameOrCanvasSurface = true))
        assertFalse(TouchRoutePolicy.shouldPreferShellTouch(0, true, carefulApp = false, screenWidth = 720, screenHeight = 1600, hasGameOrCanvasSurface = false))
    }

    @Test fun enforcesMultiFrameHoldDurationInLandscapeAndGames() {
        assertEquals(TouchRoutePolicy.MIN_GAME_PRESS_MS, TouchRoutePolicy.effectivePressMs(28L, landscape = true, hasGameOrCanvasSurface = false))
        assertEquals(TouchRoutePolicy.MIN_GAME_PRESS_MS, TouchRoutePolicy.effectivePressMs(35L, landscape = false, hasGameOrCanvasSurface = true))
        assertEquals(95L, TouchRoutePolicy.effectivePressMs(95L, landscape = true, hasGameOrCanvasSurface = true))
        assertEquals(30L, TouchRoutePolicy.effectivePressMs(30L, landscape = false, hasGameOrCanvasSurface = false))
    }
}
