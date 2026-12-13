package com.wangzan101.mika.cloud

import java.awt.BasicStroke
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Host JVM only. Paths are independent of the projection renderer. */
class V36GlyphsTest {
    private val black = Color(19, 30, 41)
    private val white = Color(248, 251, 255)

    private fun canvas(
        portrait: Boolean = true,
        dark: Boolean = false,
        paint: java.awt.Graphics2D.() -> Unit,
    ): BufferedImage {
        val src = BufferedImage(if (portrait) 340 else 620, if (portrait) 620 else 340, BufferedImage.TYPE_INT_ARGB)
        val g = src.createGraphics()
        try {
            g.color = if (dark) black else white
            g.fillRect(0, 0, src.width, src.height)
            g.color = if (dark) white else black
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.stroke = BasicStroke(7f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g.paint()
        } finally { g.dispose() }
        return src
    }

    private fun java.awt.Graphics2D.arrow() {
        drawLine(84, 132, 168, 132)
        drawLine(168, 132, 144, 108)
        drawLine(168, 132, 144, 156)
    }
    private fun glyphs(b: BufferedImage) = V36Glyphs.detect(b.width, b.height) { y, row ->
        b.getRGB(0, y, b.width, 1, row, 0, b.width)
    }

    @Test fun recognizesIndependentArrowsAcrossDirectionsContrastDensityAndOrientation() {
        for (i in 0..3) for (dark in listOf(true, false)) for (scale in listOf(.62, 1.0, 1.42)) {
            val src = canvas(i % 2 == 0, dark) {
                translate(135.0, 139.0)
                rotate(Math.PI * i / 2)
                scale(scale, scale)
                translate(-126.0, -132.0)
                arrow()
            }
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
        b.setRGB(240, 220, Color(244, 251, 255).rgb)
        val second = glyphs(b).single()
        assertEquals(first.box, second.box)
        assertNotEquals(first, second)
        assertEquals("VisualRegion", second.toString())
    }
    @Test fun ignoresUnsupportedComponentsBordersAndAdjacentPrivateInk() {
        assertTrue(glyphs(canvas { }).isEmpty())
        assertTrue(glyphs(canvas { drawOval(78, 118, 83, 60) }).isEmpty())
        assertTrue(glyphs(canvas { fillRoundRect(78, 118, 83, 60, 18, 18) }).isEmpty())
        assertTrue(glyphs(canvas { drawString("private 123456", 60, 80) }).isEmpty())
        assertTrue(glyphs(canvas { arrow(); drawLine(80, 80, 168, 174) }).isEmpty())
        assertTrue(glyphs(canvas { arrow(); fillRect(174, 116, 5, 12) }).isEmpty())
        assertTrue(glyphs(canvas { translate(-80, 0); arrow() }).isEmpty())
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
