package com.wangzan101.mika.cap.phone.display

import kotlin.math.abs

/**
 * 画面粗判,只用像素读取函数,不依赖安卓类(可在 JVM 上测)。
 * [pixel] 返回 (x, y) 处的 ARGB 颜色值。
 */
object FrameMath {
    const val GRID_W = 12
    const val GRID_H = 24
    private const val CELL_SAMPLES = 4
    private const val CELL_DELTA = 16
    private const val MIN_CELLS = 3
    private const val PAGE_SHARE = 0.25
    private const val BLACK_SAMPLES = 24
    private const val BLACK_LEVEL = 8
    private const val WHITE_LEVEL = 247
    private const val MONOCHROME_RANGE_MAX = 4

    /** 把画面切成 [GRID_W]×[GRID_H] 格,每格取 4×4 个点的平均亮度。 */
    fun lumaGrid(width: Int, height: Int, pixel: (Int, Int) -> Int): IntArray {
        val out = IntArray(GRID_W * GRID_H)
        val cw = width / GRID_W
        val ch = height / GRID_H
        if (cw == 0 || ch == 0) return out
        for (gy in 0 until GRID_H) for (gx in 0 until GRID_W) {
            var sum = 0L
            for (sy in 0 until CELL_SAMPLES) for (sx in 0 until CELL_SAMPLES) {
                sum += luma(pixel(gx * cw + sx * cw / CELL_SAMPLES, gy * ch + sy * ch / CELL_SAMPLES))
            }
            out[gy * GRID_W + gx] = (sum / (CELL_SAMPLES * CELL_SAMPLES)).toInt()
        }
        return out
    }

    /** 有足够多的格子明显变亮或变暗才算画面变了,光标闪烁这类小变化不算。 */
    fun differs(a: IntArray?, b: IntArray?): Boolean {
        if (a == null || b == null || a.size != b.size) return false
        return a.indices.count { abs(a[it] - b[it]) > CELL_DELTA } >= MIN_CELLS
    }

    /** 至少 [PAGE_SHARE] 的格子变了:换了一整页(或整屏在动),不是头像动图、光标、进度圈这类局部变化。 */
    fun pageChanged(a: IntArray?, b: IntArray?): Boolean {
        if (a == null || b == null || a.size != b.size) return false
        return a.indices.count { abs(a[it] - b[it]) > CELL_DELTA } >= a.size * PAGE_SHARE
    }

    /** 均匀取样的点里至少 99.5% 每个通道都 ≤ [BLACK_LEVEL] 才算全黑。 */
    fun isBlack(width: Int, height: Int, pixel: (Int, Int) -> Int): Boolean {
        if (width <= 1 || height <= 1) return false
        var dark = 0
        val total = BLACK_SAMPLES * BLACK_SAMPLES
        for (gy in 0 until BLACK_SAMPLES) for (gx in 0 until BLACK_SAMPLES) {
            val p = pixel(gx * (width - 1) / (BLACK_SAMPLES - 1), gy * (height - 1) / (BLACK_SAMPLES - 1))
            if ((p shr 16 and 0xff) <= BLACK_LEVEL && (p shr 8 and 0xff) <= BLACK_LEVEL && (p and 0xff) <= BLACK_LEVEL) dark++
        }
        return dark * 1000 >= total * 995
    }

    /** 均匀取样的点里至少 99.5% 每个通道都 ≥ [WHITE_LEVEL] 才算纯白屏。 */
    fun isWhite(width: Int, height: Int, pixel: (Int, Int) -> Int): Boolean {
        if (width <= 1 || height <= 1) return false
        var bright = 0
        val total = BLACK_SAMPLES * BLACK_SAMPLES
        for (gy in 0 until BLACK_SAMPLES) for (gx in 0 until BLACK_SAMPLES) {
            val p = pixel(gx * (width - 1) / (BLACK_SAMPLES - 1), gy * (height - 1) / (BLACK_SAMPLES - 1))
            if ((p shr 16 and 0xff) >= WHITE_LEVEL && (p shr 8 and 0xff) >= WHITE_LEVEL && (p and 0xff) >= WHITE_LEVEL) bright++
        }
        return bright * 1000 >= total * 995
    }

    /**
     * 虚拟副屏无效白屏/黑屏检测：全黑、全白或整帧亮度极差 ≤ [MONOCHROME_RANGE_MAX] 且落在极暗/极亮单色区间。
     * 注意避免把真实浅灰/深灰带字页面误判为白屏：只要存在任何文字/控件反差，亮度极差都会远大于 4。
     */
    fun isBlankFrame(width: Int, height: Int, pixel: (Int, Int) -> Int): Boolean {
        if (width <= 1 || height <= 1) return false
        var minY = 255
        var maxY = 0
        var dark = 0
        var bright = 0
        val total = BLACK_SAMPLES * BLACK_SAMPLES
        for (gy in 0 until BLACK_SAMPLES) for (gx in 0 until BLACK_SAMPLES) {
            val p = pixel(gx * (width - 1) / (BLACK_SAMPLES - 1), gy * (height - 1) / (BLACK_SAMPLES - 1))
            val r = p shr 16 and 0xff
            val g = p shr 8 and 0xff
            val b = p and 0xff
            val y = (r * 3 + g * 6 + b) / 10
            if (y < minY) minY = y
            if (y > maxY) maxY = y
            if (r <= BLACK_LEVEL && g <= BLACK_LEVEL && b <= BLACK_LEVEL) dark++
            if (r >= WHITE_LEVEL && g >= WHITE_LEVEL && b >= WHITE_LEVEL) bright++
        }
        if (dark * 1000 >= total * 995 || bright * 1000 >= total * 995) return true
        return (maxY - minY <= MONOCHROME_RANGE_MAX) && (minY >= 244 || maxY <= 12)
    }

    /**
     * 端侧视觉输入等比缩放计算：保证短边 ≤ [maxShortEdge] 且长边 ≤ [maxLongEdge]，
     * 避免高分屏（如 1440×3200）整帧编码造成高延迟与 Token 膨胀。
     */
    fun computeScaledSize(
        width: Int,
        height: Int,
        maxShortEdge: Int = 720,
        maxLongEdge: Int = 1280,
    ): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return width to height
        val shortEdge = minOf(width, height)
        val longEdge = maxOf(width, height)
        if (shortEdge <= maxShortEdge && longEdge <= maxLongEdge) return width to height
        val scale = minOf(maxShortEdge.toDouble() / shortEdge, maxLongEdge.toDouble() / longEdge)
        val w = (width * scale).toInt().coerceAtLeast(1)
        val h = (height * scale).toInt().coerceAtLeast(1)
        return w to h
    }

    private fun luma(p: Int) = ((p shr 16 and 0xff) * 3 + (p shr 8 and 0xff) * 6 + (p and 0xff)) / 10
}
