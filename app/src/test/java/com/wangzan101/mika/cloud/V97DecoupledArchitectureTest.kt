package com.wangzan101.mika.cloud

import com.wangzan101.mika.settings.SafetyPolicy
import com.wangzan101.mika.settings.SafetyPreferences
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V97DecoupledArchitectureTest {

    @After
    fun restoreSafetyDefaults() {
        SafetyPreferences.overrideForTest(SafetyPolicy())
        UserDemoRecorder.stop()
        UserDemoRecorder.setEnabled(true)
    }

    @Test
    fun appAliasCacheMatchesChineseEnglishAndAbbreviations() {
        val installed = listOf(
            "com.tencent.mm" to "微信",
            "com.xingin.xhs" to "小红书",
            "tv.danmaku.bili" to "哔哩哔哩",
            "com.autonavi.minimap" to "高德地图",
            "com.hpbr.bosszhipin" to "BOSS直聘",
        )
        assertEquals("com.tencent.mm", AppAliasCache.match(null, "打开 WeChat 给朋友发消息", installed).firstOrNull()?.first)
        assertEquals("com.xingin.xhs", AppAliasCache.match(null, "用 XHS 查一下旅游攻略", installed).firstOrNull()?.first)
        assertEquals("tv.danmaku.bili", AppAliasCache.match(null, "打开B站看教程", installed).firstOrNull()?.first)
        assertEquals("com.autonavi.minimap", AppAliasCache.match(null, "open amap navigate home", installed).firstOrNull()?.first)
        assertEquals("com.hpbr.bosszhipin", AppAliasCache.match(null, "打开boss看C++实习", installed).firstOrNull()?.first)
    }

    @Test
    fun pureVisionHitControlAtEnforcesS1S2S3UnlessOverridden() {
        val payButton = PlanControl(
            ref = "e1",
            resource = "com.shop:id/pay_btn",
            text = "确认支付",
            role = "Button",
            clickable = true,
            editable = false,
            scrollable = false,
            hint = "",
            checked = null,
            search = false,
            path = "r/0",
            protectedParent = false,
            actionLabel = "",
            bounds1000 = listOf(400, 800, 900, 920),
        )
        val normalButton = PlanControl(
            ref = "e2",
            resource = "com.shop:id/detail",
            text = "查看详情",
            role = "TextView",
            clickable = true,
            editable = false,
            scrollable = false,
            hint = "",
            checked = null,
            search = false,
            path = "r/1",
            protectedParent = false,
            actionLabel = "",
            bounds1000 = listOf(50, 100, 400, 200),
        )
        val hit = PlanPrivacy.hitControlAt(listOf(payButton, normalButton), 600, 850)
        assertNotNull(hit)
        assertEquals("e1", hit!!.ref)

        // Default safety OFF: S2 payment button must throw PlanHalt
        SafetyPreferences.overrideForTest(SafetyPolicy(allowS1 = false, allowS2 = false, allowS3 = false))
        var blocked = false
        try {
            PlanPrivacy.guardVisual("买一杯咖啡", hit, "tap")
        } catch (e: PlanHalt) {
            blocked = e.reason == "FINANCIAL_ACTION" || e.reason == "PROTECTED_TARGET"
        }
        assertTrue("Expected S2 payment control hit via pure-vision (x,y) to be blocked by default", blocked)

        // With S1+S2+S3 enabled: owner explicitly granted permission -> allowed
        SafetyPreferences.overrideForTest(SafetyPolicy(allowS1 = true, allowS2 = true, allowS3 = true))
        val effect = PlanPrivacy.guardVisual("买一杯咖啡", hit, "tap")
        assertTrue("Expected payment tap to still be tracked as mutating effect", effect)
    }

    @Test
    fun planProposalAcceptsForwardCompatibleServerFields() {
        val frame = PlanFrame(
            pkg = "com.hpbr.bosszhipin",
            version = "1",
            stamp = "s1",
            window = 1,
            generation = 1L,
            items = emptyList(),
            id = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        )
        val reply = buildJsonObject {
            put("task_id", "task_11111111111111111111111111111111")
            put("step", 2)
            put("frame_id", frame.id)
            put("action_id", "act_22222222222222222222222222222222")
            put("action_type", "fail")
            put("reason", "STALL_NEED_HUMAN")
            put("ttl_ms", 60_000)
            put("explore_mode", true)
            put("human_prompt", "服务端下发的动态提示文案")
            put("stage_label", "等待你提示")
            put("future_server_field_v99", "ignored_safely")
            put("runtime_config", buildJsonObject {
                put("max_local_retries", 30)
                put("prefer_l2_vision", true)
            })
        }
        val proposal = PlanProposal(reply, "task_11111111111111111111111111111111", frame, 2)
        assertTrue(proposal.exploreMode)
        assertEquals("服务端下发的动态提示文案", proposal.humanPrompt)
        assertEquals("等待你提示", proposal.stageLabel)
        assertEquals(JsonPrimitive(30), proposal.runtimeConfig?.get("max_local_retries"))
    }

    @Test
    fun userDemoRecorderCapturesBoundedStepsAndClearsOnConsume() {
        UserDemoRecorder.start("task_demo_1")
        UserDemoRecorder.recordStep(UserDemoRecorder.DemoStep("tap", "com.demo.app", "com.demo.app:id/tab", "TextView", "职位", 200, 900))
        UserDemoRecorder.recordStep(UserDemoRecorder.DemoStep("scroll", "com.demo.app"))
        UserDemoRecorder.recordStep(UserDemoRecorder.DemoStep("scroll", "com.demo.app")) // deduped
        UserDemoRecorder.recordStep(UserDemoRecorder.DemoStep("tap", "com.demo.app", "com.demo.app:id/card", "View", "C++实习", 500, 400))

        val consumed = UserDemoRecorder.consume("task_demo_1")
        assertEquals(3, consumed.size)
        assertEquals("职位", consumed[0].label)
        assertEquals("scroll", consumed[1].actionType)
        assertEquals("C++实习", consumed[2].label)

        // Second consume is empty
        assertTrue(UserDemoRecorder.consume("task_demo_1").isEmpty())
        assertNull(PlanPrivacy.hitControlAt(emptyList(), 500, 500))
    }
}
