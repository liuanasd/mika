package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.frontdesk.DeskBackground
import com.wangzan101.mika.core.frontdesk.deskBackground
import com.wangzan101.mika.core.general.CONVERSATION_READ
import com.wangzan101.mika.core.general.CONVERSATION_SEARCH
import com.wangzan101.mika.core.learn.knowledge.GuideCatalog
import com.wangzan101.mika.core.learn.memory.CrossSessionDigest
import com.wangzan101.mika.core.learn.memory.CrossSessionStore
import com.wangzan101.mika.core.learn.memory.SessionDigest
import com.wangzan101.mika.core.learn.memory.SessionSearchHit
import com.wangzan101.mika.core.learn.memory.SessionTurnRecord
import com.wangzan101.mika.core.learn.skills.BehaviorEpisodeStore
import com.wangzan101.mika.core.learn.skills.BehaviorSkillSynthesizer
import com.wangzan101.mika.core.learn.skills.DraftResult
import com.wangzan101.mika.core.learn.skills.InMemoryPersonalSkills
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.tool.ToolIndex
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LongContextAndSkillArchitectureTest {
    @get:Rule val tmp = TemporaryFolder()

    // ---------- Phase 1: Cross-Session Tools & DeskBackground ----------

    @Test fun crossSessionToolsSearchAndReadOtherConversation() = runTest {
        val store = object : CrossSessionStore {
            override fun recentSessions(excludeConversationId: String?, limit: Int) = listOf(
                SessionDigest("conv-boss", "Boss直聘投递", 1_700_000_000_000L, "运行中: 筛选 C++ 岗位", "继续投递", "已投递 3 个"),
            ).filter { it.conversationId != excludeConversationId }

            override fun search(query: String, excludeConversationId: String?, limit: Int) =
                if ("boss" in query.lowercase() || "投递" in query) listOf(
                    SessionSearchHit("conv-boss", "Boss直聘投递", 1_700_000_000_000L, "运行中: 筛选 C++ 岗位", "用户: 继续投递 | Mika: 已投递 3 个", 5),
                ).filter { it.conversationId != excludeConversationId }
                else emptyList()

            override fun readConversation(conversationId: String, lastN: Int) =
                if (conversationId == "conv-boss") listOf(
                    SessionTurnRecord(1, 1_700_000_000_000L, "帮我投递C++岗位", "已向 3 家公司发起沟通", "succeeded"),
                ) else emptyList()
        }

        val dispatcher = toolDispatcher(FakeScreen(), conversationId = "conv-current", crossSession = store)
        val searchRes = dispatcher.executeRead(Part.ToolCall("c1", CONVERSATION_SEARCH, """{"query":"Boss投递"}"""))
        assertEquals(JsonPrimitive(true), searchRes.content["ok"])
        assertTrue(searchRes.content.toString().contains("conv-boss"))
        assertTrue(searchRes.content.toString().contains("已投递 3 个"))

        val readRes = dispatcher.executeRead(Part.ToolCall("c2", CONVERSATION_READ, """{"conversation_id":"conv-boss","last_n":5}"""))
        assertEquals(JsonPrimitive(true), readRes.content["ok"])
        assertTrue(readRes.content.toString().contains("已向 3 家公司发起沟通"))

        val bg = deskBackground(
            tasks = { emptyList() },
            memory = { null },
            crossSession = { q -> CrossSessionDigest.render(store.recentSessions("conv-current"), store.search(q, "conv-current")) },
        )
        val rendered = bg.render("刚才Boss投递怎么样了")
        assertNotNull(rendered)
        assertTrue(rendered!!.contains(DeskBackground.CROSS_SESSION_HEADING))
        assertTrue(rendered.contains("Boss直聘投递"))
        assertTrue(rendered.contains("运行中: 筛选 C++ 岗位"))
    }

    // ---------- Phase 2: L1+L2 Anchored Iterative Context Compaction ----------

    @Test fun anchoredCompactorPreservesEarlyConstraintsAcrossLongConversation() = runTest {
        val turns = mutableListOf<Turn>()
        turns += Turn("去Boss直聘投递，优先C++，不要外包公司", "已投递瑞比浩科技", "succeeded", steers = listOf("只投上海和合肥"))
        for (i in 2..12) {
            turns += Turn("继续第 $i 轮筛选", "第 $i 轮完成：处理岗位 #$i", "succeeded")
        }

        val msg = Conversation.context(turns, maxTurns = 5, maxTokens = 2_500)
        assertNotNull(msg)
        val text = (msg!!.parts.single() as Part.Text).text
        assertTrue("Expected anchored checkpoint header in: $text", text.contains("[Anchored checkpoint of earlier turns 1..7]"))
        assertTrue("Expected early steer constraint preserved in: $text", text.contains("只投上海和合肥"))
        assertTrue("Expected early rule preserved in: $text", text.contains("优先C++，不要外包公司"))
        assertTrue("Expected recent verbatim turn preserved in: $text", text.contains("第 12 轮完成"))

        // Short conversations (<= maxTurns) must stay untouched with no checkpoint overhead
        val shortMsg = Conversation.context(turns.take(3), maxTurns = 5, maxTokens = 2_500)!!
        val shortText = (shortMsg.parts.single() as Part.Text).text
        assertFalse(shortText.contains("[Anchored checkpoint"))
    }

    @Test fun anchoredCompactorL2RefinesIncrementallyAndFallsBackOnTimeout() = runTest {
        val turns = (1..8).map { Turn("第 $it 轮目标", "已完成第 $it 项", "succeeded") }
        val fastModel = FakeModel(ModelReply(listOf(Part.Text("Goals: 投递岗位\nConstraints: 优先C++\nCompleted: 第1-4项\nOpen: 无")), StopReason.EndTurn, null))
        val refined = AnchoredCompactor.refine(turns, keepRecent = 4, model = fastModel, timeoutMs = 5_000L)
        assertEquals(4, refined.coveredTurns)
        assertTrue(refined.render()!!.contains("Completed: 第1-4项"))

        val hangingModel = object : ChatModel {
            override val capabilities = Capabilities(toolCalls = false, vision = false, contextTokens = 32_000, reasoning = false)
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                delay(30_000L)
                return ModelReply(listOf(Part.Text("late")), StopReason.EndTurn, null)
            }
        }
        val fallback = AnchoredCompactor.refine(turns, keepRecent = 4, model = hangingModel, timeoutMs = 200L)
        assertEquals(4, fallback.coveredTurns)
        assertTrue(fallback.render()!!.contains("已完成第 1 项"))
    }

    @Test fun stepSummaryPinsUserConstraintsAcrossManyFoldedSteps() {
        var summary = StepSummary("筛选岗位")
        summary = summary.next("Step 1 phone_tap → applied", emptyList(), "点了第一个", steers = listOf("${AgentLoop.STEER_MARKER}\n不要外包，只投C++"))
        for (i in 2..35) {
            summary = summary.next("Step $i phone_scroll → applied", emptyList(), "滚动到第 $i 屏")
        }
        val rendered = summary.render(ContextCompressor.HEADER)
        assertTrue("Pinned user steer constraint must survive 35 folded steps:\n$rendered", rendered.contains("不要外包，只投C++"))
        assertTrue(rendered.contains("User constraints / corrections"))
    }

    // ---------- Phase 3: AWM User-Behavior & Correction Skill Synthesizer ----------

    @Test fun behaviorSynthesizerCreatesSkillFromUserGuidedCancelledRunAndRepeatedHabits() = runTest {
        val dispatcher = toolDispatcher(FakeScreen())
        val tools: ToolIndex = dispatcher.index
        val toolNames = dispatcher.definitions().map { it.name }.toSet()
        val skills = InMemoryPersonalSkills()
        val catalog = GuideCatalog.loadBundled()
        val episodeStore = BehaviorEpisodeStore(File(tmp.newFolder("episodes"), "behavior-episodes.json"))

        val validSkillMd = """
            ---
            name: boss-cpp-screening
            display: Boss C++ 岗位筛选
            description: 在 Boss 直聘筛选并投递 C++ 岗位时避开外包并核验送达状态
            ---
            ## 入口
            使用 `phone_launch_app` 打开 Boss 直聘进入职位列表。

            ## 步骤
            1. 使用 `phone_observe` 读取当前岗位列表，优先选择 C++ 研发岗位。
            2. 跳过外包公司，仅点击显示「立即沟通」的岗位。

            ## 容易出错的地方
            - 不要投递外包岗位，不要重复点击「继续沟通」。

            ## 怎样算办成
            聊天页出现「由你发起的沟通」且消息送达即算该岗位完成。

            ## 什么时候停下交给用户
            触发平台风控或需要验证码登录时立即停下交给用户。
        """.trimIndent()

        val model = FakeModel(ModelReply(listOf(Part.Text(validSkillMd)), StopReason.EndTurn, null))
        val synthesizer = BehaviorSkillSynthesizer(model, episodeStore)

        val events = listOf(
            RunEvent.ModelReply(1000L, 1, "", "phone_launch_app", """{"package":"com.hpbr.bosszhipin"}""", null, null, null),
            RunEvent.ToolResult(1100L, 1, "phone_launch_app", """{"ok":true,"currentApp":"com.hpbr.bosszhipin"}""", true, null),
            RunEvent.ModelReply(2000L, 2, "", "phone_tap", """{"ref":"@e1"}""", null, null, null),
            RunEvent.ToolResult(2100L, 2, "phone_tap", """{"ok":true,"changed":true,"currentApp":"com.hpbr.bosszhipin"}""", true, null),
        )
        // Even though the user stopped this open-ended Boss run ("cancelled"), user corrections trigger AWM skill synthesis!
        val ep = synthesizer.extractEpisode(
            runId = "run-boss-1",
            goal = "帮我投递C++岗位",
            events = events,
            tools = tools,
            userCorrections = listOf("跳过外包公司，只看C++"),
            outcome = "cancelled",
        )
        assertEquals(listOf("com.hpbr.bosszhipin"), ep.apps)
        assertEquals(listOf("跳过外包公司,只看C++"), ep.userCorrections)

        val result = synthesizer.recordAndSynthesize(ep, toolNames, tools, skills, catalog)
        assertTrue("Expected Draft result, got: $result", result is DraftResult.Draft)
        val draft = result as DraftResult.Draft
        assertEquals("boss-cpp-screening", draft.skill.name)
        assertTrue(draft.skill.markdown.contains("learned_from: run-boss-1"))
        assertEquals(1, episodeStore.all().size)
    }
}
