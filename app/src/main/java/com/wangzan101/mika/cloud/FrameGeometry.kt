package com.wangzan101.mika.cloud

import android.graphics.Rect
import android.view.Display

/**
 * Unified immutable coordinate & display geometry bound to a captured [PlanFrame].
 * Shared across Main Display (`Display.DEFAULT_DISPLAY`) and VirtualDisplay (`displayId > 0`)
 * so native accessibility controls, OCR boxes, VLM `[0..1000]` coordinates, and final touch
 * injection share one single deterministic transformation without landscape height distortion
 * or full-screen vs. crop coordinate mismatch.
 */
internal data class FrameGeometry(
    val displayId: Int = Display.DEFAULT_DISPLAY,
    val taskId: Int = -1,
    val windowId: Int = -1,
    val rotation: Int = 0,
    val displayWidth: Int,
    val displayHeight: Int,
    val captureWidth: Int = displayWidth,
    val captureHeight: Int = displayHeight,
    val cropLeft: Int = 0,
    val cropTop: Int = 0,
    val cropRight: Int = displayWidth,
    val cropBottom: Int = displayHeight,
    val frameSeq: Long = 0L,
    val fresh: Boolean = true,
) {
    val cropWidth: Int get() = (cropRight - cropLeft).coerceAtLeast(1)
    val cropHeight: Int get() = (cropBottom - cropTop).coerceAtLeast(1)
    val isLandscape: Boolean get() = displayWidth > displayHeight

    fun cropRect(): Rect = Rect(cropLeft, cropTop, cropRight, cropBottom)

    /**
     * Maps normalized `[0..1000]` coordinates from the active capture crop into physical
     * screen pixel coordinates strictly inside `[cropLeft..cropRight-1] x [cropTop..cropBottom-1]`.
     */
    fun normToScreen(normX: Int, normY: Int): Pair<Int, Int> {
        val sx = V33PlanGesture.mapNormAxis(normX, cropLeft, cropWidth)
        val sy = V33PlanGesture.mapNormAxis(normY, cropTop, cropHeight)
        return sx to sy
    }

    /**
     * Projects a screen-space pixel rectangle into normalized `[0..1000]` coordinates relative
     * to this geometry's active crop rectangle. Returns null if the box lies outside the crop
     * or collapses to `< 4px`.
     */
    fun screenBoxToNorm(left: Int, top: Int, right: Int, bottom: Int): List<Int>? {
        val cl = left.coerceIn(cropLeft, cropRight)
        val ct = top.coerceIn(cropTop, cropBottom)
        val cr = right.coerceIn(cropLeft, cropRight)
        val cb = bottom.coerceIn(cropTop, cropBottom)
        if (cr - cl < 4 || cb - ct < 4) return null
        fun scale(p: Int, origin: Int, span: Int): Int =
            (((p - origin) * 1000L + span / 2) / span).toInt().coerceIn(0, 1000)
        val l = scale(cl, cropLeft, cropWidth)
        val t = scale(ct, cropTop, cropHeight)
        val r = scale(cr, cropLeft, cropWidth).coerceIn((l + 1).coerceAtMost(1000), 1000)
        val b = scale(cb, cropTop, cropHeight).coerceIn((t + 1).coerceAtMost(1000), 1000)
        return if (l < r && t < b) listOf(l, t, r, b) else null
    }

    /**
     * Re-projects a full-display `[0..1000]` box into this geometry's crop `[0..1000]` space.
     * Used when retaining native accessibility controls inside a cropped screenshot frame so
     * native controls and OCR/VLM coordinates never mix full-screen and cropped origins.
     */
    fun fullScreenNormToCropNorm(fullNorm: List<Int>): List<Int>? {
        if (fullNorm.size != 4 || displayWidth <= 0 || displayHeight <= 0) return null
        val pxL = ((fullNorm[0].coerceIn(0, 1000).toLong() * displayWidth + 500) / 1000).toInt()
        val pxT = ((fullNorm[1].coerceIn(0, 1000).toLong() * displayHeight + 500) / 1000).toInt()
        val pxR = ((fullNorm[2].coerceIn(0, 1000).toLong() * displayWidth + 500) / 1000).toInt()
        val pxB = ((fullNorm[3].coerceIn(0, 1000).toLong() * displayHeight + 500) / 1000).toInt()
        return screenBoxToNorm(pxL, pxT, pxR, pxB)
    }

    /** Returns false whenever rotation, display bounds, crop origin, or display/window identity changed. */
    fun compatibleWith(other: FrameGeometry): Boolean =
        displayId == other.displayId &&
            rotation == other.rotation &&
            displayWidth == other.displayWidth &&
            displayHeight == other.displayHeight &&
            cropLeft == other.cropLeft &&
            cropTop == other.cropTop &&
            cropRight == other.cropRight &&
            cropBottom == other.cropBottom &&
            (windowId < 0 || other.windowId < 0 || windowId == other.windowId)

    companion object {
        fun fullDisplay(
            displayId: Int,
            width: Int,
            height: Int,
            taskId: Int = -1,
            windowId: Int = -1,
            rotation: Int = 0,
            frameSeq: Long = 0L,
            fresh: Boolean = true,
        ): FrameGeometry {
            val w = width.coerceAtLeast(1)
            val h = height.coerceAtLeast(1)
            return FrameGeometry(
                displayId = displayId,
                taskId = taskId,
                windowId = windowId,
                rotation = rotation,
                displayWidth = w,
                displayHeight = h,
                captureWidth = w,
                captureHeight = h,
                cropLeft = 0,
                cropTop = 0,
                cropRight = w,
                cropBottom = h,
                frameSeq = frameSeq,
                fresh = fresh,
            )
        }
    }
}
