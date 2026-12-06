package com.wangzan101.mika.core.screen.uistate

import kotlin.math.hypot

/**
 * UI 树动态噪声过滤与 Soft Ref 软性重匹配工具：
 * 1. 过滤进度条（ProgressBar/SeekBar）、计时器（mm:ss / hh:mm:ss）、倒计时（3s / 3秒）与纯计数刷新噪声；
 * 2. 在动态页面导致 snapshot 版本递增、精确 ref 失效时，基于控件特征（resourceId / 去噪文本 / 类名 / 邻近位置）重新定位，
 *    或在同一页面稳态条件下允许安全坐标降级，避免动辄 1ms 拒绝并报 `ref_expired`。
 */
object UiTreeNoiseFilter {
    private val PROGRESS_ROLES = setOf("ProgressBar", "SeekBar", "Chronometer", "NumberProgressBar")
    private val TIME_RE = Regex("""\b\d{1,2}:\d{2}(?::\d{2})?\b""")
    private val PERCENT_RE = Regex("""\b\d+(?:\.\d+)?%""")
    private val COUNTDOWN_RE = Regex("""\b\d+\s*(?:s|sec|secs|秒)\b""", RegexOption.IGNORE_CASE)
    private val COIN_RE = Regex("""[+\-]?\d[\d,.]*""")

    fun isProgressClass(classNameOrRole: String?): Boolean {
        val simple = classNameOrRole?.substringAfterLast('.')?.trim().orEmpty()
        if (simple.isEmpty()) return false
        return simple in PROGRESS_ROLES || simple.endsWith("ProgressBar") || simple.endsWith("SeekBar")
    }

    /** 是否属于纯进度/播放时间/倒计时等高频局部噪声文本。 */
    fun isHighFrequencyNoiseText(text: String?): Boolean {
        val t = text?.trim().orEmpty()
        if (t.isEmpty()) return false
        if (TIME_RE.matches(t) || PERCENT_RE.matches(t) || COUNTDOWN_RE.matches(t)) return true
        return false
    }

    /** 为界面指纹哈希剥离高频噪声：进度条控件文本忽略，动态数字与时间戳归一化为占位符。 */
    fun normalizeForTreeHash(classNameOrRole: String?, text: CharSequence?): String? {
        if (text == null) return null
        if (isProgressClass(classNameOrRole)) return "#progress"
        val raw = text.toString()
        if (isHighFrequencyNoiseText(raw)) return "#noise"
        return stripDynamicNoise(raw)
    }

    /** 剥离动态数字、倒计时与时间戳（如 `跳过 3s` → `跳过 #`、`00:12` → `#`），保留稳定语义骨架。 */
    fun stripDynamicNoise(text: String): String {
        val noTime = TIME_RE.replace(text, "#")
        val noPct = PERCENT_RE.replace(noTime, "#")
        val noCountdown = COUNTDOWN_RE.replace(noPct, "#")
        return COIN_RE.replace(noCountdown, "#").replace(Regex("""\s+"""), " ").trim()
    }

    /** 基于去噪后的锚点控件比例，判断前后两屏是否仍处同一未整体跳转的页面。 */
    fun isPageSteady(before: ScreenSnapshot, after: ScreenSnapshot): Boolean {
        if (before.packageName != null && after.packageName != null && before.packageName != after.packageName) {
            return false
        }
        val shortSide = minOf(before.width, before.height).coerceAtLeast(1)
        val spot = shortSide * 0.04
        val beforeAnchors = before.elements.filter { it.name.isNotBlank() || !it.resourceId.isNullOrBlank() }
        val afterAnchors = after.elements.filter { it.name.isNotBlank() || !it.resourceId.isNullOrBlank() }
        if (beforeAnchors.isEmpty() || afterAnchors.isEmpty()) {
            return false
        }
        fun anchorKey(e: UiElement): String {
            val clean = stripDynamicNoise(e.name)
            return "${e.role}\u0000$clean\u0000${e.resourceId.orEmpty()}"
        }
        val afterMap = afterAnchors.groupBy(::anchorKey)
        var shared = 0
        var inPlace = 0
        for ((key, list) in beforeAnchors.groupBy(::anchorKey)) {
            val cand = afterMap[key]?.firstOrNull() ?: continue
            shared++
            val orig = list.first()
            if (hypot((orig.centerX - cand.centerX).toDouble(), (orig.centerY - cand.centerY).toDouble()) <= spot) {
                inPlace++
            }
        }
        if (shared >= 2) return inPlace >= shared * 0.6
        return shared == 1 && beforeAnchors.size <= 3 && afterAnchors.size <= 3 && inPlace == 1
    }

    /**
     * Soft Ref 多信号评分匹配：综合 resourceId、去噪名称、控件角色和归一化邻近距离，
     * 返回得分最高的匹配候选；若全无可靠候选则返回 null。
     */
    fun findSoftCandidate(
        target: UiElement,
        candidates: List<UiElement>,
        width: Int,
        height: Int,
        origWidth: Int = width,
        origHeight: Int = height,
    ): UiElement? {
        if (candidates.isEmpty()) return null
        val targetNormX = normalize(target.centerX, origWidth.coerceAtLeast(1))
        val targetNormY = normalize(target.centerY, origHeight.coerceAtLeast(1))
        val targetClean = stripDynamicNoise(target.name)

        var best: UiElement? = null
        var bestScore = 0.0
        for (cand in candidates) {
            val candNormX = normalize(cand.centerX, width.coerceAtLeast(1))
            val candNormY = normalize(cand.centerY, height.coerceAtLeast(1))
            val distNorm = hypot((targetNormX - candNormX).toDouble(), (targetNormY - candNormY).toDouble())
            if (distNorm > 220.0) continue

            var score = 0.0
            var identitySignal = false
            if (!target.resourceId.isNullOrBlank() && target.resourceId == cand.resourceId) {
                score += 50.0
                identitySignal = true
            }
            if (target.role == cand.role) {
                score += 15.0
            }
            if (target.name.isNotBlank() && cand.name.isNotBlank()) {
                val candClean = stripDynamicNoise(cand.name)
                when {
                    target.name == cand.name -> {
                        score += 45.0
                        identitySignal = true
                    }
                    targetClean.isNotEmpty() && targetClean == candClean -> {
                        score += 35.0
                        identitySignal = true
                    }
                    targetClean.length >= 2 && candClean.length >= 2 &&
                        (candClean.contains(targetClean) || targetClean.contains(candClean)) -> {
                        score += 22.0
                        identitySignal = true
                    }
                }
            }
            if (!identitySignal) continue
            score += (30.0 * (1.0 - distNorm / 220.0)).coerceAtLeast(0.0)
            if (cand.clickable || cand.editable) score += 5.0
            if (score >= 45.0 && score > bestScore) {
                bestScore = score
                best = cand
            }
        }
        return best
    }
}
