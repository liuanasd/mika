package com.wangzan101.mika.cloud

import android.graphics.Rect
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Timed touch sample generated for humanized Bézier ease-in-out swipes/drags.
 */
internal data class TimedTouchPoint(
    val x: Int,
    val y: Int,
    val tMs: Long,
)

/**
 * Result of matching a pure-vision coordinate tap against frame controls and model intent.
 */
internal data class VisualDeliveryMatch(
    val isDelivery: Boolean,
    val matchedLabel: String = "",
    val source: String = "none",
)

/**
 * Human-like pacing, gesture humanization, and risk-control protection for long-running sessions
 * (e.g. BOSS Zhipin C++ intern delivery).
 *
 * Rules:
 * 1. Always hard-stop on CAPTCHA / slider / anti-bot / rate-limit prompts (never bypass).
 * 2. When anti-ban is enabled:
 *    - Apply Gaussian micro-jitter & randomized press dwell (55–115ms) across ALL tap/double_tap/long_press.
 *    - Apply quadratic Bézier curved path + ease-in-out velocity profile (280–520ms) across ALL swipe/drag.
 *    - Add lightweight natural browsing rhythm (0.5–1.3s) between ordinary browsing steps.
 *    - Add natural JD reading dwell before outbound delivery/send taps (3.5s–7.5s) — including pure-vision taps
 *      detected via bounds_1000 reverse-lookup or thought_summary intent.
 *    - Add post-delivery cooldown (12s–24s) after each delivery ("立即沟通" / "投递").
 *    - Take a batch break (45s–85s) every 8 deliveries, and enforce an hourly soft cap (35/hr).
 */
