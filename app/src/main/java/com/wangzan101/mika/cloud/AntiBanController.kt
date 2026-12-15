package com.wangzan101.mika.cloud

import android.graphics.Rect
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * Human-like pacing and risk-control protection for long-running sessions
 * (e.g. BOSS Zhipin C++ intern delivery).
 *
 * Rules:
 * 1. Always hard-stop on CAPTCHA / slider / anti-bot / rate-limit prompts (never bypass).
 * 2. When anti-ban is enabled:
 *    - Zero artificial wait on ordinary browsing, dismissing popups, back navigation, or exploratory taps.
 *    - Add natural JD reading dwell before outbound delivery/send taps (3.5s–7.5s).
 *    - Add post-delivery cooldown (12s–24s) after each delivery ("立即沟通" / "投递").
 *    - Take a batch break (45s–85s) every 8 deliveries, and enforce an hourly soft cap (35/hr).
 *    - Apply safe micro-jitter inside target bounds rather than clicking pixel-identical centers.
 */
internal class AntiBanController(
    private val rng: Random = Random.Default,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val deliveryTimestampsMs = ArrayDeque<Long>()
    private var totalDeliveries = 0

    val deliveredCount: Int get() = totalDeliveries

    /**
     * Pre-action dwell in ms; 0 when anti-ban is disabled or for ordinary browsing/navigation.
     * Anti-ban pacing applies strictly to outbound delivery/send/sensitive actions.
     */
    fun preActionDelayMs(enabled: Boolean, actionType: String, targetText: String): Long {
        if (!enabled) return 0L
        return when {
            actionType == "tap" && isDeliveryControl(targetText) ->
                rng.nextLong(DELIVERY_READ_MIN_MS, DELIVERY_READ_MAX_MS + 1)
            else -> 0L
        }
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

        if (deliveryTimestampsMs.size >= HOURLY_SOFT_CAP) {
            val oldest = deliveryTimestampsMs.first()
            val waitMs = max(BATCH_REST_MIN_MS, (oldest + HOUR_MS - now).coerceAtMost(MAX_HOURLY_WAIT_MS))
            return waitMs to "防封保护：近 1 小时已投递 ${deliveryTimestampsMs.size} 次，冷却 ${waitMs / 1000} 秒…"
        }
        if (totalDeliveries % BATCH_SIZE == 0) {
            val restMs = rng.nextLong(BATCH_REST_MIN_MS, BATCH_REST_MAX_MS + 1)
            return restMs to "防封保护：已沟通 $totalDeliveries 个岗位，模拟真人休息 ${restMs / 1000} 秒…"
        }
        val cooldownMs = rng.nextLong(POST_DELIVERY_MIN_MS, POST_DELIVERY_MAX_MS + 1)
        return cooldownMs to "防封保护：已完成第 $totalDeliveries 次沟通，等待 ${cooldownMs / 1000} 秒后继续…"
    }

    private fun pruneHourWindow(now: Long) {
        while (deliveryTimestampsMs.isNotEmpty() && now - deliveryTimestampsMs.first() >= HOUR_MS) {
            deliveryTimestampsMs.removeFirst()
        }
    }

    companion object {
        const val NORMAL_STEP_MIN_MS = 1_200L
        const val NORMAL_STEP_MAX_MS = 2_800L
        const val DELIVERY_READ_MIN_MS = 3_500L
        const val DELIVERY_READ_MAX_MS = 7_500L
        const val POST_DELIVERY_MIN_MS = 12_000L
        const val POST_DELIVERY_MAX_MS = 24_000L
        const val BATCH_SIZE = 8
        const val BATCH_REST_MIN_MS = 45_000L
        const val BATCH_REST_MAX_MS = 85_000L
        const val HOURLY_SOFT_CAP = 35
        const val HOUR_MS = 3_600_000L
        const val MAX_HOURLY_WAIT_MS = 300_000L

        private val deliveryPattern = Regex(
            """立即沟通|马上沟通|打招呼|投递简历|立即投递|投简历|发送简历|申请职位|立即申请|立刻沟通""",
            RegexOption.IGNORE_CASE,
        )

        private val alreadyCommunicatedPattern = Regex(
            """继续沟通|已沟通|已投递|已申请""",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Hard anti-bot / CAPTCHA / account-risk detection.
         * Never bypassed even if S1/S2/S3 toggles are enabled.
         */
        private val riskControlBanner = Regex(
            """滑动验证|拖动滑块|拼图验证|图形验证码|行为验证|点击图中|人机验证|安全验证中|操作过于频繁|操作太频繁|沟通次数已达上限|今日沟通已达上限|账号存在异常|账号异常|异常访问|请完成验证|verify you are human|complete the captcha""",
            RegexOption.IGNORE_CASE,
        )

        fun isDeliveryControl(text: String): Boolean {
            val s = text.trim()
            if (s.isEmpty() || alreadyCommunicatedPattern.containsMatchIn(s)) return false
            return deliveryPattern.containsMatchIn(s)
        }

        fun isRiskControlPrompt(text: String): Boolean =
            text.isNotBlank() && riskControlBanner.containsMatchIn(text)

        fun detectRiskControl(items: List<PlanControl>): String? =
            items.firstOrNull { isRiskControlPrompt(it.text) || isRiskControlPrompt(it.hint) }
                ?.let { it.text.ifBlank { it.hint }.take(40) }

        /**
         * Returns a slightly jittered (x, y) strictly inside the safe inner region of [bounds]
         * when [enabled] is true, or exact center when disabled.
         */
        fun jitterPoint(bounds: Rect, enabled: Boolean, rng: Random = Random.Default): Pair<Int, Int> {
            val cx = bounds.centerX()
            val cy = bounds.centerY()
            if (!enabled || bounds.width() < 16 || bounds.height() < 16) return cx to cy
            val dxMax = min(14, max(2, bounds.width() / 5))
            val dyMax = min(14, max(2, bounds.height() / 5))
            val x = (cx + rng.nextInt(-dxMax, dxMax + 1)).coerceIn(bounds.left + 3, bounds.right - 3)
            val y = (cy + rng.nextInt(-dyMax, dyMax + 1)).coerceIn(bounds.top + 3, bounds.bottom - 3)
            return x to y
        }
    }
}
