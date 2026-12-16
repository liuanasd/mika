package com.wangzan101.mika

import com.wangzan101.mika.cloud.AntiBanController
import com.wangzan101.mika.cloud.PlanPrivacy
import com.wangzan101.mika.settings.SafetyPolicy
import com.wangzan101.mika.settings.SafetyPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SafetyAndAntiBanTest {

    @After
    fun tearDown() {
        SafetyPreferences.overrideForTest(SafetyPolicy())
    }

    @Test
    fun defaultsKeepS1S2S3OffAndAntiBanOn() {
        val policy = SafetyPolicy()
        assertFalse(policy.allowS1)
        assertFalse(policy.allowS2)
        assertFalse(policy.allowS3)
        assertTrue(policy.antiBanEnabled)
        assertEquals("默认全部关闭（严格保护）", policy.allowedSummary())
    }

    @Test
    fun bossJobCardsAreNotBlockedByOverBroadPrivacyRules() {
        SafetyPreferences.overrideForTest(SafetyPolicy(allowS1 = false, allowS2 = false, allowS3 = false))
        assertFalse(PlanPrivacy.hiddenId("com.hpbr.bosszhipin:id/iv_boss_avatar"))
        assertFalse(PlanPrivacy.hiddenId("com.hpbr.bosszhipin:id/tv_contact_name"))
        assertFalse(PlanPrivacy.protected("C++实习生 15000-20000 立即沟通 实名认证"))
        assertTrue(PlanPrivacy.safeLabel("C++开发实习生 150-200元/天 15000-20000 2026-12-14"))
        // Real S1/S2 still strictly blocked by default:
        assertTrue(PlanPrivacy.protected("请输入密码"))
        assertTrue(PlanPrivacy.protected("确认支付 199 元"))
        assertTrue(PlanPrivacy.protected("短信验证码"))
    }

    @Test
    fun s1AndS2TogglesControlProtectionWhileCaptchaStaysHardBlocked() {
        SafetyPreferences.overrideForTest(SafetyPolicy(allowS1 = true, allowS2 = false))
        assertFalse(PlanPrivacy.protected("请输入密码"))
        assertTrue(PlanPrivacy.protected("确认支付"))
        assertFalse(DevPrivacyFence.isUnsafeInputText("123456", "请输入验证码"))

        SafetyPreferences.overrideForTest(SafetyPolicy(allowS1 = true, allowS2 = true, allowS3 = true))
        assertEquals("s1,s2,s3", SafetyPreferences.current().overrideHeaderValue())
        assertTrue(SafetyPreferences.current().allowAllSensitive)
        assertFalse(PlanPrivacy.protected("确认支付"))
        assertTrue(PlanPrivacy.safeLabel("user@example.com 13800138000"))
        // Anti-bot / CAPTCHA / unexpected logout risk control is ALWAYS detected and never bypassed:
        assertTrue(AntiBanController.isRiskControlPrompt("请拖动滑块完成拼图验证"))
        assertTrue(AntiBanController.isRiskControlPrompt("操作过于频繁，请稍后再试"))
        assertTrue(AntiBanController.isRiskControlPrompt("首次验证通过即注册BOSS直聘账号"))
    }

    @Test
    fun antiBanPacingHandlesDeliveryCooldownBatchRestAndDedupLabel() {
        var now = 1_000_000L
        val ctl = AntiBanController(rng = Random(42), clockMs = { now })

        assertTrue(AntiBanController.isDeliveryControl("立即沟通"))
        assertFalse(AntiBanController.isDeliveryControl("继续沟通"))
        assertFalse(AntiBanController.isDeliveryControl("已沟通"))

        val readDelay = ctl.preActionDelayMs(true, "tap", "立即沟通")
        assertTrue(readDelay in AntiBanController.DELIVERY_READ_MIN_MS..AntiBanController.DELIVERY_READ_MAX_MS)
        assertEquals(0L, ctl.preActionDelayMs(false, "tap", "立即沟通"))

        for (i in 1 until AntiBanController.BATCH_SIZE) {
            val (cd, msg) = ctl.onDeliveryCompleted(true)
            assertTrue(cd in AntiBanController.POST_DELIVERY_MIN_MS..AntiBanController.POST_DELIVERY_MAX_MS)
            assertTrue(msg.contains("第 $i 次"))
            now += cd
        }
        val (batchCd, batchMsg) = ctl.onDeliveryCompleted(true)
        assertTrue(batchCd in AntiBanController.BATCH_REST_MIN_MS..AntiBanController.BATCH_REST_MAX_MS)
        assertTrue(batchMsg.contains("已沟通 ${AntiBanController.BATCH_SIZE} 个岗位"))
    }

    @Test
    fun highRiskPackageDwellAndShellSensitiveGuardWork() {
        val ctl = AntiBanController(rng = Random(7))
        assertTrue(AntiBanController.isHighRiskPackage("com.hpbr.bosszhipin"))
        assertFalse(AntiBanController.isHighRiskPackage("com.android.settings"))
        val dwell = ctl.skipDetailDwellMs(true, "com.hpbr.bosszhipin")
        assertTrue(dwell in AntiBanController.SKIP_DETAIL_DWELL_MIN_MS..AntiBanController.SKIP_DETAIL_DWELL_MAX_MS)
        assertEquals(0L, ctl.skipDetailDwellMs(true, "com.android.settings"))
        assertEquals(0L, ctl.skipDetailDwellMs(false, "com.hpbr.bosszhipin"))
        assertTrue(com.wangzan101.mika.cloud.ShellPureVisionScreen.isSensitivePackage("com.eg.android.AlipayGphone"))
        assertFalse(com.wangzan101.mika.cloud.ShellPureVisionScreen.isSensitivePackage("com.android.settings"))
    }

    @Test
    fun pureVisionScrollDirectionInversionAndBottomCtaAntiBanFallbackWork() {
        assertEquals("up", com.wangzan101.mika.cloud.ShellPureVisionScreen.scrollContentToFingerDirection("down"))
        assertEquals("down", com.wangzan101.mika.cloud.ShellPureVisionScreen.scrollContentToFingerDirection("up"))
        assertEquals("left", com.wangzan101.mika.cloud.ShellPureVisionScreen.scrollContentToFingerDirection("right"))
        assertEquals("right", com.wangzan101.mika.cloud.ShellPureVisionScreen.scrollContentToFingerDirection("left"))

        // Pure-vision BOSS detail bottom CTA tap after JD scroll triggers anti-ban delivery cooldown
        val hit = AntiBanController.matchDeliveryByPointOrThought(
            items = emptyList(),
            normX = 625,
            normY = 954,
            thoughtSummary = "岗位匹配C++实习，点击底部主按钮发起沟通",
            pkg = "com.hpbr.bosszhipin",
            previousAction = "swipe",
        )
        assertTrue(hit.isDelivery)
        assertEquals("pure_vision_bottom_cta", hit.source)

        // Tapping a bottom navigation tab must NOT be misclassified as delivery
        val navTab = AntiBanController.matchDeliveryByPointOrThought(
            items = emptyList(),
            normX = 625,
            normY = 965,
            thoughtSummary = "点击底部消息标签切换到聊天列表",
            pkg = "com.hpbr.bosszhipin",
            previousAction = "swipe",
        )
        assertFalse(navTab.isDelivery)
    }

    @Test
    fun pureVisionPageContextDigestDistinguishesDifferentScreensAndPreventsSameScreenReplay() {
        val jobA1 = com.wangzan101.mika.cloud.PlanFrame(
            pkg = "com.hpbr.bosszhipin",
            version = "14.0",
            stamp = "shell:14:com.hpbr.bosszhipin:1095:10",
            window = 1095,
            generation = 10L,
            items = emptyList(),
            localTitleDigest = "sha256_job_a_pixels",
        )
        val jobA2 = com.wangzan101.mika.cloud.PlanFrame(
            pkg = "com.hpbr.bosszhipin",
            version = "14.0",
            stamp = "shell:14:com.hpbr.bosszhipin:1095:11",
            window = 1095,
            generation = 11L,
            items = emptyList(),
            localTitleDigest = "sha256_job_a_pixels",
        )
        val jobB = com.wangzan101.mika.cloud.PlanFrame(
            pkg = "com.hpbr.bosszhipin",
            version = "14.0",
            stamp = "shell:14:com.hpbr.bosszhipin:1095:12",
            window = 1095,
            generation = 12L,
            items = emptyList(),
            localTitleDigest = "sha256_job_b_pixels",
        )
        val noDigest1 = com.wangzan101.mika.cloud.PlanFrame(
            pkg = "com.hpbr.bosszhipin",
            version = "14.0",
            stamp = "shell:14:com.hpbr.bosszhipin:1095:13",
            window = 1095,
            generation = 13L,
            items = emptyList(),
        )
        val noDigest2 = com.wangzan101.mika.cloud.PlanFrame(
            pkg = "com.hpbr.bosszhipin",
            version = "14.0",
            stamp = "shell:14:com.hpbr.bosszhipin:1095:14",
            window = 1095,
            generation = 14L,
            items = emptyList(),
        )
        val dA1 = com.wangzan101.mika.cloud.V2PlanEngine.pageContextDigest(jobA1)
        val dA2 = com.wangzan101.mika.cloud.V2PlanEngine.pageContextDigest(jobA2)
        val dB = com.wangzan101.mika.cloud.V2PlanEngine.pageContextDigest(jobB)
        assertEquals(dA1, dA2) // Same screen pixels -> identical digest (strictly blocks duplicate replay)
        assertFalse(dA1 == dB) // Different screen pixels -> distinct digest (allows delivering Job B)
        assertFalse(
            com.wangzan101.mika.cloud.V2PlanEngine.pageContextDigest(noDigest1) ==
                com.wangzan101.mika.cloud.V2PlanEngine.pageContextDigest(noDigest2),
        )
    }
}
