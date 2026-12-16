package com.wangzan101.mika.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.random.Random

class Vc96HumanizedAntiBanTest {

    private fun testControl(
        ref: String,
        role: String,
        text: String,
        bounds1000: List<Int>,
    ) = PlanControl(
        ref = ref,
        resource = "",
        text = text,
        role = role,
        clickable = true,
        editable = false,
        scrollable = false,
        hint = "",
        checked = null,
        search = false,
        path = "0/$ref",
        protectedParent = false,
        actionLabel = "",
        bounds1000 = bounds1000,
    )

    @Test
    fun gaussianTapJitterStaysWithinSafeBoundsAndClustersNearCenter() {
        val rng = Random(42)
        var nearCenterCount = 0
        val total = 300
        for (i in 0 until total) {
            val (x, y) = AntiBanController.gaussianPointInBounds(
                x = 400, y = 460,
                displayLeft = 0, displayTop = 0, displayRight = 1440, displayBottom = 3200,
                boxLeft = 200, boxTop = 400, boxRight = 600, boxBottom = 520,
                enabled = true,
                rng = rng,
            )
            assertTrue("x out of safe box: $x", x in 203..597)
            assertTrue("y out of safe box: $y", y in 403..517)
            if (abs(x - 400) <= 7 && abs(y - 460) <= 7) nearCenterCount++
        }
        assertTrue("Gaussian samples should cluster near center ($nearCenterCount/$total)", nearCenterCount > total / 2)

        // Tap dwell randomized within [55..115]ms.
        val dwells = (1..100).map { AntiBanController.randomTapDwellMs(enabled = true, rng = rng) }
        assertTrue(dwells.all { it in 55L..115L })
        assertTrue("Dwell must vary naturally", dwells.toSet().size > 10)
    }

    @Test
    fun quadraticBezierEaseInOutSwipeProducesCurvedNonUniformPathIn280To520Ms() {
        val rng = Random(96)
        val pts = AntiBanController.humanizedBezierStrokeInBounds(
            sx = 720, sy = 2400,
            ex = 720, ey = 900,
            displayLeft = 0, displayTop = 0, displayRight = 1440, displayBottom = 3200,
            enabled = true,
            rng = rng,
        )
        assertEquals(13, pts.size)
        val totalDur = pts.last().tMs
        assertTrue(
            "Duration $totalDur must be in ${AntiBanController.SWIPE_DUR_MIN_MS}..${AntiBanController.SWIPE_DUR_MAX_MS}ms",
            totalDur in AntiBanController.SWIPE_DUR_MIN_MS..AntiBanController.SWIPE_DUR_MAX_MS,
        )
        // Must have genuine lateral curvature (not a robotic straight line).
        val maxLateralOffset = pts.maxOf { abs(it.x - 720) }
        assertTrue("Bézier swipe should have slight natural arc, got lateral=$maxLateralOffset", maxLateralOffset >= 5)
        // Ease-in-out velocity: middle step distance > first step distance & last step distance.
        val firstDist = hypot((pts[1].x - pts[0].x).toDouble(), (pts[1].y - pts[0].y).toDouble())
        val midIdx = pts.size / 2
        val midDist = hypot((pts[midIdx].x - pts[midIdx - 1].x).toDouble(), (pts[midIdx].y - pts[midIdx - 1].y).toDouble())
        val lastDist = hypot((pts.last().x - pts[pts.lastIndex - 1].x).toDouble(), (pts.last().y - pts[pts.lastIndex - 1].y).toDouble())
        assertTrue("Ease-in-out middle ($midDist) must be faster than start ($firstDist)", midDist > firstDist * 1.5)
        assertTrue("Ease-in-out middle ($midDist) must be faster than end ($lastDist)", midDist > lastDist * 1.5)
    }

