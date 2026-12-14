package com.wangzan101.mika.cloud

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import org.junit.Assert.assertArrayEquals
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
        var normalized: ByteArray? = null
        for (background in listOf(white, black)) {
            val sample = symbols(background)
            val mark = sample.single()
            assertEquals(V36Glyphs.Shape.PLUS, mark.shape)
            assertEquals(mark, symbols(background).single())
            val bytes = requireNotNull(route.encodeIfPresent(36, true, false, 0, sample.size) { budget ->
                assertEquals(81_920, budget)
                HostJpeg.encode(render(mark), width)
            })
            assertTrue(bytes.size in 1..81_920)
            val decoded = HostJpeg.decode(bytes, width)
            assertTrue(decoded[100 * width + 100] and 255 < 80)
            assertTrue(decoded[10 * width + 10] and 255 > 230)
            assertTrue(decoded.count { it and 255 < 80 } in 760..800)
            normalized?.let { assertArrayEquals(it, bytes) }
            normalized = bytes
        }
        // Same shape and coordinates do not authorize an old frame.
        assertNotEquals(symbols(white).single(), symbols(black).single())
    }

    // Rasterize only the canonical strokes, never the source pixels.
    private fun render(mark: V36Glyphs.Mark): IntArray {
        val pixels = IntArray(width * width) { white }
        V36Glyphs.project(mark) { x, y, endX, endY, thickness ->
            val line = V36Glyphs.Stroke(x, y, endX, endY)
            for (py in 0 until width) for (px in 0 until width) {
                if (line.distance2(px + .5f, py + .5f) <= thickness * thickness / 4) {
                    pixels[py * width + px] = black
                }
            }
        }
        assertEquals(781, pixels.count { it == black })
        for (offset in -25..25) {
            assertEquals(black, pixels[100 * width + 100 + offset])
            assertEquals(black, pixels[(100 + offset) * width + 100])
        }
        assertEquals(white, pixels[80 * width + 80])
        return pixels
    }

    // Android's compile bootclasspath lacks java.desktop. Resolve the real JPEG codec
    // on the local Gradle test JVM only. Missing codecs fail the test, never skip it.
    private object HostJpeg {
        private val rgb = Class.forName("java.awt.image.BufferedImage")
        private val codec = Class.forName("javax.imageio.ImageIO")
        private val int = requireNotNull(Int::class.javaPrimitiveType)
        private val region = arrayOf(int, int, int, int, IntArray::class.java, int, int)

        fun encode(pixels: IntArray, size: Int): ByteArray {
            val image = rgb.getConstructor(int, int, int).newInstance(size, size, rgb.getField("TYPE_INT_RGB").getInt(null))
            rgb.getMethod("setRGB", *region).invoke(image, 0, 0, size, size, pixels, 0, size)
            val stream = ByteArrayOutputStream()
            val memory = Class.forName("javax.imageio.stream.MemoryCacheImageOutputStream")
                .getConstructor(OutputStream::class.java).newInstance(stream) as Closeable
            memory.use {
                val write = codec.getMethod("write", Class.forName("java.awt.image.RenderedImage"),
                    String::class.java, Class.forName("javax.imageio.stream.ImageOutputStream"))
                check(write.invoke(null, image, "JPEG", it) == true)
            }
            val bytes = stream.toByteArray()
            return bytes.copyOf(requireNotNull(VisualJpeg.stripMetadata(bytes)))
        }

        fun decode(bytes: ByteArray, size: Int): IntArray {
            val memory = Class.forName("javax.imageio.stream.MemoryCacheImageInputStream")
                .getConstructor(InputStream::class.java).newInstance(bytes.inputStream())
            val read = codec.getMethod("read", Class.forName("javax.imageio.stream.ImageInputStream"))
            val image = requireNotNull(read.invoke(null, memory))
            assertEquals(size, rgb.getMethod("getWidth").invoke(image))
            assertEquals(size, rgb.getMethod("getHeight").invoke(image))
            return rgb.getMethod("getRGB", *region).invoke(image, 0, 0, size, size, null, 0, size) as IntArray
        }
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
