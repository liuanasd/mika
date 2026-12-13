package com.wangzan101.mika.cloud

import java.text.Normalizer
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Content- and Android-independent limits; an oversized result is omitted, never truncated into invalid JPEG. */
internal object V33VisualPolicy {
    const val MAX_BYTES = 120 * 1024
    const val MAX_SHORT = 720
    const val MAX_LONG = 2048
    const val INTERVAL_MS = 550L
    const val MAX_LINES = 80
    const val PREVIEW_LIFETIME_MS = 90_000L

    fun size(w: Int, h: Int): Pair<Int, Int>? {
        if (min(w,h) < 2 || max(w,h) > 16_384 || w.toLong()*h > 16_777_216L) return null
        val f = min(1.0, min(MAX_SHORT.toDouble()/min(w,h), MAX_LONG.toDouble()/max(w,h)))
        val x = floor(w*f).toInt()
        val y = floor(h*f).toInt()
        return if (min(x,y) >= 2) x to y else null
    }

    /** Device independent, not an app/task allow-list. These are OS/UI chrome and measurements;
     * arbitrary uncorroborated prose on a custom-drawn surface does not leave the device. */
    private val common = Regex(
        """(?i)^(?:back|next|previous|home|settings|menu|help|search|cancel|ok|done|more|close|details|storage|available|total|used|free|返回|上一步|下一步|首页|主页|设置|菜单|帮助|搜索|取消|确定|完成|更多|关闭|详情|存储|可用|总计|已用|剩余|总容量)$"""
    )
    private val measure = Regex(
        """(?i)^(?:(?:available|remaining|used|total|free|storage|剩余空间|可用空间|已用空间|剩余|可用|已用|总容量|存储空间)[\s:：]*)?\d{1,4}(?:[.,]\d{1,3})?\s?(?:[kmgt]i?b|%|hz|khz|mhz|ghz|°[cf])$"""
    )
    fun folded(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFKC).trim()
        .lowercase(java.util.Locale.ROOT).replace(Regex("""\s+"""), "")
    fun publicToken(text: String): Boolean {
        val s = Normalizer.normalize(text, Normalizer.Form.NFKC).trim()
        val pair=s.split(Regex("""\s*/\s*"""),limit=3)
        return common.matches(s) || measure.matches(s) || pair.size==2 && pair.all(common::matches)
    }
    fun eligibleLabel(s: String): Boolean = s.isNotBlank() && s.length <= 160 &&
        PlanPrivacy.safeLabel(s,160) && !PlanPrivacy.protected(s)
    fun privateText(s: String): Boolean = s.isNotBlank() && (s.length > 2_048 ||
        !PlanPrivacy.safeLabel(s,2_048) || PlanPrivacy.protected(s))
}
