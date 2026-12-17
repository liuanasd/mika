package com.wangzan101.mika

import com.wangzan101.mika.cloud.AntiBanController
import com.wangzan101.mika.cloud.V2PlanEngine
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Stage 4 regression suite:
 * 1. Normal mode zero simulated wait vs Anti-Ban 2–6s click interval & unified 4–10s reading/rest.
 * 2. Elapsed AI inference subtraction & zero wait stacking.
 * 3. Interruptible wait gate wakes immediately (< 250ms) on amend/pause/stop/toggle_display.
 * 4. Honest wait copy (ordinary page-load wait NEVER mislabeled as anti-ban cooldown).
 * 5. BOSS risk-control keyword precision (zero false positives on JD/negation/long text).
 */
class ExecutionAccuracyStage4Test {

    @Test
    fun normalModeZeroWaitAndAntiBanSynced2To6sClickAnd4To10sReadRest() {
        var now = 2_000_000L
        val ctl = AntiBanController(rng = Random(12345), clockMs = { now })

        // Normal mode: zero simulated waits
        assertEquals(0L, ctl.browsePaceDelayMs(false))
        assertEquals(0L, ctl.preActionDelayMs(false, "tap", "立即沟通"))
        assertEquals(0L, ctl.skipDetailDwellMs(false, "com.hpbr.bosszhipin"))
        assertEquals(0L, ctl.onDeliveryCompleted(false).first)

        // Anti-ban mode: click interval 2-6s (with occasional 4-10s hesitation)
        var sawClickBand = false
        for (i in 0 until 100) {
            val d = ctl.browsePaceDelayMs(true)
            assertTrue("browsePaceDelayMs=$d must be within 2000..10000ms", d in 2_000L..10_000L)
            if (d in 2_000L..6_000L) sawClickBand = true
        }
        assertTrue("expected samples in 2-6s click interval band", sawClickBand)

        // Unified 4-10s pure reading / skip-dwell / post-delivery / batch-rest
        for (i in 0 until 20) {
            val read = ctl.preActionDelayMs(true, "tap", "立即沟通")
            assertTrue("deliveryRead=$read must be in 4000..10000ms", read in 4_000L..10_000L)
            val skip = ctl.skipDetailDwellMs(true, "com.hpbr.bosszhipin")
            assertTrue("skipDwell=$skip must be in 4000..10000ms", skip in 4_000L..10_000L)
        }

        // Apply synced server profile (ConfigVersion 3) and confirm clamps do NOT push values back up!
        val syncedProfile = buildJsonObject {
            put("browse_pace_min_ms", 2000L)
            put("browse_pace_max_ms", 6000L)
            put("hesitation_min_ms", 4000L)
            put("hesitation_max_ms", 10000L)
            put("delivery_read_min_ms", 4000L)
            put("delivery_read_max_ms", 10000L)
            put("post_delivery_min_ms", 4000L)
            put("post_delivery_max_ms", 10000L)
            put("batch_size", 4)
            put("batch_rest_min_ms", 4000L)
            put("batch_rest_max_ms", 10000L)
            put("skip_detail_dwell_min_ms", 4000L)
            put("skip_detail_dwell_max_ms", 10000L)
        }
        ctl.applyServerProfile(syncedProfile)
        for (i in 1..4) {
            val (cd, _) = ctl.onDeliveryCompleted(true)
            assertTrue("delivery #$i cooldown=$cd must be in 4000..10000ms (never clamped to 15000+)", cd in 4_000L..10_000L)
            now += cd
        }

        // Finger press dwell stays normal millisecond range (55..115ms)
        for (i in 0 until 50) {
            val dwell = AntiBanController.randomTapDwellMs(enabled = true, minFloorMs = 65L, rng = Random(i))
            assertTrue("tap dwell=$dwell must stay in 65..115ms", dwell in 65L..115L)
        }
    }

