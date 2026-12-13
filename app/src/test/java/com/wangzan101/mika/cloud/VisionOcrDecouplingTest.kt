package com.wangzan101.mika.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class VisionOcrDecouplingTest {
    @Test
    fun multimodalProceedsWhenOcrUnavailableOrEmpty() {
        val d1 = decideVisionRoute(isSecureOrPrivate = false, ocrSucceeded = false, ocrLineCount = 0)
        assertEquals(VisionRouteAction.ALLOW_MULTIMODAL_SAFE_FRAME, d1.action)
        assertFalse(d1.ocrAttached)
        assertEquals(81_920, d1.maxBytes)

        val d2 = decideVisionRoute(isSecureOrPrivate = false, ocrSucceeded = true, ocrLineCount = 0)
        assertEquals(VisionRouteAction.ALLOW_MULTIMODAL_SAFE_FRAME, d2.action)
        assertFalse(d2.ocrAttached)
    }

    @Test
    fun privateSurfaceStillBlocked() {
        val d = decideVisionRoute(isSecureOrPrivate = true, ocrSucceeded = true, ocrLineCount = 12)
        assertEquals(VisionRouteAction.BLOCK_PRIVATE_SURFACE, d.action)
    }
}