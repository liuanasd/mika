package com.wangzan101.mika.chat.ui

import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.agent.ToolCallSummary
import com.wangzan101.mika.core.agent.Turn
import com.wangzan101.mika.core.run.record.RunEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatToolPillsAndThinkingTest {
    @Test
    fun completedAndRunningCapsuleFormattingMatchesSpec() {
        assertEquals("✓ 沙盒执行 · 1.8s", ToolPillFormat.completedCapsuleText("沙盒执行", 1_800L, failed = false))
        assertEquals("✓ 拉取沙盒文件 · 0.4s", ToolPillFormat.completedCapsuleText("拉取沙盒文件", 400L, failed = false))
        assertEquals("✕ 沙盒执行 · 95ms", ToolPillFormat.completedCapsuleText("沙盒执行", 95L, failed = true))
        assertEquals("✓ 沙盒执行", ToolPillFormat.completedCapsuleText("沙盒执行", 0L, failed = false))
        assertEquals("正在运行：沙盒执行", ToolPillFormat.runningCapsuleText("沙盒执行"))
        assertEquals("正在写入脚本...", ToolPillFormat.latestLine("第一步读取数据\n\n  正在写入脚本...  \n"))
    }

    @Test
    fun reducePreservesThinkingAndLiveToolAndDurationAcrossCompletion() {
        val initial = Exchange("计算分析", emptyList(), ExchangeStatus.Working, live = true, runId = "r-1")
        val thinkingState = TaskState.Running(step = 1, note = "", thinking = "第一行思考\n第二行关键思考")
        val step1 = ChatReduce.reduce(initial, thinkingState, toolLabel = { it })
        assertEquals("第一行思考\n第二行关键思考", step1.thinking)
        assertNull(step1.liveTool)

        val executingTool = TaskState.Running(step = 1, note = "", tool = "sandbox_exec", thinking = "第一行思考\n第二行关键思考")
        val step2 = ChatReduce.reduce(step1, executingTool, toolLabel = { if (it == "sandbox_exec") "沙盒执行" else it })
        assertEquals("sandbox_exec", step2.liveTool)

        val withAct = step2.copy(
            activities = listOf(RunEvent.Activity(100L, 1, "act", "sandbox_exec", effect = "completed", durationMs = 1_800L)),
        )
        val finished = ChatReduce.reduce(withAct, TaskState.Succeeded("完成结果"))
        assertNull(finished.liveTool)
        assertEquals(1, finished.activities.size)
        assertEquals(1_800L, finished.activities[0].durationMs)
        assertEquals("第一行思考\n第二行关键思考", finished.thinking)
    }

    @Test
    fun fromTurnRestoresPersistedToolCallsAndThinkingAndKeepsKeysStable() {
        val turn = Turn(
            userText = "帮我统计数据",
            outcome = "统计完成",
            status = "succeeded",
            atMs = 1_000L,
            toolCalls = listOf(
                ToolCallSummary("sandbox_exec", 1_800L, failed = false),
                ToolCallSummary("sandbox_pull_to_phone", 400L, failed = false),
            ),
            thinking = "准备用 Python pandas 统计",
        )
        val ex = ChatReduce.fromTurn(turn)
        assertEquals(2, ex.activities.size)
        assertEquals(1_800L, ex.activities[0].durationMs)
        assertEquals(400L, ex.activities[1].durationMs)
        assertEquals("准备用 Python pandas 统计", ex.thinking)

        val keys = chatItemKeys(listOf(ex), kept = null, phoneSetupRow = null, hasBlocked = false)
        assertTrue(keys.contains("u0"))
        assertTrue(keys.contains("r0"))
    }
}
