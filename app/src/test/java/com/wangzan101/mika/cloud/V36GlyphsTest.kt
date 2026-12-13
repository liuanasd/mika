package com.wangzan101.mika.cloud

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A round brush and fixed pixel fixtures independent of the projection renderer. */
class V36GlyphsTest {
    private class Pixels(portrait: Boolean, dark: Boolean) {
        val width = if (portrait) 340 else 620
        val height = if (portrait) 620 else 340
        private val black = 0xff131e29.toInt()
        private val white = 0xfff8fbff.toInt()
        val ink = if (dark) white else black
        val rows = Array(height) { IntArray(width) { if (dark) black else white } }

        fun dot(cx: Double, cy: Double, radius: Double) {
            val reach = ceil(radius + 1).toInt()
            for (y in cy.toInt() - reach..cy.toInt() + reach) {
                for (x in cx.toInt() - reach..cx.toInt() + reach) {
                    if (x !in 0 until width || y !in 0 until height) continue
                    val d = hypot(x - cx, y - cy)
                    if (d <= radius) rows[y][x] = ink
                    else if (d <= radius + .5 && rows[y][x] != ink) rows[y][x] = 0xff808080.toInt()
                }
            }
        }

        fun drawLine(x: Int, y: Int, endX: Int, endY: Int, radius: Double = 3.5) {
            val count = maxOf(abs(endX - x), abs(endY - y), 1)
            for (i in 0..count) {
                val t = i.toDouble() / count
                dot(x + (endX - x) * t, y + (endY - y) * t, radius)
            }
        }

        fun arrow(turn: Int = 0, scale: Double = 1.0, cx: Int = 126, cy: Int = 132) {
            val angle = Math.PI * turn / 2
            fun x(dx: Int, dy: Int) = cx + (scale * (dx * cos(angle) - dy * sin(angle))).roundToInt()
            fun y(dx: Int, dy: Int) = cy + (scale * (dx * sin(angle) + dy * cos(angle))).roundToInt()
            for ((dx, dy) in listOf(-42 to 0, 18 to -24, 18 to 24)) {
                drawLine(x(dx, dy), y(dx, dy), x(42, 0), y(42, 0), 3.5 * scale)
            }
        }

        fun textSample() {
            // A fixed 3x5 font sample reading "PRIVATE 123456", independent of host fonts.
            val mask = listOf(
                "110 110 111 101 010 111 111   010 110 110 101 111 011",
                "101 101 010 101 101 010 100   110 001 001 101 100 100",
                "110 110 010 101 111 010 110   010 010 010 111 110 110",
                "100 101 010 101 101 010 100   010 100 001 001 001 101",
                "100 101 111 010 101 010 111   111 111 110 001 110 010",
            )
            for ((y, bits) in mask.withIndex()) for ((x, bit) in bits.withIndex()) {
                if (bit == '1') for (dy in 0..1) rows[70 + y * 2 + dy].fill(ink, 60 + x * 2, 62 + x * 2)
            }
        }
    }

    private fun canvas(
        portrait: Boolean = true,
        dark: Boolean = false,
        paint: Pixels.() -> Unit,
    ) = Pixels(portrait, dark).apply(paint)

    private fun glyphs(b: Pixels) = V36Glyphs.detect(b.width, b.height) { y, row ->
        b.rows[y].copyInto(row)
    }

    @Test fun recognizesIndependentArrowsAcrossDirectionsContrastDensityAndOrientation() {
        for (i in 0..3) for (dark in listOf(true, false)) for (scale in listOf(.62, 1.0, 1.42)) {
            val src = canvas(i % 2 == 0, dark) { arrow(i, scale, 135, 139) }
            val marks = glyphs(src)
            assertEquals("orientation=$i dark=$dark scale=$scale", 1, marks.size)
            val expected = listOf(V36Glyphs.Shape.RIGHT, V36Glyphs.Shape.DOWN, V36Glyphs.Shape.LEFT, V36Glyphs.Shape.UP)
            assertEquals(expected[i], marks.single().shape)
            val box = marks.single().box
            assertTrue(135 in box.x until box.x + box.w && 139 in box.y until box.y + box.h)
        }
    }
    @Test fun recognizesDistinctSymbolsNotOnlyNavigationArrows() {
        val b = canvas {
            drawLine(66, 80, 126, 80); drawLine(96, 50, 96, 110)
            drawLine(185, 83, 211, 108); drawLine(211, 108, 260, 58)
        }
        assertEquals(listOf(V36Glyphs.Shape.PLUS, V36Glyphs.Shape.CHECK), glyphs(b).map { it.shape })
    }
    @Test fun frameBindingIsExactEvenForSilentCanvasChangesAndLocalOnly() {
        val b = canvas { arrow() }
        val first = glyphs(b).single()
        assertEquals(first, glyphs(b).single())
        b.rows[220][240] = 0xfff4fbff.toInt()
        val second = glyphs(b).single()
        assertEquals(first.box, second.box)
        assertNotEquals(first, second)
        assertEquals("VisualRegion", second.toString())
    }
    @Test fun ignoresUnsupportedComponentsBordersAndAdjacentPrivateInk() {
        assertTrue(glyphs(canvas { }).isEmpty())
        assertTrue(glyphs(canvas {
            for (degree in 0 until 360) {
                val a = Math.toRadians(degree.toDouble())
                dot(119.5 + 41.5 * cos(a), 148 + 30 * sin(a), 3.5)
            }
        }).isEmpty())
        assertTrue(glyphs(canvas {
            for (y in 127..169) drawLine(87, y, 152, y, radius = 9.0)
        }).isEmpty())
        assertTrue(glyphs(canvas { textSample() }).isEmpty())
        assertTrue(glyphs(canvas { arrow(); drawLine(80, 80, 168, 174) }).isEmpty())
        assertTrue(glyphs(canvas { arrow(); for (y in 116..127) rows[y].fill(ink, 174, 179) }).isEmpty())
        assertTrue(glyphs(canvas { arrow(cx = 46) }).isEmpty())
        assertTrue(glyphs(canvas { drawLine(84, 132, 168, 132); drawLine(168, 132, 144, 108) }).isEmpty())
    }
    @Test fun boundsMemoryAndRejectsUntrustedDimensionsBeforeSampling() {
        var sampled = false
        for ((w, h) in listOf(-1 to 0, 720 to 2049, 800 to 800, Int.MAX_VALUE to Int.MAX_VALUE)) {
            assertTrue(V36Glyphs.detect(w, h) { _, _ -> sampled = true }.isEmpty())
        }
        assertFalse(sampled)
    }
}
