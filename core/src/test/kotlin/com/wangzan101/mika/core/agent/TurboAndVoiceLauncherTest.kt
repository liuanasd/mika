package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.cap.phone.HotIntentCatalog
import com.wangzan101.mika.core.cap.phone.VoiceAppLauncher
import com.wangzan101.mika.core.model.ToolSpec
import org.junit.Assert.*
import org.junit.Test

class TurboAndVoiceLauncherTest {

    @Test
    fun turboPromptOptimizerShrinksToolSpecsAndAppendsConciseActionDirective() {
        val longDesc = "这是一段非常冗长的工具说明文档，包含大量背景介绍和注意事项，用于测试确定性压缩器能否将其精简至极短核心语义。".repeat(3)
        val schema = """{"type":"object","properties":{"ref":{"type":"string","description":"目标控件在当前屏幕快照中的唯一标识符，必须从最新读屏结果中获取"}},"required":["ref"]}"""
        val compactedSpecs = PromptTokenOptimizer.compactToolSpecs(listOf(ToolSpec("phone_tap", longDesc, schema)))
        assertTrue("Tool desc should be compacted <= 75 chars", compactedSpecs.single().description.length <= 75)
        assertTrue("Required schema field preserved", compactedSpecs.single().parametersJsonSchema.contains("\"required\""))

        val prompt = PromptTokenOptimizer.compactSystemPrompt("You are Aura.\n\n\n<!-- comment -->\nRules.")
        assertTrue("Turbo directive appended", prompt.contains(PromptTokenOptimizer.TURBO_DIRECTIVE))
        assertFalse("HTML comment removed", prompt.contains("<!--"))
    }

    @Test
    fun voiceAppLauncherMatchesCustomRulesInstalledAppsShortcutsAndPassesComplexTasksToLlm() {
        val customRules = listOf(
            VoiceAppLauncher.VoiceCommandRule(
                id = "my_boss",
                triggers = listOf("启动老板", "去找工作"),
                targetPackage = "com.hpbr.bosszhipin",
                appLabel = "BOSS直聘",
            ),
        )
        val installed = listOf(
            "com.tencent.mm" to "微信",
            "com.netease.cloudmusic" to "网易云音乐",
            "com.sankuai.meituan" to "美团",
        )
        val shortcuts = listOf(
            HotIntentCatalog.IntentShortcut(
                id = "alipay_scan",
                keywords = listOf("支付宝扫码"),
                action = "android.intent.action.VIEW",
                uri = "alipays://platformapi/startapp?saId=10000007",
                packageName = "com.eg.android.AlipayGphone",
            ),
        )

        // 1. Custom trigger word with wake prefix
        val m1 = VoiceAppLauncher.match("小极光，启动老板！", customRules, installed, shortcuts, requireWakePrefix = true)
        assertTrue(m1 is VoiceAppLauncher.MatchResult.LaunchApp)
        assertEquals("com.hpbr.bosszhipin", (m1 as VoiceAppLauncher.MatchResult.LaunchApp).packageName)

        // 2. Wake prefix required rejects utterance without wake word
        assertNull(VoiceAppLauncher.match("启动老板", customRules, installed, shortcuts, requireWakePrefix = true))

        // 3. Dynamic installed app launch without needing a manual rule
        val m2 = VoiceAppLauncher.match("打开网易云音乐", customRules, installed, shortcuts)
        assertTrue(m2 is VoiceAppLauncher.MatchResult.LaunchApp)
        assertEquals("com.netease.cloudmusic", (m2 as VoiceAppLauncher.MatchResult.LaunchApp).packageName)

        // 4. HotIntent shortcut match
        val m3 = VoiceAppLauncher.match("帮我支付宝扫码", customRules, installed, shortcuts)
        assertTrue(m3 is VoiceAppLauncher.MatchResult.LaunchShortcut)
        assertEquals("alipay_scan", (m3 as VoiceAppLauncher.MatchResult.LaunchShortcut).shortcut.id)

        // 5. Complex multi-step instruction MUST NOT be intercepted locally -> returns null for LLM
        assertNull(VoiceAppLauncher.match("打开美团帮我搜索附近的瑞幸咖啡下单拿铁", customRules, installed, shortcuts))
    }
}
