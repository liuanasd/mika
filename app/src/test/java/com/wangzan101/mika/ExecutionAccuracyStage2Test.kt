package com.wangzan101.mika

import com.wangzan101.mika.cloud.AntiBanController
import com.wangzan101.mika.cloud.FrameGeometry
import com.wangzan101.mika.cloud.PlanFrame
import com.wangzan101.mika.cloud.VisualGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class ExecutionAccuracyStage2Test {

    @Test
    fun stage2SmallTargetAndNullBox100kIterationsHaveZeroOutOfBoundsMisses() {
        val rng = Random(20261217)
        val sizes = listOf(8, 12, 16, 24, 32)
        val cx = 540
        val cy = 204
        for (size in sizes) {
            val half = size / 2
            val left = cx - half
            val top = cy - half
            val right = cx + half
            val bottom = cy + half
            var missWithBox = 0
            var missNullBox = 0
            repeat(100_000) {
                val (x1, y1) = AntiBanController.gaussianPointInBounds(
                    x = cx, y = cy,
                    displayLeft = 0, displayTop = 0, displayRight = 1080, displayBottom = 2400,
                    boxLeft = left, boxTop = top, boxRight = right, boxBottom = bottom,
                    enabled = true, rng = rng,
                )
                if (x1 !in left..right || y1 !in top..bottom) missWithBox++

                // Pure-vision tap (targetBox == null) MUST preserve exact AI coordinate (0px jitter)!
                val (x2, y2) = AntiBanController.gaussianPointInBounds(
                    x = cx, y = cy,
                    displayLeft = 0, displayTop = 0, displayRight = 1080, displayBottom = 2400,
                    boxLeft = null, boxTop = null, boxRight = null, boxBottom = null,
                    enabled = true, rng = rng,
                )
                if (x2 != cx || y2 != cy) missNullBox++
            }
            assertEquals("size=${size}x$size with box must have 0% miss rate", 0, missWithBox)
            assertEquals("size=${size}x$size with null box must preserve exact AI coordinate", 0, missNullBox)
        }
    }

    @Test
    fun stage2UnifiedGeometryCropRenormalizationAndLandscapeAndSecondaryBounds() {
        // 1. Audit experiment: 1080x2400 display, screenshot cropped 120px top & bottom, button at Y=184..224 (center Y=204).
        val croppedGeo = FrameGeometry(
            displayId = 0,
            displayWidth = 1080,
            displayHeight = 2400,
            captureWidth = 1080,
            captureHeight = 2160,
            cropLeft = 0,
            cropTop = 120,
            cropRight = 1080,
            cropBottom = 2280,
        )
        // Full-screen normalized box of Y=184..224 on 2400px height -> [463, 77, 537, 93].
        val fullNorm = listOf(463, 77, 537, 93)
        val cropNorm = croppedGeo.fullScreenNormToCropNorm(fullNorm)
        assertNotNull(cropNorm)
        val normCenterX = (cropNorm!![0] + cropNorm[2]) / 2
        val normCenterY = (cropNorm[1] + cropNorm[3]) / 2
        val (_, mappedY) = croppedGeo.normToScreen(normCenterX, normCenterY)
        assertTrue("expected mappedY within 2px of 204 (not 304!), got $mappedY", abs(mappedY - 204) <= 2)

        // 2. Landscape 2400x1080 (e.g. CF mobile): height MUST stay 1080, never coerced to 1280!
        val landscape = FrameGeometry.fullDisplay(displayId = 0, width = 2400, height = 1080, rotation = 1)
        assertTrue(landscape.isLandscape)
        assertEquals(1080, landscape.displayHeight)
        val (lx, ly) = landscape.normToScreen(950, 950)
        assertTrue("landscape X out of bounds: $lx", lx in 0 until 2400)
        assertTrue("landscape Y out of bounds (must stay < 1080): $ly", ly in 0 until 1080)

        // 3. VirtualDisplay 720x1600 uses identical coordinate mapper with distinct displayId=7.
        val vdGeo = FrameGeometry.fullDisplay(displayId = 7, width = 720, height = 1600, frameSeq = 12L)
        assertFalse(vdGeo.compatibleWith(landscape))
        val (vx, vy) = vdGeo.normToScreen(500, 500)
        assertTrue(abs(vx - 360) <= 1 && abs(vy - 800) <= 1)
    }

    @Test
    fun stage2PureShellFrameDoesNotAdvertiseUnimplementedMultiTouch() {
        val shellFrame = PlanFrame(
            pkg = "com.tencent.tmgp.cf",
            version = "1.0",
            stamp = "shell:0:com.tencent.tmgp.cf:1:1",
            window = 1,
            generation = 1L,
            items = emptyList(),
            visualGate = VisualGate.ELIGIBLE,
            supportsMultiTouch = false,
        )
        assertFalse("pure shell frame must not advertise unimplemented multi_touch", "multi_touch" in shellFrame.caps)
        assertTrue("tap" in shellFrame.caps)
        assertTrue("swipe" in shellFrame.caps)
    }
}
