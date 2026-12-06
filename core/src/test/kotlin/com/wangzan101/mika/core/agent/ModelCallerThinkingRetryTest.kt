package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelCallHint
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.StreamingChatModel
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.tool.FakeScreen
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCallerThinkingRetryTest {
    private val history = listOf(Message(Role.User, listOf(Part.Text("计算复利并生成图表")), Author.User))
    private val toolSpecs = listOf(ToolSpec("sandbox_exec", "run", """{"type":"object"}"""))

    private class CapturingThinkingModel(private val scripted: List<ModelReply>) : StreamingChatModel {
        override val name = "thinking-test-model"
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = true)
        val seenHints = mutableListOf<ModelCallHint?>()
        val seenMessages = mutableListOf<List<Message>>()
        private var index = 0

        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
            completeStreaming(system, messages, tools) {}

        override suspend fun completeStreaming(
            system: String,
            messages: List<Message>,
            tools: List<ToolSpec>,
            onText: (String) -> Unit,
        ): ModelReply {
            val hint = currentCoroutineContext()[ModelCallHint]
            seenHints += hint
            seenMessages += messages
            hint?.onThinking?.invoke("步骤 ${index + 1} 思考中")
            return scripted[index++]
        }
    }

    @Test
    fun toolCallPhaseUsesLowReasoningAndRecoversOnceOnThinkingOnlyMaxTokens() = runTest {
        val model = CapturingThinkingModel(
            listOf(
                ModelReply(listOf(Part.Thinking("长篇手工推演...")), StopReason.MaxTokens, null),
                ModelReply(listOf(Part.ToolCall("c1", "sandbox_exec", """{"command":"python3 a.py"}""")), StopReason.ToolUse, null),
            ),
        )
        val events = mutableListOf<RunEvent>()
        val caller = ModelCaller(model, toolDispatcher(FakeScreen()), null, SpeedFlags.OFF, RetryPolicy.NONE, events::add, { 100L })
        caller.reset("SYS")

        val thinkingUpdates = mutableListOf<String>()
        val reply = caller.ask(history, toolSpecs, step = 1, onText = {}, onThinking = thinkingUpdates::add)

        assertEquals(StopReason.ToolUse, reply.stopReason)
        assertEquals(1, reply.parts.filterIsInstance<Part.ToolCall>().size)
        assertEquals(2, model.seenHints.size)
        assertEquals("low", model.seenHints[0]?.reasoningEffort)
        assertEquals(true, model.seenHints[0]?.autoReasoningEffort)
        assertEquals("none", model.seenHints[1]?.reasoningEffort)
        assertTrue(model.seenMessages[1].size > model.seenMessages[0].size)
        assertTrue(events.filterIsInstance<RunEvent.State>().any { it.name == "model_retry" && "max_tokens_thinking" in it.detail })
        assertTrue(thinkingUpdates.contains(""))
        assertTrue(thinkingUpdates.last() == "步骤 2 思考中")
    }

    @Test
    fun leanContextCapsRoutineToolStepMaxTokensAndDropsOnTruncationRetry() = runTest {
        assertEquals(3_072, ModelCaller.ROUTINE_TOOL_MAX_TOKENS)
        val model = CapturingThinkingModel(
            listOf(
                ModelReply(listOf(Part.Thinking("过多思考...")), StopReason.MaxTokens, null),
                ModelReply(listOf(Part.ToolCall("c2", "phone_tap", """{"x":100,"y":200}""")), StopReason.ToolUse, null),
                ModelReply(listOf(Part.ToolCall("c3", "phone_tap", """{"x":200,"y":300}""")), StopReason.ToolUse, null),
            ),
        )
        val events = mutableListOf<RunEvent>()
        val leanFlags = SpeedFlags.OFF.copy(leanContext = true)
        val caller = ModelCaller(model, toolDispatcher(FakeScreen()), null, leanFlags, RetryPolicy.NONE, events::add, { 100L })
        caller.reset("SYS")

        val reply = caller.ask(history, toolSpecs, step = 2, onText = {})
        assertEquals(StopReason.ToolUse, reply.stopReason)
        assertEquals(2, model.seenHints.size)
        assertEquals(ModelCaller.ROUTINE_TOOL_MAX_TOKENS, model.seenHints[0]?.maxTokens)
        assertEquals(null, model.seenHints[1]?.maxTokens)
        assertEquals("none", model.seenHints[1]?.reasoningEffort)

        // 同任务后续第 3 步直接按 reasoningEffort="none" 发送，不再重复触发 max_tokens_thinking 重试
        val step3 = caller.ask(history, toolSpecs, step = 3, onText = {})
        assertEquals(StopReason.ToolUse, step3.stopReason)
        assertEquals(3, model.seenHints.size)
        assertEquals("none", model.seenHints[2]?.reasoningEffort)
    }
}
