package com.wangzan101.mika.cloud

import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * An intentionally closed visual alphabet. Recognition is local and does not decide the
 * task. The model sees a canonical drawing in its original position, NOT a label, a
 * user-supplied shape or a crop of adjacent pixels. Unknown components are left blank.
 *
 * Only run for an already-authorized per-window capture after its masks and OCR privacy
 * vetoes. Complexity is bounded by the 720x2048 sampling budget. No bitmap is retained.
 */
internal object V36Glyphs {
    const val ROLE = "VisualRegion"
    private const val MAX_MARKS = 12
    private const val MAX_CANDIDATES = 160

    // These words only help the local explicit-prohibition guard. They are not model labels.
    enum class Shape(val guardWords: String) {
        RIGHT("右箭头 向右 前进 下一步 right arrow next forward"),
        LEFT("左箭头 向左 返回 上一步 left arrow previous back"),
        UP("上箭头 向上 up arrow"),
        DOWN("下箭头 向下 down arrow"),
        PLUS("添加 加号 新建 add plus"),
        CHECK("同意 对号 勾选 确认 check confirm accept");

        // Match explicit prohibitions against every synonym, but classify potential writes
        // using only the canonical local verb. E.g. forward also means "send a message".
        val actionLabel: String get() = guardWords.substringBefore(' ')
    }
    data class Box(val x: Int, val y: Int, val w: Int, val h: Int)
    data class Stroke(val x: Float, val y: Float, val endX: Float, val endY: Float) {
        private val dx = endX - x
        private val dy = endY - y
        private val len2 = dx * dx + dy * dy
        val length = hypot(dx, dy)
        fun distance2(px: Float, py: Float): Float {
            val t = (((px - x) * dx + (py - y) * dy) / len2).coerceIn(0f, 1f)
            val a = px - x - t * dx
            val b = py - y - t * dy
            return a * a + b * b
        }
    }

    /** No detachable coordinate, model text, RGB or confidence token on the wire. A different
     * masked canvas, even behind the same icon/window, invalidates the local rebind. */
    class Mark internal constructor(val shape: Shape, val box: Box, private val seal: ByteArray) {
        override fun equals(other: Any?): Boolean = other is Mark && shape == other.shape &&
            box == other.box && MessageDigest.isEqual(seal, other.seal)
        override fun hashCode() = 31 * shape.hashCode() + box.hashCode()
        override fun toString() = "VisualRegion"
    }

    /** Normalized, public line art for the closed alphabet. Never interpolate source pixels. */
    fun strokes(s: Shape, w: Int, h: Int, inset: Float): List<Stroke> {
        val x = w * 0.5f
        val y = h * 0.5f
        val r = w - inset
        val b = h - inset
        if (s == Shape.PLUS) return listOf(Stroke(inset, y, r, y), Stroke(x, inset, x, b))
        if (s == Shape.CHECK) return listOf(Stroke(inset, h * .55f, w * .35f, b),
            Stroke(w * .35f, b, r, inset))
        val vertical = s == Shape.UP || s == Shape.DOWN
        val main = if (vertical) b else r
        val cross = if (vertical) x else y
        val tip = if (s == Shape.RIGHT || s == Shape.DOWN) main else inset
        val tail = if (tip == main) inset else main
        val side = if (tip == main) tip - (cross - inset) else tip + (cross - inset)
        fun toTip(start: Float, edge: Float) = if (vertical) Stroke(edge, start, cross, tip)
            else Stroke(start, edge, tip, cross)
        return listOf(toTip(tail, cross), toTip(side, inset), toTip(side, cross * 2 - inset))
    }

    /** Only this canonical line art can enter the image sink. No source
     * pixels, storage handle, OCR text or local digest is passed to draw. */
    fun project(mark: Mark, draw: (Float, Float, Float, Float, Float) -> Unit) {
        val (x, y, w, h) = mark.box
        val width = maxOf(2f, minOf(w, h) * .12f)
        for (line in strokes(mark.shape, w, h, width / 2)) {
            draw(x + line.x, y + line.y, x + line.endX, y + line.endY, width)
        }
    }

