package com.wangzan101.mika.cap.phone.vision

import android.view.Surface
import com.wangzan101.mika.cap.phone.a11y.DisplayRotationMath
import com.wangzan101.mika.cap.phone.a11y.OverlayExclusion
import com.wangzan101.mika.cap.phone.a11y.RectBounds
import com.wangzan101.mika.core.screen.uistate.VisibleTextLine
import com.wangzan101.mika.ui.ToolLabels
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class IconDetectorAndLandscapeTest {
    @Test
    fun iconBoxDetectorDegradesGracefullyWhenWeightsMissing() = runTest {
        val missingFile = File("nonexistent-models-dir/icon_detect.onnx")
        val detector = IconBoxDetector(missingFile)
        assertFalse(detector.isModelAvailable())
        val boxes = detector.detect(byteArrayOf(1, 2, 3, 4))
        assertTrue(boxes.isEmpty())
    }

    @Test
    fun yolov8OutputDecodingRescalesAndDeduplicatesViaNms() {
        // 5 channels x 3 boxes on 640x640 letterbox from 1280x720 landscape image (scale=0.5, padX=0, padY=140)
        val matrix = arrayOf(
            floatArrayOf(320f, 322f, 600f), // cx
            floatArrayOf(320f, 321f, 200f), // cy
            floatArrayOf(64f, 62f, 40f),    // w
            floatArrayOf(64f, 60f, 40f),    // h
            floatArrayOf(0.92f, 0.65f, 0.80f), // conf
        )
        val boxes = IconBoxDetector.decodeYoloMatrix(
            matrix = matrix,
            srcW = 1280,
            srcH = 720,
            scale = 0.5f,
            padX = 0f,
            padY = 140f,
            confThreshold = 0.25f,
            iouThreshold = 0.45f,
        )
        // First two boxes heavily overlap -> NMS keeps 2 boxes total
        assertEquals(2, boxes.size)
        assertEquals(0.92f, boxes[0].confidence, 0.001f)
        // Center box (320, 320) -> center in normalized 0..999 near (500, 500)
        val cx = (boxes[0].bounds[0] + boxes[0].bounds[2]) / 2
        val cy = (boxes[0].bounds[1] + boxes[0].bounds[3]) / 2
        assertTrue("cx=$cx", cx in 498..501)
        assertTrue("cy=$cy", cy in 498..501)
    }

    @Test
    fun landscapeRotationMathAlignsBitmapAndDisplayCoordinates() {
        // Upright landscape bitmap already matches landscape display -> no secondary rotation
        assertEquals(
            0,
            DisplayRotationMath.ocrRotationDegrees(2400, 1080, 2400, 1080, Surface.ROTATION_90),
        )
        assertEquals(
            0,
            DisplayRotationMath.ocrRotationDegrees(2400, 1080, 2400, 1080, Surface.ROTATION_270),
        )
        // Landscape bitmap must still pass 0 even if display metrics momentarily lag as portrait
        assertEquals(
            0,
            DisplayRotationMath.ocrRotationDegrees(2400, 1080, 1080, 2400, Surface.ROTATION_90),
        )
        // Unrotated portrait buffer on landscape ROTATION_90 display -> pass 90 degrees & swap logical W/H
        val deg = DisplayRotationMath.ocrRotationDegrees(1080, 2400, 2400, 1080, Surface.ROTATION_90)
        assertEquals(90, deg)
        assertEquals(2400 to 1080, DisplayRotationMath.logicalSizeForRotation(1080, 2400, deg))
    }

    @Test
    fun toolLabelsLocalizesRawPhoneToolNames() {
        assertEquals("点击", ToolLabels.localizeStepLabel("phone_tap", useResources = false))
        assertEquals("截图", ToolLabels.localizeStepLabel("phone_screenshot", useResources = false))
        assertEquals("正在看屏幕", ToolLabels.localizeStepLabel("正在phone_observe", useResources = false))
        assertEquals("执行 点击", ToolLabels.localizeStepLabel("执行 phone_tap", useResources = false))
        assertEquals("查看对话记录", ToolLabels.localizeStepLabel("history_read", useResources = false))
        assertEquals("查看技能", ToolLabels.localizeStepLabel("skill_read", useResources = false))
    }

    @Test
    fun ocrFilterDropsDynamicIslandLinesAndKeepsGameButtons() {
        val banner = RectBounds(left = 1100, top = 0, right = 2100, bottom = 180)
        val lines = listOf(
            VisibleTextLine("主屏 点击 00:12 中止", bounds = listOf(400, 40, 600, 95)),
            VisibleTextLine("开始游戏", bounds = listOf(456, 753, 538, 797)),
            VisibleTextLine("换区>", bounds = listOf(601, 660, 629, 683)),
        )
        val filtered = OverlayExclusion.filterOutExcludedOcrLines(lines, 3200, 1440, banner)
        assertEquals(listOf("开始游戏", "换区>"), filtered.map { it.text })
    }
}