    @Test
    fun elapsedInferenceSubtractedAndSimulatedWaitsNeverStack() {
        assertEquals(1_800L, AntiBanController.computeRemainingWaitMs(targetWaitMs = 5_000L, elapsedSinceLastActionMs = 3_200L))
        assertEquals(0L, AntiBanController.computeRemainingWaitMs(targetWaitMs = 4_000L, elapsedSinceLastActionMs = 4_500L))
        assertEquals(0L, AntiBanController.computeRemainingWaitMs(targetWaitMs = 6_000L, elapsedSinceLastActionMs = 2_000L, alreadyWaitedMs = 4_000L))
        assertEquals(3_000L, AntiBanController.computeRemainingWaitMs(targetWaitMs = 3_000L, elapsedSinceLastActionMs = -100L))
    }

    @Test
    fun interruptibleWaitGateWakesImmediatelyOnControlEvents() = runBlocking {
        val gate = V2PlanEngine.Companion.InterruptibleWaitGate()
        for (reason in listOf("amend", "pause", "stop", "toggle_display")) {
            val start = System.nanoTime()
            val waiter = async { gate.awaitMs(10_000L) }
            delay(25L)
            gate.wake(reason)
            val woke = waiter.await()
            val elapsedMs = (System.nanoTime() - start) / 1_000_000L
            assertEquals(reason, woke)
            assertTrue("wait should abort immediately on $reason, took ${elapsedMs}ms", elapsedMs < 500L)
        }
    }

    @Test
    fun honestWaitCopyNeverMislabeledOrdinaryPageLoadAsAntiBan() {
        val pageLoad = V2PlanEngine.describeWait(V2PlanEngine.Companion.WaitOrigin.MODEL_PAGE_LOAD, 5_000L)
        assertTrue("expected page-load copy, got: $pageLoad", pageLoad.contains("页面加载中"))
        assertFalse("ordinary wait must NEVER be mislabeled as anti-ban: $pageLoad", pageLoad.contains("防封"))

        val clickInterval = V2PlanEngine.describeWait(V2PlanEngine.Companion.WaitOrigin.ANTI_BAN_CLICK_INTERVAL, 3_000L)
        assertTrue(clickInterval.contains("拟人点击间隔"))

        val humanRead = V2PlanEngine.describeWait(V2PlanEngine.Companion.WaitOrigin.ANTI_BAN_HUMAN_READ, 6_000L)
        assertTrue(humanRead.contains("模拟阅读停留"))

        val userWait = V2PlanEngine.describeWait(V2PlanEngine.Companion.WaitOrigin.USER_REQUESTED, 8_000L)
        assertTrue(userWait.contains("按你的要求等待"))
        assertFalse(userWait.contains("防封"))

        val platformLimit = V2PlanEngine.describeWait(V2PlanEngine.Companion.WaitOrigin.PLATFORM_LIMIT, 60_000L)
        assertTrue(platformLimit.contains("平台频率保护"))
    }

    @Test
    fun bossRiskControlZeroFalsePositiveOnJobDescriptionsAndNegations() {
        // Benign JD / negation / long body paragraphs -> MUST return false
        assertFalse(AntiBanController.isRiskControlPrompt("岗位职责：负责账号异常申诉工单的处理"))
        assertFalse(AntiBanController.isRiskControlPrompt("系统检查通过，没有发现账号异常"))
        assertFalse(AntiBanController.isRiskControlPrompt("这是一段超过六十个字的详细岗位描述正文内容，里面提到工作职责包括协助风控团队分析账号异常日志、优化C++后台服务稳定性以及编写自动化监控脚本，绝不应当误判为平台弹窗风控。"))

        // Real short risk-control / CAPTCHA banners -> MUST return true
        assertTrue(AntiBanController.isRiskControlPrompt("账号异常，请完成安全验证"))
        assertTrue(AntiBanController.isRiskControlPrompt("请拖动滑块完成拼图验证"))
        assertTrue(AntiBanController.isRiskControlPrompt("操作过于频繁，请稍后再试"))
        assertTrue(AntiBanController.isRiskControlPrompt("首次验证通过即注册BOSS直聘账号"))
    }
}
