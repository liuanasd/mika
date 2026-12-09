package com.wangzan101.mika.core.safety.gate

import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot

/** Rectangles already mapped to the exact image, in pixels, using right/bottom-exclusive coordinates. */
data class RedactionRect(val left: Int, val top: Int, val right: Int, val bottom: Int)

/** Offline policy for the future capture transport. Never yields a frame if any evidence is untrustworthy. */
object SensitiveFrameRedaction {
    fun redact(screen: ScreenSnapshot, width: Int, height: Int, argb: IntArray, sensitive: List<RedactionRect>): IntArray? {
        if (!SensitiveActionRules.cloudCaptureAllowed(screen) || width <= 0 || height <= 0 ||
            width.toLong() * height != argb.size.toLong() || sensitive.any {
                it.left < 0 || it.top < 0 || it.right > width || it.bottom > height ||
                    it.left >= it.right || it.top >= it.bottom
            }) return null
        return argb.copyOf().also { image ->
            for (rect in sensitive) for (y in rect.top until rect.bottom) {
                image.fill(0xff000000.toInt(), y * width + rect.left, y * width + rect.right)
            }
        }
    }
}
