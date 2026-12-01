package com.wangzan101.mika.cap.phone.display

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Downscaled virtual display geometry for agent automation.
 *
 * High-DPI physical screens (e.g. iQOO 11S 1440x3200 @ ~560dpi) waste massive GPU/RAM/encode
 * latency and vision tokens when mirrored 1:1. Scaling the virtual display to <= 720x1600
 * (or 540x1200 in ultra-lean mode) at 240-320 DPI preserves layout proportions and touch
 * normalization while cutting per-frame pixel count by 75%-86%.
 */
data class VirtualDisplayProfile(
    val width: Int,
    val height: Int,
    val dpi: Int,
) {
    companion object {
        const val DEFAULT_MAX_SHORT_SIDE = 720
        const val DEFAULT_MAX_LONG_SIDE = 1600
        const val LEAN_MAX_SHORT_SIDE = 540
        const val LEAN_MAX_LONG_SIDE = 1200
        const val MIN_DPI = 240
        const val MAX_DPI = 320

        fun forDevice(
            physicalWidth: Int,
            physicalHeight: Int,
            physicalDpi: Int,
            ultraLean: Boolean = false,
        ): VirtualDisplayProfile {
            require(physicalWidth > 0 && physicalHeight > 0 && physicalDpi > 0) {
                "invalid physical display metrics: ${physicalWidth}x${physicalHeight}@${physicalDpi}"
            }
            val maxShort = if (ultraLean) LEAN_MAX_SHORT_SIDE else DEFAULT_MAX_SHORT_SIDE
            val maxLong = if (ultraLean) LEAN_MAX_LONG_SIDE else DEFAULT_MAX_LONG_SIDE
            val shortSide = min(physicalWidth, physicalHeight)
            val longSide = max(physicalWidth, physicalHeight)
            val scale = minOf(1.0, maxShort.toDouble() / shortSide, maxLong.toDouble() / longSide)
            // Keep dimensions even for GPU/ImageReader/MediaCodec alignment.
            val w = ((physicalWidth * scale).roundToInt() and 1.inv()).coerceAtLeast(360)
            val h = ((physicalHeight * scale).roundToInt() and 1.inv()).coerceAtLeast(640)
            val scaledDpi = (physicalDpi * scale).roundToInt().coerceIn(MIN_DPI, MAX_DPI)
            return VirtualDisplayProfile(w, h, scaledDpi)
        }
    }
}
