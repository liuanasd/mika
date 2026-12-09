package com.wangzan101.mika.core.learn.skills

import com.wangzan101.mika.core.agent.GuideRecommender
import com.wangzan101.mika.core.assembly.knownToolNames
import com.wangzan101.mika.core.assembly.knownTools
import com.wangzan101.mika.core.learn.knowledge.GuideCatalog
import com.wangzan101.mika.core.run.record.RunEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillAutoAndDiscoveryTest {
    private fun sampleMd(name: String = "export-report", bodyExtra: String = "用 `csv` 和 `wechat` 汇总结果") = """
        ---
        name: $name
        description: 汇总表格数据并发送给我
        apps:
          - 微信
        ---

        ## 入口
        从文件列表开始
        ## 步骤
        1. $bodyExtra
        2. 用 `phone_tap` 点击保存
        ## 容易出错的地方
        注意核对名称
        ## 怎样算办成
        页面提示已保存
        ## 什么时候停下交给用户
        需要确认时停下
    """.trimIndent()

    @Test
    fun toolMentionAllowsPlainInlineWordsWhileRejectingUnknownSnakeTools() {
        val tools = knownToolNames()
        assertNull(SkillDrafter.validate(sampleMd(), tools, null))
        assertEquals(
            "unknown_tool",
            SkillDrafter.validate(sampleMd(bodyExtra = "调用 `open_chat` 打开窗口"), tools, null),
        )
    }

    @Test
    fun eligibilitySupportsProdMinActions3AndRiskClassifierWorks() {
        val tools = knownTools()
        val threeActionEvents = listOf(
            RunEvent.ToolResult(1, 1, "phone_launch_app", """{"ok":true}""", true, null),
            RunEvent.ToolResult(2, 2, "phone_tap", """{"ok":true}""", true, null),
            RunEvent.ToolResult(3, 3, "phone_tap", """{"ok":true}""", true, null),
            RunEvent.TaskEnded(4, "succeeded", "done", null),
        )
        assertEquals("too_few_actions", Eligibility.check(threeActionEvents, null, tools, done = true))
        assertNull(Eligibility.check(threeActionEvents, null, tools, done = true, minActions = 3))

        val normal = PersonalSkill("export-report", sampleMd(), SkillStatus.pending, "r1", null, 1L, emptyList())
        val risky = PersonalSkill("pay-order", sampleMd(name = "pay-order", bodyExtra = "点击确认支付并完成付款下单"), SkillStatus.pending, "r2", null, 1L, emptyList())
        assertFalse(SkillDrafter.isHighRisk(normal))
        assertTrue(SkillDrafter.isHighRisk(risky))
    }

    @Test
    fun matchedPersonalSkillIsIndexedButNotPreloaded() {
        val personal = InMemoryPersonalSkills()
        personal.put(
            PersonalSkill(
                name = "export-report",
                markdown = sampleMd(),
                status = SkillStatus.trial,
                learnedFrom = "r1",
                replacesDraftOf = null,
                createdAt = 1_000L,
                outcomes = emptyList(),
            ),
        )
        val catalog = GuideCatalog.withPersonal(GuideCatalog.loadBundled(), personal)
        val preloaded = GuideRecommender.matchedSkillBodies(catalog, "帮我用微信汇总表格数据")
        val info = catalog.items.single { it.name == "export-report" }
        assertFalse(preloaded.orEmpty().contains(GuideRecommender.id(info)))
        assertTrue(GuideRecommender.index(catalog, "帮我用微信汇总表格数据").orEmpty().contains(GuideRecommender.id(info)))
        assertTrue(catalog.fullText(info).orEmpty().contains("## 步骤"))
    }
}