    /**
     * Extract high-contrast, isolated connected components and prove both directions:
     * all three shaft/head strokes (or both strokes of a check/plus) must be present,
     * and no extraneous ink may be admitted outside those strokes. Do not guess on ties.
     */
    fun detect(w: Int, h: Int, iconsOnly: Boolean = false, readRow: (Int, IntArray) -> Unit): List<Mark> {
        val short = minOf(w, h)
        if (short !in 36..720 || maxOf(w, h) > 2048) return emptyList()
        val colors = ByteArray(w * h)
        val queue = IntArray(w * h)
        val row = IntArray(w)
        val raw = ByteBuffer.allocate(w * 4)
        val digest = MessageDigest.getInstance("SHA-256")
        // Without OCR's text veto, require a flat, opaque canvas containing
        // only admitted glyphs. One bit per pixel, never another bitmap.
        val unexplained = if (iconsOnly) java.util.BitSet(w * h) else null
        var background = 0
        try {
            for (y in 0 until h) {
                readRow(y, row)
                raw.asIntBuffer().put(row)
                digest.update(raw.array())
                for (x in 0 until w) {
                    val p = row[x]
                    if (unexplained != null) {
                        if (p ushr 24 != 255) return emptyList()
                        if (x == 0 && y == 0) background = p
                        if (p != background) unexplained.set(y * w + x)
                    }
                    val luma = 3 * (p ushr 16 and 255) + 6 * (p ushr 8 and 255) + (p and 255)
                    colors[y * w + x] = when {
                        p ushr 24 != 255 -> 0
                        luma < 1040 -> 1
                        luma > 1510 -> 2
                        else -> 0
                    }
                }
            }
            val seal = digest.digest()
            val result = ArrayList<Mark>()
            var candidates = 0
            for (i in colors.indices) {
                val ink = colors[i].toInt()
                if (ink !in 1..2) continue
                val visited = (ink or 4).toByte()
                colors[i] = visited
                queue[0] = i
                var n = 1
                var cursor = 0
                var l = w
                var t = h
                var r = 0
                var b = 0
                while (cursor < n) {
                    val p = queue[cursor++]
                    val y = p / w
                    val x = p - y * w
                    l = minOf(l, x); r = maxOf(r, x)
                    t = minOf(t, y); b = maxOf(b, y)
                    for (yy in maxOf(0, y - 1)..minOf(h - 1, y + 1)) {
                        val start = yy * w + maxOf(0, x - 1)
                        val end = yy * w + minOf(w - 1, x + 1)
                        for (j in start..end) if (colors[j].toInt() == ink) {
                            colors[j] = visited
                            queue[n++] = j
                        }
                    }
                }
                val box = Box(l, t, r + 1 - l, b + 1 - t)
                val span = minOf(box.w, box.h)
                if (span < 16 || maxOf(box.w, box.h) > minOf(short / 2, span * 3) ||
                    n !in (box.w * box.h / 12)..(box.w * box.h / 2)) continue
                val pad = maxOf(3, span / 7)
                if (l < pad || t < pad || r + pad >= w || b + pad >= h) continue
                if (++candidates > MAX_CANDIDATES) return emptyList()
                // A full, flat opposite-tone surround rejects fragments of text and photos.
                var isolated = true
                outer@ for (y in t - pad..b + pad) for (x in l - pad..r + pad) {
                    if (x in l - 1..r + 1 && y in t - 1..b + 1) continue
                    if ((colors[y * w + x].toInt() and 3) != 3 - ink) {
                        isolated = false
                        break@outer
                    }
                }
                if (!isolated) continue
                val shape = Shape.entries.singleOrNull { s ->
                    matches(s, box, n, w, queue, colors, visited, iconsOnly)
                } ?: continue
                if (result.size >= MAX_MARKS) return emptyList()
                if (unexplained != null) {
                    // Mark only this connected stroke plus a single anti-alias
                    // pixel, never its bounding rectangle (which can hide text).
                    for (k in 0 until n) {
                        val p = queue[k]
                        unexplained.clear(p - w - 1, p - w + 2)
                        unexplained.clear(p - 1, p + 2)
                        unexplained.clear(p + w - 1, p + w + 2)
                    }
                }
                result += Mark(shape, box, seal)
            }
            if (unexplained != null && !unexplained.isEmpty) return emptyList()
            return result
        } finally {
            unexplained?.clear()
            raw.array().fill(0)
            row.fill(0)
            colors.fill(0)
            queue.fill(0)
        }
    }

    private fun matches(s: Shape, box: Box, count: Int, stride: Int, queue: IntArray,
                        colors: ByteArray, visited: Byte, iconsOnly: Boolean): Boolean {
        val (left, top, w, h) = box
        if (when (s) {
                Shape.LEFT, Shape.RIGHT -> h > w * 1.1f
                Shape.UP, Shape.DOWN -> w > h * 1.1f
                Shape.PLUS -> minOf(w, h) < maxOf(w, h) * .8f
                Shape.CHECK -> w < h * .95f || w > h * 1.85f
            }) return false
        val short = minOf(w, h)
        val length = strokes(s, w, h, 0f).sumOf { it.length.toDouble() }.toFloat()
        val radius = count / (length * 2)
        if (radius !in (short * .019f)..(short * .138f)) return false
        val path = strokes(s, w, h, radius)
        // Verify the shaft is complete, even on a thin, antialiased stroke.
        for (stroke in path) {
            val samples = ceil(stroke.length / 2).toInt()
            var covered = 0
            for (i in 0..samples) {
                val t = i.toFloat() / samples
                val x = (stroke.x * (1 - t) + stroke.endX * t - .5f).roundToInt().coerceIn(0, w - 1)
                val y = (stroke.y * (1 - t) + stroke.endY * t - .5f).roundToInt().coerceIn(0, h - 1)
                if (colors[(top + y) * stride + left + x] == visited) covered++
            }
            if (covered < (samples + 1) * .87f) return false
        }
        val tolerance = radius * 1.6f + 1.25f
        var outside = 0
        for (i in 0 until count) {
            val y = queue[i] / stride
            val x = queue[i] - y * stride
            if (path.none { it.distance2(x + .5f - left, y + .5f - top) <= tolerance * tolerance } &&
                ++outside > (if (iconsOnly) 0 else count / 100)) return false
        }
        return true
    }
}
