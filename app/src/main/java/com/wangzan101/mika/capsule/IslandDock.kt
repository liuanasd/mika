package com.wangzan101.mika.capsule

import kotlin.math.abs
import kotlin.math.roundToInt

/** Physical-pixel placement is always relative to TOP | CENTER_HORIZONTAL.
 * The only dp values below are design padding and existing control sizes. */
internal object IslandDock {
    data class Camera(val left: Int, val right: Int, val bottom: Int)
    data class Placement(val x: Int, val top: Int, val widthDp: Float, val gapDp: Float,
                         val heightDp: Float, val landscape: Boolean)

    fun place(width: Int, height: Int, left: Int, top: Int, right: Int, bottom: Int,
              density: Float, camera: Camera?, offsetDp: Int, keyboardTop: Int?): Placement {
        val scale = density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val landscape = width > height
        val center = (width + left - right) / 2
        val available = ((width - left - right) / scale - 12f).coerceAtLeast(1f)
        // In portrait only, a small centered hole can sit between the header lanes.
        // Landscape side cutouts are already excluded by the horizontal insets.
        val gap = camera?.takeIf { !landscape && it.bottom <= 44 * scale }
            ?.let { 2 * maxOf(abs(center - it.left), abs(it.right - center)) / scale + 12f }
            ?.takeIf { it < 72f && available - it >= 200 }
        val offset = offsetDp.coerceIn(0, if (landscape) 8 else 32)
        val preferredTop = if (gap != null) ((2 + offset) * scale).roundToInt()
            else top + ((if (landscape) 2 else 3) + offset).times(scale).roundToInt()
        // Keep the panel scrollable above the playfield, not centered over it.
        val limit = if (landscape) height / 2 else height
        val safeTop = if (gap != null) 0 else top
        // Drop spacing before clipping content. A fullscreen IME can report top=0;
        // keep the close/stop header reachable instead of a zero-height focused window.
        val headerBottom = safeTop + (46f * scale).roundToInt()
        val end = minOf(height - bottom, limit, keyboardTop?.coerceAtLeast(headerBottom) ?: height)
        val y = minOf(preferredTop, end - (72f * scale).roundToInt()).coerceAtLeast(safeTop)
        val room = ((end - y) / scale).coerceAtLeast(0f)
        return Placement(center - width / 2, y, available,
            gap?.takeIf { (camera?.bottom ?: 0) > y } ?: 0f,
            minOf(room, (room - 8f).coerceAtLeast(72f)), landscape)
    }
}
