package com.wangzan101.mika.cloud

import java.awt.BasicStroke
import java.awt.Color
import java.awt.geom.Line2D
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic JVM pixels only. The phone still needs a bound, non-secure per-window
 * capture and a second matching inspection before encoding these canonical strokes. */
class VisionBusyProjectionTest {
    private val width = 200
    private val white = 0xffffffff.toInt()
    private val black = 0xff000000.toInt()
    private val route = decideVisionRoute(false, false, 0)

    private fun symbols(background: Int = white, drawPlus: Boolean = true, extra: (Int, IntArray) -> Unit = { _, _ -> }) =
        V36Glyphs.detect(width, width, iconsOnly = true) { y, row ->
            row.fill(background)
            if (drawPlus) {
                val ink = if (background == white) black else white
                if (y in 70..130) row.fill(ink, 97, 104)
                if (y in 97..103) row.fill(ink, 70, 131)
            }
            extra(y, row)
        }

    @Test fun busySlotIsNotAnAuthorizationOrAnOcrRetry() {
        assertEquals(VisionOcrLane.READ, VisionOcrLane.select(false, 36, true, false))
        assertEquals(VisionOcrLane.ICONS_ONLY, VisionOcrLane.select(true, 34, true, false))
        assertEquals(VisionOcrLane.ICONS_ONLY, VisionOcrLane.select(true, 36, false, true))
        assertEquals(VisionOcrLane.UNAVAILABLE, VisionOcrLane.select(true, 33, true, false))
        assertEquals(VisionOcrLane.UNAVAILABLE, VisionOcrLane.select(true, 36, false, false))
    }

    @Test fun busySlotAdmitsFreshClosedIconsWithoutAttachingOcr() {
        assertFalse(route.ocrAttached)
        for (background in listOf(white, black)) {
            val sample = symbols(background)
            val mark = sample.single()
            assertEquals(V36Glyphs.Shape.PLUS, mark.shape)
            assertEquals(mark, symbols(background).single())
            val bytes = requireNotNull(route.encodeIfPresent(36, true, false, 0, sample.size) { budget ->
                assertEquals(81_920, budget)
                renderOnHost(mark)
            })
            assertTrue(bytes.size in 1..81_920)
            val decoded = ImageIO.read(MemoryCacheImageInputStream(bytes.inputStream()))
            assertEquals(width, decoded.width)
            assertEquals(width, decoded.height)
            assertTrue(decoded.getRGB(100, 100) and 255 < 80)
            assertTrue(decoded.getRGB(10, 10) and 255 > 230)
        }
        // Same shape and coordinates do not authorize an old frame.
        assertNotEquals(symbols(white).single(), symbols(black).single())
    }

    // JVM-only rasterizer/codec in place of Android Canvas and Bitmap.compress.
    // It only receives production line art, never the original pixel buffer.
    private fun renderOnHost(mark: V36Glyphs.Mark): ByteArray {
        val image = BufferedImage(width, width, BufferedImage.TYPE_INT_RGB)
        val canvas = image.createGraphics()
        try {
            canvas.color = Color.WHITE
            canvas.fillRect(0, 0, width, width)
            canvas.color = Color.BLACK
            V36Glyphs.project(mark) { x, y, endX, endY, thickness ->
                canvas.stroke = BasicStroke(thickness, BasicStroke.CAP_ROUND, BasicStroke.JOIN_MITER)
                canvas.draw(Line2D.Float(x, y, endX, endY))
            }
        } finally { canvas.dispose() }
        val stream = ByteArrayOutputStream()
        MemoryCacheImageOutputStream(stream).use { check(ImageIO.write(image, "JPEG", it)) }
        val data = stream.toByteArray()
        return data.copyOf(requireNotNull(VisualJpeg.stripMetadata(data)))
    }

    @Test fun blankUnknownMixedTransparentAndTruncatedCanvasesHaveNoIconAuthority() {
        for (bg in listOf(white, black)) assertTrue(symbols(bg, drawPlus = false).isEmpty())
        for (hasIcon in listOf(false, true)) {
            assertTrue(symbols(drawPlus = hasIcon) { y, row ->
                if (y in 12..32) row.fill(black, 10, 15)
            }.isEmpty())
        }
        assertTrue(symbols { y, row -> if (y == 16) row[17] = 0xfffefefe.toInt() }.isEmpty())
        assertTrue(symbols { y, row -> if (y == 16) row[17] = 0 }.isEmpty())
        assertTrue(symbols { y, row -> if (y > 98) row.fill(white) }.isEmpty())
        assertTrue(V36Glyphs.detect(720, 2049, iconsOnly = true) { _, _ -> error("oversized") }.isEmpty())
    }

    @Test fun privateEmptyTextOnlyLegacyAndRebindNeverInvokeEncoder() {
        val protected = decideVisionRoute(true, false, 0)
        assertNull(protected.encodeIfPresent(36, true, false, 0, 1) { error("S1/S2") })
        assertNull(route.encodeIfPresent(36, true, false, 0, 0) { error("empty") })
        assertNull(route.encodeIfPresent(36, true, false, 1, 0) { error("no OCR") })
        assertNull(route.encodeIfPresent(36, false, false, 0, 1) { error("text only") })
        assertNull(route.encodeIfPresent(33, true, false, 0, 1) { error("legacy") })
        assertNull(route.encodeIfPresent(36, true, true, 0, 1) { error("rebind") })
    }

    @Test fun oversizedOrEmptyProjectionFailsClosedAndScrubsTheRejectedBuffer() {
        val oversized = ByteArray(81_921) { 33 }
        assertNull(route.encodeIfPresent(36, true, false, 0, 1) { oversized })
        assertTrue(oversized.all { it == 0.toByte() })
        assertNull(route.encodeIfPresent(36, true, false, 0, 1) { byteArrayOf() })
        val truncated = byteArrayOf(-1, -40, -1, -64, 0, 11, 8, 0, 16)
        assertNull(route.encodeIfPresent(36, true, false, 0, 1) { truncated })
        assertTrue(truncated.all { it == 0.toByte() })
    }
}