    @Test
    fun pureVisionCoordinateReverseLookupAndThoughtIntentTriggerDeliveryAntiBan() {
        val items = listOf(
            testControl(ref = "e1", role = "Button", text = "立即沟通", bounds1000 = listOf(300, 880, 950, 960)),
            testControl(ref = "e2", role = "TextView", text = "C++开发实习生", bounds1000 = listOf(40, 180, 700, 260)),
            testControl(ref = "e3", role = "Button", text = "继续沟通", bounds1000 = listOf(300, 700, 950, 780)),
        )

        // 1. Pure-vision tap landing inside "立即沟通" bounds_1000 triggers delivery protection.
        val hitBounds = AntiBanController.matchDeliveryByPointOrThought(
            items = items, normX = 620, normY = 920, thoughtSummary = "点击底部主按钮",
        )
        assertTrue(hitBounds.isDelivery)
        assertEquals("bounds_hit", hitBounds.source)

        // 2. Pure-vision tap with no matching bounds but explicit delivery thought triggers protection.
        val hitThought = AntiBanController.matchDeliveryByPointOrThought(
            items = items, normX = 100, normY = 920, thoughtSummary = "岗位匹配，准备点击立即沟通发送招呼",
        )
        assertTrue(hitThought.isDelivery)
        assertEquals("thought_intent", hitThought.source)

        // 3. Negative browsing thought ("不要点击立即沟通") and normal job card must NOT trigger delivery.
        val browseCard = AntiBanController.matchDeliveryByPointOrThought(
            items = items, normX = 350, normY = 220, thoughtSummary = "点进C++开发实习生详情页浏览，不要点击立即沟通或投递",
        )
        assertFalse(browseCard.isDelivery)

        // 3b. Opening a mid-screen job card (normY=375) must NOT false-positive on thought_intent mentioning 立即沟通.
        val openJobCard = AntiBanController.matchDeliveryByPointOrThought(
            items = items, normX = 250, normY = 375, thoughtSummary = "点开查看详情后再准备点击立即沟通",
        )
        assertFalse("Mid-screen card tap must not count as delivery", openJobCard.isDelivery)

        // 4. Already-communicated control ("继续沟通") must NOT trigger delivery.
        val already = AntiBanController.matchDeliveryByPointOrThought(
            items = items, normX = 620, normY = 740, thoughtSummary = "查看已沟通岗位",
        )
        assertFalse(already.isDelivery)

        // 5. Verify actual AntiBanController read dwell, post-delivery cooldown, and browse pace ranges.
        val controller = AntiBanController(rng = Random(7), clockMs = { 1_000_000L })
        val readWait = controller.preActionDelayMs(true, "tap", hitBounds.matchedLabel)
        assertTrue(
            "Read dwell $readWait must be in ${AntiBanController.DELIVERY_READ_MIN_MS}..${AntiBanController.DELIVERY_READ_MAX_MS}ms",
            readWait in AntiBanController.DELIVERY_READ_MIN_MS..AntiBanController.DELIVERY_READ_MAX_MS,
        )
        val (cooldown, msg) = controller.onDeliveryCompleted(true)
        assertTrue(
            "Post-delivery cooldown $cooldown must be in ${AntiBanController.POST_DELIVERY_MIN_MS}..${AntiBanController.POST_DELIVERY_MAX_MS}ms",
            cooldown in AntiBanController.POST_DELIVERY_MIN_MS..AntiBanController.POST_DELIVERY_MAX_MS,
        )
        assertTrue(msg.contains("防封保护"))
        val pace = controller.browsePaceDelayMs(true)
        assertTrue(
            "Browse pace $pace must be in ${AntiBanController.BROWSE_PACE_MIN_MS}..${AntiBanController.BROWSE_HESITATION_MAX_MS}ms",
            pace in AntiBanController.BROWSE_PACE_MIN_MS..AntiBanController.BROWSE_HESITATION_MAX_MS,
        )
        assertEquals(0L, controller.browsePaceDelayMs(false))
    }

    @Test
    fun serverPushedAntiBanProfileDynamicallyUpdatesCooldownKeywordsAndSwipeDuration() {
        try {
            val ctl = AntiBanController(rng = Random(100), clockMs = { 5_000_000L })
            val profile = kotlinx.serialization.json.buildJsonObject {
                put("browse_pace_min_ms", kotlinx.serialization.json.JsonPrimitive(2_000))
                put("browse_pace_max_ms", kotlinx.serialization.json.JsonPrimitive(2_500))
                put("hesitation_prob_pct", kotlinx.serialization.json.JsonPrimitive(0))
                put("post_delivery_min_ms", kotlinx.serialization.json.JsonPrimitive(38_000))
                put("post_delivery_max_ms", kotlinx.serialization.json.JsonPrimitive(42_000))
                put("batch_size", kotlinx.serialization.json.JsonPrimitive(3))
                put("batch_rest_min_ms", kotlinx.serialization.json.JsonPrimitive(70_000))
                put("batch_rest_max_ms", kotlinx.serialization.json.JsonPrimitive(75_000))
                put("swipe_dur_min_ms", kotlinx.serialization.json.JsonPrimitive(450))
                put("swipe_dur_max_ms", kotlinx.serialization.json.JsonPrimitive(500))
                put("extra_risk_keywords", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("风控安全核验"))))
                put("extra_delivery_labels", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("一键打招呼"))))
            }
            ctl.applyServerProfile(profile)

            assertTrue(ctl.browsePaceDelayMs(true) in 2_000L..2_500L)
            assertTrue(AntiBanController.isRiskControlPrompt("触发风控安全核验，请完成验证"))
            assertTrue(AntiBanController.isDeliveryControl("一键打招呼"))

            val (cd1, _) = ctl.onDeliveryCompleted(true)
            assertTrue("cd1=$cd1 must follow server 38..42s", cd1 in 38_000L..42_000L)
            ctl.onDeliveryCompleted(true)
            val (batchCd, _) = ctl.onDeliveryCompleted(true)
            assertTrue("batchCd=$batchCd must trigger at server batch_size=3 in 70..75s", batchCd in 70_000L..75_000L)

            val stroke = AntiBanController.humanizedBezierStrokeInBounds(
                sx = 720, sy = 2400, ex = 720, ey = 1000,
                displayLeft = 0, displayTop = 0, displayRight = 1440, displayBottom = 3200,
                enabled = true, rng = Random(100),
            )
            assertTrue("swipe dur ${stroke.last().tMs} must follow server 450..500ms", stroke.last().tMs in 450L..500L)
        } finally {
            AntiBanController.resetGlobalServerProfileForTest()
        }
    }
}
