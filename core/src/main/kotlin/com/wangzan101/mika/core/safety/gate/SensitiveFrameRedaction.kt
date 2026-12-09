package com.wangzan101.mika.core.safety.gate

import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot

/** Rectangles already mapped to the exact image, in pixels, using right/bottom-exclusive coordinates. */
data class RedactionRect(val left: Int, val top: Int, val right: Int, val bottom: Int)

/** Never yields a frame if visibility, geometry, or protection evidence is untrustworthy. */
object SensitiveFrameRedaction {
    private val personal = Regex(
        "e-?mail|phone number|street address|account number|card number|身份证|身分證|手机号|地址|邮箱|郵箱|银行卡|銀行卡|\\b[0-9][0-9 -]{6,}[0-9]\\b|[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}",
        RegexOption.IGNORE_CASE,
    )
    /** Controls use 0..999 normalized coordinates; mask outward with padding and reject bad geometry. */
    fun controlRegions(screen: ScreenSnapshot, width: Int, height: Int): List<RedactionRect>? {
        if (!SensitiveActionRules.cloudCaptureAllowed(screen) || width <= 0 || height <= 0) return null
        val rectangles = mutableListOf<RedactionRect>()
        for (item in screen.elements) {
            val label = item.name + " " + item.placeholder.orEmpty()
            if (!item.editable && !item.secret && !personal.containsMatchIn(label)) continue
            if (item.bounds.size != 4 || item.bounds.any { it !in 0..999 }) return null
            val (left, top, right, bottom) = item.bounds
            if (left >= right || top >= bottom) return null
            fun lower(n: Int, count: Int) = ((n.toLong() * count / 999).toInt() - 4).coerceAtLeast(0)
            fun upper(n: Int, count: Int) = (((n.toLong() * count + 998) / 999).toInt() + 4).coerceAtMost(count)
            rectangles += RedactionRect(lower(left, width), lower(top, height), upper(right, width), upper(bottom, height))
        }
        return rectangles
    }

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