internal class AntiBanController(
    private val rng: Random = Random.Default,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val deliveryTimestampsMs = ArrayDeque<Long>()
    private var totalDeliveries = 0

    @Volatile private var browsePaceMinMs = BROWSE_PACE_MIN_MS
    @Volatile private var browsePaceMaxMs = BROWSE_PACE_MAX_MS
    @Volatile private var hesitationProbPct = 15
    @Volatile private var hesitationMinMs = BROWSE_HESITATION_MIN_MS
    @Volatile private var hesitationMaxMs = BROWSE_HESITATION_MAX_MS
    @Volatile private var deliveryReadMinMs = DELIVERY_READ_MIN_MS
    @Volatile private var deliveryReadMaxMs = DELIVERY_READ_MAX_MS
    @Volatile private var postDeliveryMinMs = POST_DELIVERY_MIN_MS
    @Volatile private var postDeliveryMaxMs = POST_DELIVERY_MAX_MS
    @Volatile private var batchSize = BATCH_SIZE
    @Volatile private var batchRestMinMs = BATCH_REST_MIN_MS
    @Volatile private var batchRestMaxMs = BATCH_REST_MAX_MS
    @Volatile private var hourlySoftCap = HOURLY_SOFT_CAP
    @Volatile private var skipDetailDwellMinMs = SKIP_DETAIL_DWELL_MIN_MS
    @Volatile private var skipDetailDwellMaxMs = SKIP_DETAIL_DWELL_MAX_MS

    val deliveredCount: Int get() = totalDeliveries

    /**
     * Dynamically applies server-pushed `runtime_config.anti_ban_profile` with safe bounds,
     * enabling instant anti-ban tuning from Relay without rebuilding the Android APK.
     */
    fun applyServerProfile(profile: JsonObject) {
        fun numLong(k: String): Long? = (profile[k] as? JsonPrimitive)?.longOrNull
        fun numInt(k: String): Int? = (profile[k] as? JsonPrimitive)?.intOrNull
        numLong("browse_pace_min_ms")?.let { browsePaceMinMs = it.coerceIn(200L, 10_000L) }
        numLong("browse_pace_max_ms")?.let { browsePaceMaxMs = it.coerceIn(browsePaceMinMs, 15_000L) }
        if (browsePaceMaxMs < browsePaceMinMs) browsePaceMaxMs = browsePaceMinMs
        numInt("hesitation_prob_pct")?.let { hesitationProbPct = it.coerceIn(0, 60) }
        numLong("hesitation_min_ms")?.let { hesitationMinMs = it.coerceIn(500L, 15_000L) }
        numLong("hesitation_max_ms")?.let { hesitationMaxMs = it.coerceIn(hesitationMinMs, 20_000L) }
        if (hesitationMaxMs < hesitationMinMs) hesitationMaxMs = hesitationMinMs
        numLong("delivery_read_min_ms")?.let { deliveryReadMinMs = it.coerceIn(1_000L, 30_000L) }
        numLong("delivery_read_max_ms")?.let { deliveryReadMaxMs = it.coerceIn(deliveryReadMinMs, 45_000L) }
        if (deliveryReadMaxMs < deliveryReadMinMs) deliveryReadMaxMs = deliveryReadMinMs
        numLong("post_delivery_min_ms")?.let { postDeliveryMinMs = it.coerceIn(2_000L, 60_000L) }
        numLong("post_delivery_max_ms")?.let { postDeliveryMaxMs = it.coerceIn(postDeliveryMinMs, 120_000L) }
        if (postDeliveryMaxMs < postDeliveryMinMs) postDeliveryMaxMs = postDeliveryMinMs
        numInt("batch_size")?.let { batchSize = it.coerceIn(2, 20) }
        numLong("batch_rest_min_ms")?.let { batchRestMinMs = it.coerceIn(4_000L, 60_000L) }
        numLong("batch_rest_max_ms")?.let { batchRestMaxMs = it.coerceIn(batchRestMinMs, 120_000L) }
        if (batchRestMaxMs < batchRestMinMs) batchRestMaxMs = batchRestMinMs
        numInt("hourly_soft_cap")?.let { hourlySoftCap = it.coerceIn(5, 100) }
        numLong("skip_detail_dwell_min_ms")?.let { skipDetailDwellMinMs = it.coerceIn(1_000L, 20_000L) }
        numLong("skip_detail_dwell_max_ms")?.let { skipDetailDwellMaxMs = it.coerceIn(skipDetailDwellMinMs, 30_000L) }
        if (skipDetailDwellMaxMs < skipDetailDwellMinMs) skipDetailDwellMaxMs = skipDetailDwellMinMs
        applyGlobalServerProfile(profile)
    }

    /**
     * Natural detail-page reading pause before pressing Back on high-risk apps,
     * eliminating rapid `tap -> back -> tap -> back` bot-like browsing bursts.
     */
    fun skipDetailDwellMs(enabled: Boolean, pkg: String): Long {
        if (!enabled || !isHighRiskPackage(pkg)) return 0L
        return rng.nextLong(skipDetailDwellMinMs, skipDetailDwellMaxMs + 1)
    }

    /**
     * Pre-action dwell in ms for outbound delivery/send/sensitive actions.
     * Returns 0 when anti-ban is disabled or for non-delivery controls.
     */
    fun preActionDelayMs(enabled: Boolean, actionType: String, targetText: String): Long {
        if (!enabled) return 0L
        return when {
            actionType == "tap" && isDeliveryControl(targetText) ->
                rng.nextLong(deliveryReadMinMs, deliveryReadMaxMs + 1)
            else -> 0L
        }
    }

    /**
     * Natural human browsing rhythm (server-tunable, default 1.2–3.2s with ~15% occasional
     * 3.5–5.8s reading hesitation) between ordinary browsing steps when anti-ban is enabled.
     */
    fun browsePaceDelayMs(enabled: Boolean): Long {
        if (!enabled) return 0L
        if (hesitationProbPct > 0 && rng.nextInt(100) < hesitationProbPct) {
            return rng.nextLong(hesitationMinMs, hesitationMaxMs + 1)
        }
        return rng.nextLong(browsePaceMinMs, browsePaceMaxMs + 1)
    }

    /**
     * Records a successful outbound delivery ("立即沟通" / "投递" etc.) and returns
     * (cooldownMs, userProgressMessage) when anti-ban is enabled.
     */
    fun onDeliveryCompleted(enabled: Boolean): Pair<Long, String> {
        val now = clockMs()
        totalDeliveries++
        deliveryTimestampsMs.addLast(now)
        pruneHourWindow(now)
        if (!enabled) return 0L to ""

        if (deliveryTimestampsMs.size >= hourlySoftCap) {
            val oldest = deliveryTimestampsMs.first()
            val waitMs = max(batchRestMinMs, (oldest + HOUR_MS - now).coerceAtMost(MAX_HOURLY_WAIT_MS))
            return waitMs to "防封保护：近 1 小时已投递 ${deliveryTimestampsMs.size} 次，冷却 ${waitMs / 1000} 秒…"
        }
        if (totalDeliveries % batchSize == 0) {
            val restMs = rng.nextLong(batchRestMinMs, batchRestMaxMs + 1)
            return restMs to "防封保护：已沟通 $totalDeliveries 个岗位，模拟真人休息 ${restMs / 1000} 秒…"
        }
        val cooldownMs = rng.nextLong(postDeliveryMinMs, postDeliveryMaxMs + 1)
        return cooldownMs to "防封保护：已完成第 $totalDeliveries 次沟通，等待 ${cooldownMs / 1000} 秒后继续…"
    }

    private fun pruneHourWindow(now: Long) {
        while (deliveryTimestampsMs.isNotEmpty() && now - deliveryTimestampsMs.first() >= HOUR_MS) {
            deliveryTimestampsMs.removeFirst()
        }
    }

    companion object {
        const val BROWSE_PACE_MIN_MS = 2_000L
        const val BROWSE_PACE_MAX_MS = 6_000L
        const val BROWSE_HESITATION_MIN_MS = 4_000L
        const val BROWSE_HESITATION_MAX_MS = 10_000L
        const val TAP_DWELL_MIN_MS = 55L
        const val TAP_DWELL_MAX_MS = 115L
        const val SWIPE_DUR_MIN_MS = 320L
        const val SWIPE_DUR_MAX_MS = 660L
        const val NORMAL_STEP_MIN_MS = 2_000L
        const val NORMAL_STEP_MAX_MS = 6_000L
        const val DELIVERY_READ_MIN_MS = 4_000L
        const val DELIVERY_READ_MAX_MS = 10_000L
        const val POST_DELIVERY_MIN_MS = 4_000L
        const val POST_DELIVERY_MAX_MS = 10_000L
        const val BATCH_SIZE = 4
        const val BATCH_REST_MIN_MS = 4_000L
        const val BATCH_REST_MAX_MS = 10_000L
        const val HOURLY_SOFT_CAP = 15
        const val SKIP_DETAIL_DWELL_MIN_MS = 4_000L
        const val SKIP_DETAIL_DWELL_MAX_MS = 10_000L
        const val HOUR_MS = 3_600_000L
        const val MAX_HOURLY_WAIT_MS = 300_000L

        /**
         * Computes remaining simulated wait after subtracting already-elapsed AI inference /
         * network / post-observation time and any prior simulated wait in the same step so
         * simulated waits NEVER stack redundantly.
         */
        fun computeRemainingWaitMs(
            targetWaitMs: Long,
            elapsedSinceLastActionMs: Long,
            alreadyWaitedMs: Long = 0L,
        ): Long = (targetWaitMs - elapsedSinceLastActionMs.coerceAtLeast(0L) - alreadyWaitedMs.coerceAtLeast(0L))
            .coerceAtLeast(0L)

        @Volatile internal var dynamicSwipeDurMinMs: Long = SWIPE_DUR_MIN_MS
        @Volatile internal var dynamicSwipeDurMaxMs: Long = SWIPE_DUR_MAX_MS
        @Volatile internal var dynamicExtraRiskKeywords: List<String> = emptyList()
        @Volatile internal var dynamicExtraDeliveryLabels: List<String> = emptyList()
        @Volatile internal var highRiskPackages: Set<String> = setOf("com.hpbr.bosszhipin")
        @Volatile internal var preferShellCapture: Boolean = true

        fun setPreferShellCapture(enabled: Boolean) {
            preferShellCapture = enabled
        }

        fun isHighRiskPackage(pkg: String): Boolean {
            if (pkg.isBlank()) return false
            return highRiskPackages.any { it.equals(pkg.trim(), ignoreCase = true) }
        }

        fun applyGlobalServerProfile(profile: JsonObject) {
            (profile["swipe_dur_min_ms"] as? JsonPrimitive)?.longOrNull?.let {
                dynamicSwipeDurMinMs = it.coerceIn(160L, 1_200L)
            }
            (profile["swipe_dur_max_ms"] as? JsonPrimitive)?.longOrNull?.let {
                dynamicSwipeDurMaxMs = it.coerceIn(dynamicSwipeDurMinMs, 2_000L)
            }
            if (dynamicSwipeDurMaxMs < dynamicSwipeDurMinMs) dynamicSwipeDurMaxMs = dynamicSwipeDurMinMs
            (profile["extra_risk_keywords"] as? JsonArray)?.let { arr ->
                dynamicExtraRiskKeywords = arr.mapNotNull { (it as? JsonPrimitive)?.content?.trim() }
                    .filter { it.isNotEmpty() && it.length <= 32 }.take(24)
            }
            (profile["extra_delivery_labels"] as? JsonArray)?.let { arr ->
                dynamicExtraDeliveryLabels = arr.mapNotNull { (it as? JsonPrimitive)?.content?.trim() }
                    .filter { it.isNotEmpty() && it.length <= 24 }.take(16)
            }
            (profile["high_risk_packages"] as? JsonArray)?.let { arr ->
                val pkgs = arr.mapNotNull { (it as? JsonPrimitive)?.content?.trim() }
                    .filter { it.isNotEmpty() && it.length <= 96 }.take(32).toSet()
                if (pkgs.isNotEmpty()) highRiskPackages = pkgs
            }
        }

        internal fun resetGlobalServerProfileForTest() {
            dynamicSwipeDurMinMs = SWIPE_DUR_MIN_MS
            dynamicSwipeDurMaxMs = SWIPE_DUR_MAX_MS
            dynamicExtraRiskKeywords = emptyList()
            dynamicExtraDeliveryLabels = emptyList()
        }

        private val deliveryPattern = Regex(
            """立即沟通|马上沟通|打招呼|投递简历|立即投递|投简历|发送简历|申请职位|立即申请|立刻沟通""",
            RegexOption.IGNORE_CASE,
        )

        private val alreadyCommunicatedPattern = Regex(
            """继续沟通|已沟通|已投递|已申请""",
            RegexOption.IGNORE_CASE,
        )

        private val negativeDeliveryThoughtPattern = Regex(
            """(?:不|不要|严禁|禁止|避免|无需|跳过|暂不|不去|切勿).{0,8}(?:立即沟通|马上沟通|打招呼|投递|发送简历|申请职位|沟通)""",
            RegexOption.IGNORE_CASE,
        )

        private val positiveDeliveryThoughtPattern = Regex(
            """(?:点击|按下|触发|执行|准备|去点).{0,10}(?:立即沟通|马上沟通|打招呼|投递简历|立即投递|发送简历|申请职位|立即申请|立刻沟通)""",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Hard anti-bot / CAPTCHA / account-risk detection.
         * Never bypassed even if S1/S2/S3 toggles are enabled.
         */
        private val riskControlBanner = Regex(
            """滑动验证|拖动滑块|拼图验证|图形验证码|行为验证|点击图中|人机验证|安全验证中|操作过于频繁|操作太频繁|沟通次数已达上限|今日沟通已达上限|账号存在异常|账号异常|异常访问|请完成验证|首次验证通过即注册|账号已下线|请重新登录|登录已过期|verify you are human|complete the captcha""",
            RegexOption.IGNORE_CASE,
        )

        fun isDeliveryControl(text: String): Boolean {
            val s = text.trim()
            if (s.isEmpty() || alreadyCommunicatedPattern.containsMatchIn(s)) return false
            if (deliveryPattern.containsMatchIn(s)) return true
            return dynamicExtraDeliveryLabels.any { kw -> s.contains(kw, ignoreCase = true) }
        }

        fun isDeliveryIntent(thoughtSummary: String): Boolean {
            val s = thoughtSummary.trim()
            if (s.isEmpty() || alreadyCommunicatedPattern.containsMatchIn(s)) return false
            if (negativeDeliveryThoughtPattern.containsMatchIn(s)) return false
            return positiveDeliveryThoughtPattern.containsMatchIn(s)
        }

        /**
         * Reverse-looks up visible controls whose normalized `bounds_1000` contain `(normX, normY)`
         * (with a small 15-unit edge tolerance, smallest-area control first) AND inspects
         * `thoughtSummary` so pure-vision coordinate taps never bypass anti-ban delivery pacing.
         */
        private val nonDeliveryBottomTab = Regex(
            "(返回|切换|标签|首页|消息|我的|取消|关闭|tab)",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Resolves whether a pure-vision coordinate tap `(normX, normY)` in `[0..1000]`
         * targets an outbound delivery/apply control by:
         *  1) Reverse-looking up any visible control whose `bounds_1000` contains `(normX, normY)`,
         *  2) Checking model `thought_summary` intent in the bottom CTA zone,
         *  3) Pure-vision bottom CTA bar fallback on high-risk apps (e.g. BOSS Zhipin) when
         *     tapping `y >= 880, x in 250..900` right after a `swipe`/`scroll` JD read.
         */
        fun matchDeliveryByPointOrThought(
            items: List<PlanControl>,
            normX: Int?,
            normY: Int?,
            thoughtSummary: String,
            pkg: String = "",
            previousAction: String = "",
        ): VisualDeliveryMatch {
            if (normX != null && normY != null && items.isNotEmpty()) {
                val tolerance = 15
                val hits = items.asSequence()
                    .filter { it.bounds1000.size == 4 }
                    .filter { item ->
                        val b = item.bounds1000
                        normX in (b[0] - tolerance)..(b[2] + tolerance) &&
                            normY in (b[1] - tolerance)..(b[3] + tolerance)
                    }
                    .sortedBy { item ->
                        val b = item.bounds1000
                        (b[2] - b[0]).coerceAtLeast(1) * (b[3] - b[1]).coerceAtLeast(1)
                    }
                    .toList()
                for (hit in hits) {
                    val label = hit.text.ifBlank { hit.hint }.trim()
                    if (isDeliveryControl(label)) {
                        return VisualDeliveryMatch(
                            isDelivery = true,
                            matchedLabel = label,
                            source = "bounds_hit",
                        )
                    }
                }
            }
            // Only fall back to thought_intent when tapping in the bottom CTA zone (normY >= 750)
            // or when coordinates are absent, preventing false-positive counts when opening a job card
            // in the upper/middle list whose thought mentions "后续立即沟通".
            val inActionBarZone = normY == null || normY >= 750
            if (inActionBarZone && isDeliveryIntent(thoughtSummary)) {
                return VisualDeliveryMatch(
                    isDelivery = true,
                    matchedLabel = "立即沟通",
                    source = "thought_intent",
                )
            }
            if (items.isEmpty() && isHighRiskPackage(pkg) &&
                normY != null && normY >= 880 && (normX ?: 500) in 250..900 &&
                previousAction in setOf("swipe", "scroll") &&
                !nonDeliveryBottomTab.containsMatchIn(thoughtSummary)
            ) {
                return VisualDeliveryMatch(
                    isDelivery = true,
                    matchedLabel = "立即沟通",
                    source = "pure_vision_bottom_cta",
                )
            }
            return VisualDeliveryMatch(isDelivery = false)
        }

        private val benignRiskContext = Regex(
            """没有发现账号异常|未发现账号异常|无账号异常|非账号异常|没有账号异常|岗位职责|职位描述|任职要求|工作内容|申诉工单|工单|负责账号异常|处理账号异常|排查账号异常""",
            RegexOption.IGNORE_CASE,
        )

        fun isRiskControlPrompt(text: String): Boolean {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return false
            // Long JD/article paragraphs (> 60 chars) or explicit negations/job duties
            // must NOT false-positive as a live platform risk-control modal.
            if (trimmed.length > 60 || benignRiskContext.containsMatchIn(trimmed)) return false
            if (riskControlBanner.containsMatchIn(trimmed)) return true
            return dynamicExtraRiskKeywords.any { kw -> trimmed.contains(kw, ignoreCase = true) }
        }

        fun detectRiskControl(items: List<PlanControl>): String? =
            items.firstOrNull { isRiskControlPrompt(it.text) || isRiskControlPrompt(it.hint) }
                ?.let { it.text.ifBlank { it.hint }.take(40) }

        /** Box-Muller standard Gaussian sample N(0, 1). */
        internal fun nextGaussian(rng: Random = Random.Default): Double {
            val u1 = rng.nextDouble().coerceIn(1e-9, 1.0 - 1e-9)
            val u2 = rng.nextDouble()
            return sqrt(-2.0 * ln(u1)) * cos(2.0 * PI * u2)
        }

        internal fun gaussianDelta(sigma: Double, maxAbs: Int, rng: Random = Random.Default): Int {
            if (maxAbs <= 0 || sigma <= 0.0) return 0
            return (nextGaussian(rng) * sigma).roundToInt().coerceIn(-maxAbs, maxAbs)
        }

        /**
         * Returns a Gaussian-distributed jittered (x, y) strictly inside the safe inner region
         * of [bounds] (dense near center, sparse near edges) when [enabled] is true.
         */
        fun jitterPoint(bounds: Rect, enabled: Boolean, rng: Random = Random.Default): Pair<Int, Int> {
            val cx = bounds.centerX()
            val cy = bounds.centerY()
            if (!enabled || bounds.width() < 24 || bounds.height() < 24) return cx to cy
            val dxMax = min(10, max(2, bounds.width() / 6))
            val dyMax = min(10, max(2, bounds.height() / 6))
            val dx = gaussianDelta(dxMax / 2.2, dxMax, rng)
            val dy = gaussianDelta(dyMax / 2.2, dyMax, rng)
            val x = (cx + dx).coerceIn(bounds.left + 4, bounds.right - 4)
            val y = (cy + dy).coerceIn(bounds.top + 4, bounds.bottom - 4)
            return x to y
        }

        /**
         * Applies Gaussian micro-jitter around an arbitrary tap coordinate `(x, y)` (including
         * pure-vision coordinates without a target control box), strictly clamped inside
         * `targetBox` (if available) and `displayBounds`.
         */
        fun gaussianPointAround(
            x: Int,
            y: Int,
            displayBounds: Rect,
            targetBox: Rect?,
            enabled: Boolean,
            rng: Random = Random.Default,
        ): Pair<Int, Int> = gaussianPointInBounds(
            x = x,
            y = y,
            displayLeft = displayBounds.left,
            displayTop = displayBounds.top,
            displayRight = displayBounds.right,
            displayBottom = displayBounds.bottom,
            boxLeft = targetBox?.left,
            boxTop = targetBox?.top,
            boxRight = targetBox?.right,
            boxBottom = targetBox?.bottom,
            enabled = enabled,
            rng = rng,
        )

        internal fun gaussianPointInBounds(
            x: Int,
            y: Int,
            displayLeft: Int,
            displayTop: Int,
            displayRight: Int,
            displayBottom: Int,
            boxLeft: Int? = null,
            boxTop: Int? = null,
            boxRight: Int? = null,
            boxBottom: Int? = null,
            enabled: Boolean,
            rng: Random = Random.Default,
        ): Pair<Int, Int> {
            val minX = (displayLeft + 2).coerceAtMost((displayRight - 2).coerceAtLeast(displayLeft))
            val maxX = (displayRight - 2).coerceAtLeast(minX)
            val minY = (displayTop + 2).coerceAtMost((displayBottom - 2).coerceAtLeast(displayTop))
            val maxY = (displayBottom - 2).coerceAtLeast(minY)
            if (!enabled) {
                return x.coerceIn(minX, maxX) to y.coerceIn(minY, maxY)
            }
            val boxW = if (boxLeft != null && boxRight != null) boxRight - boxLeft else 0
            val boxH = if (boxTop != null && boxBottom != null) boxBottom - boxTop else 0
            // Small icons (< 24px) or pure-vision coordinates without an explicit target box
            // MUST preserve the exact AI coordinate (0px jitter) so small icons never miss!
            val hasSafeBox = boxW >= 24 && boxH >= 24
            if (!hasSafeBox || boxLeft == null || boxRight == null || boxTop == null || boxBottom == null) {
                return x.coerceIn(minX, maxX) to y.coerceIn(minY, maxY)
            }
            val dxMax = min(10, max(2, boxW / 6))
            val dyMax = min(10, max(2, boxH / 6))
            val dx = gaussianDelta(dxMax / 2.2, dxMax, rng)
            val dy = gaussianDelta(dyMax / 2.2, dyMax, rng)
            val lowX = max(minX, boxLeft + 4)
            val highX = min(maxX, boxRight - 4).coerceAtLeast(lowX)
            val lowY = max(minY, boxTop + 4)
            val highY = min(maxY, boxBottom - 4).coerceAtLeast(lowY)
            return (x + dx).coerceIn(lowX, highX) to (y + dy).coerceIn(lowY, highY)
        }

        /**
         * Randomized human finger press duration in `[55..115]ms` (respecting optional floor
         * such as `65ms` for games/landscape).
         */
        fun randomTapDwellMs(
            enabled: Boolean,
            minFloorMs: Long = TAP_DWELL_MIN_MS,
            rng: Random = Random.Default,
        ): Long {
            val lo = max(TAP_DWELL_MIN_MS, minFloorMs).coerceAtMost(TAP_DWELL_MAX_MS)
            if (!enabled) return lo
            return rng.nextLong(lo, TAP_DWELL_MAX_MS + 1)
        }

        /**
         * Generates a humanized quadratic Bézier curved swipe/drag trajectory with smooth
         * ease-in-out (`3s² - 2s³`) velocity modulation and randomized total duration (280–520ms).
         * When [enabled] is false, returns a clean linear trajectory.
         */
        fun humanizedBezierStroke(
            sx: Int,
            sy: Int,
            ex: Int,
            ey: Int,
            displayBounds: Rect,
            enabled: Boolean,
            requestedDurationMs: Long? = null,
            steps: Int = 12,
            rng: Random = Random.Default,
        ): List<TimedTouchPoint> = humanizedBezierStrokeInBounds(
            sx = sx,
            sy = sy,
            ex = ex,
            ey = ey,
            displayLeft = displayBounds.left,
            displayTop = displayBounds.top,
            displayRight = displayBounds.right,
            displayBottom = displayBounds.bottom,
            enabled = enabled,
            requestedDurationMs = requestedDurationMs,
            steps = steps,
            rng = rng,
        )

        internal fun humanizedBezierStrokeInBounds(
            sx: Int,
            sy: Int,
            ex: Int,
            ey: Int,
            displayLeft: Int,
            displayTop: Int,
            displayRight: Int,
            displayBottom: Int,
            enabled: Boolean,
            requestedDurationMs: Long? = null,
            steps: Int = 12,
            rng: Random = Random.Default,
        ): List<TimedTouchPoint> {
            val count = steps.coerceIn(4, 24)
            val minX = displayLeft + 2
            val maxX = (displayRight - 2).coerceAtLeast(minX)
            val minY = displayTop + 2
            val maxY = (displayBottom - 2).coerceAtLeast(minY)
            if (!enabled) {
                val dur = (requestedDurationMs ?: 360L).coerceIn(100L, 4_000L)
                return (0..count).map { i ->
                    val t = i.toDouble() / count
                    TimedTouchPoint(
                        x = (sx + (ex - sx) * t).roundToInt().coerceIn(minX, maxX),
                        y = (sy + (ey - sy) * t).roundToInt().coerceIn(minY, maxY),
                        tMs = (dur * t).roundToLong(),
                    )
                }
            }

            val swipeMin = dynamicSwipeDurMinMs
            val swipeMax = dynamicSwipeDurMaxMs.coerceAtLeast(swipeMin)
            val totalDur = when {
                requestedDurationMs != null && requestedDurationMs > swipeMax -> {
                    val jitter = (requestedDurationMs * 0.12).roundToLong().coerceAtLeast(20L)
                    rng.nextLong(
                        (requestedDurationMs - jitter).coerceAtLeast(swipeMin),
                        (requestedDurationMs + jitter).coerceAtMost(4_000L) + 1,
                    )
                }
                else -> rng.nextLong(swipeMin, swipeMax + 1)
            }

            // Slight Gaussian micro-offset on start & end points.
            val p0x = (sx + gaussianDelta(3.5, 8, rng)).coerceIn(minX, maxX).toDouble()
            val p0y = (sy + gaussianDelta(3.5, 8, rng)).coerceIn(minY, maxY).toDouble()
            val p2x = (ex + gaussianDelta(3.5, 8, rng)).coerceIn(minX, maxX).toDouble()
            val p2y = (ey + gaussianDelta(3.5, 8, rng)).coerceIn(minY, maxY).toDouble()

            val dx = p2x - p0x
            val dy = p2y - p0y
            val dist = hypot(dx, dy).coerceAtLeast(1.0)
            // Perpendicular unit vector for natural thumb/finger arc curvature (4%..11% of length).
            val perpX = -dy / dist
            val perpY = dx / dist
            val sign = if (rng.nextBoolean()) 1.0 else -1.0
            val arcMag = (dist * rng.nextDouble(0.04, 0.11)).coerceIn(12.0, 78.0) * sign
            val midBias = rng.nextDouble(0.42, 0.58)
            val p1x = (p0x + dx * midBias + perpX * arcMag).coerceIn(minX.toDouble(), maxX.toDouble())
            val p1y = (p0y + dy * midBias + perpY * arcMag).coerceIn(minY.toDouble(), maxY.toDouble())

            return (0..count).map { i ->
                val s = i.toDouble() / count
                // Smooth cubic Hermite ease-in-out: slow start, fast middle, slow finish.
                val u = s * s * (3.0 - 2.0 * s)
                val oneMinusU = 1.0 - u
                val bx = oneMinusU * oneMinusU * p0x + 2.0 * oneMinusU * u * p1x + u * u * p2x
                val by = oneMinusU * oneMinusU * p0y + 2.0 * oneMinusU * u * p1y + u * u * p2y
                TimedTouchPoint(
                    x = bx.roundToInt().coerceIn(minX, maxX),
                    y = by.roundToInt().coerceIn(minY, maxY),
                    tMs = (totalDur * s).roundToLong(),
                )
            }
        }
    }
}
