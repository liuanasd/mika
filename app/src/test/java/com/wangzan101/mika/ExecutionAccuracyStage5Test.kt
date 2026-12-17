package com.wangzan101.mika

import com.wangzan101.mika.cloud.CloudConversationEngine
import com.wangzan101.mika.cloud.DISPLAY_AMENDMENT
import com.wangzan101.mika.cloud.PlanPrivacy
import com.wangzan101.mika.cloud.PlanStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Stage 5 regression suite:
 * 1. Accumulated 3072-cp steering transcripts pass `PlanPrivacy.validTranscript` (never wiped on archive).
 * 2. Independent `conversationId` decouples conversation continuity from finished `taskId`.
 * 3. Continuing an old finished session preserves turns, verified facts, drafts, and survives restart.
 */
class ExecutionAccuracyStage5Test {

    private val testScope = "a".repeat(64)

    @Test
    fun amended3072CodePointTranscriptSurvivesArchiveValidation() {
        val original = "帮我在 BOSS 直聘筛选北京和上海的 C++ 后台开发实习岗位并查看详细要求"
        val amendment = "另外优先关注做 Linux 网络编程、高性能存储和分布式系统的团队，不要投递外包公司"
        val longTranscript = buildString {
            append(original)
            repeat(40) {
                append(DISPLAY_AMENDMENT)
                append(amendment)
            }
        }
        val cp = longTranscript.codePointCount(0, longTranscript.length)
        assertTrue("transcript should exceed single-goal 1024cp limit, got $cp", cp > 1024)
        assertTrue("transcript should stay <= 4096cp, got $cp", cp <= 4096)

        // Old validGoal() rejected > 1024cp, wiping archived goals to "".
        assertFalse(PlanPrivacy.validGoal(longTranscript))
        // New validTranscript() preserves valid amended transcripts while still rejecting S1/S2 secrets.
        assertTrue(PlanPrivacy.validTranscript(longTranscript))
        assertFalse(PlanPrivacy.validTranscript(longTranscript + " 请输入支付密码 123456"))
    }

    @Test
    fun finishedTaskConversationStaysContinuableAcrossFollowUpChatChainedTasksAndRestart() {
        var now = 1_700_000_000_000L
        val engine = CloudConversationEngine(clockMs = { now })

        // 1. Start conversation and finish Task 1 with verified facts.
        val conv1 = engine.createConversation(testScope)
        assertTrue(conv1.conversationId.startsWith("conv_"))
        val task1 = PlanStatus(
            taskId = "task_001",
            scope = testScope,
            step = 5,
            state = "VERIFIED_DONE",
            message = "已核对：手机剩余存储空间 128 GB",
            goal = "帮我查一下手机剩余存储空间",
            startedAt = now,
            endedAt = now + 15_000L,
            conversationId = conv1.conversationId,
        )
        val afterTask1 = engine.attachTaskOutcome(conv1.conversationId, task1)
        assertEquals(conv1.conversationId, afterTask1.conversationId)
        assertEquals(listOf("task_001"), afterTask1.taskIds)
        assertEquals(listOf("手机剩余存储空间 128 GB"), afterTask1.verifiedFacts)
        assertEquals(2, afterTask1.turns.size)

        // 2. Follow-up chat inside the SAME finished conversation does not lose prior task history.
        now += 20_000L
        engine.appendTurn(conv1.conversationId, "user", "这个空间够装大型游戏吗？")
        engine.appendTurn(conv1.conversationId, "assistant", "128 GB 剩余空间充足，可以流畅安装多个大型手游。")
        engine.updateDraft(conv1.conversationId, "顺便帮我清理缓存")

        // 3. Build follow-up device goal inside same conversation -> inherits verified facts!
        val chainedGoal = engine.buildFollowUpGoal(conv1.conversationId, "顺便打开应用管理看看最大的应用")
        assertTrue(chainedGoal.contains("手机剩余存储空间 128 GB"))
        assertTrue(chainedGoal.contains("顺便打开应用管理看看最大的应用"))

        // 4. Attach chained Task 2 to SAME conversationId (independent of taskId!).
        val task2 = PlanStatus(
            taskId = "task_002",
            scope = testScope,
            step = 4,
            state = "VERIFIED_DONE",
            message = "已核对：占用最大的是原神（28 GB）",
            goal = chainedGoal,
            startedAt = now + 5_000L,
            endedAt = now + 25_000L,
            conversationId = conv1.conversationId,
        )
        val afterTask2 = engine.attachTaskOutcome(conv1.conversationId, task2)
        assertEquals(listOf("task_001", "task_002"), afterTask2.taskIds)
        assertEquals(2, afterTask2.verifiedFacts.size)

        // 5. Creating a new conversation allocates a brand-new conversationId without wiping old one.
        val conv2 = engine.createConversation(testScope)
        assertNotEquals(conv1.conversationId, conv2.conversationId)
        assertEquals(conv2.conversationId, engine.activeConversationId())

        // 6. Simulate app process restart via JSON snapshot export/import:
        // switching back to old conversation restores turns, verified facts, taskIds, and draft!
        val persisted = engine.exportJson()
        val restoredEngine = CloudConversationEngine(clockMs = { now + 60_000L })
        assertTrue(restoredEngine.importJson(persisted, testScope))

        val reopened = restoredEngine.findByTaskId("task_001")
        assertNotNull(reopened)
        assertEquals(conv1.conversationId, reopened!!.conversationId)
        assertEquals("顺便帮我清理缓存", reopened.draft)
        assertEquals(2, reopened.verifiedFacts.size)
        val turns = restoredEngine.dialogueFor(reopened.conversationId)
        assertTrue(turns.any { it.text.contains("手机剩余存储空间 128 GB") })
        assertTrue(turns.any { it.text.contains("够装大型游戏吗") })
    }
}
