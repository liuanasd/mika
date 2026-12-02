package com.wangzan101.mika.core.frontdesk

import com.wangzan101.mika.core.agent.RetryPolicy
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.StreamingChatModel
import com.wangzan101.mika.core.model.ToolSpec
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.SocketTimeoutException

class DeskBrainRetryTest {
    private class ScriptedStreamingModel(
        override val name: String,
        private val script: suspend (attempt: Int, onText: (String) -> Unit) -> ModelReply,
    ) : StreamingChatModel {
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8192, reasoning = false)
        var attempts = 0

        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
            completeStreaming(system, messages, tools) {}

        override suspend fun completeStreaming(
            system: String,
            messages: List<Message>,
            tools: List<ToolSpec>,
            onText: (String) -> Unit,
        ): ModelReply {
            attempts++
            return script(attempts, onText)
        }
    }

    private fun collectingCtx(out: StringBuilder) = object : ReplyContext {
        override suspend fun say(delta: String) { out.append(delta) }
        override suspend fun callTool(name: String, arguments: JsonObject): JsonObject? = null
    }

    @Test
    fun streamingBrainRetriesTransientNetworkErrorBeforeFirstToken() = runTest {
        val sleeps = mutableListOf<Long>()
        val model = ScriptedStreamingModel("kaggle-qwen3-coder-30b") { attempt, onText ->
            if (attempt == 1) throw ModelError.Network(SocketTimeoutException("connect timed out"))
            onText("已恢复连接，可以继续。")
            ModelReply(listOf(Part.Text("已恢复连接，可以继续。")), StopReason.EndTurn, usage = null)
        }
        val brain = LlmBrain(
            model = model,
            system = "test",
            tools = emptyList(),
            retryPolicy = RetryPolicy(maxRetries = 2, baseMs = 1_000, maxBackoffMs = 3_000, jitter = { 0.0 }),
            sleepMs = { sleeps += it },
        )
        val out = StringBuilder()
        brain.reply("你好", collectingCtx(out))
        assertEquals("kaggle-qwen3-coder-30b", brain.modelName)
        assertEquals(2, model.attempts)
        assertEquals(1, sleeps.size)
        assertEquals("已恢复连接，可以继续。", out.toString())
    }

    @Test
    fun streamingBrainDoesNotRetryAfterPartialTextSpoken() = runTest {
        val model = ScriptedStreamingModel("kaggle-qwen3-coder-30b") { _, onText ->
            onText("已经说出一半")
            kotlinx.coroutines.yield()
            throw ModelError.StreamCut()
        }
        val brain = LlmBrain(
            model = model,
            system = "test",
            tools = emptyList(),
            retryPolicy = RetryPolicy(maxRetries = 2, baseMs = 1_000, maxBackoffMs = 3_000, jitter = { 0.0 }),
            sleepMs = {},
        )
        val out = StringBuilder()
        try {
            brain.reply("继续", collectingCtx(out))
            fail("Expected StreamCut")
        } catch (_: ModelError.StreamCut) {
            // expected
        }
        assertEquals(1, model.attempts)
        assertEquals("已经说出一半", out.toString())
    }

    @Test
    fun streamingBrainDoesNotRetryNonTransientContextTooLong() = runTest {
        val model = ScriptedStreamingModel("kaggle-qwen3-coder-30b") { _, _ ->
            throw ModelError.ContextTooLong()
        }
        val brain = LlmBrain(
            model = model,
            system = "test",
            tools = emptyList(),
            retryPolicy = RetryPolicy(maxRetries = 2, baseMs = 1_000, maxBackoffMs = 3_000, jitter = { 0.0 }),
            sleepMs = {},
        )
        try {
            brain.reply("长对话", collectingCtx(StringBuilder()))
            fail("Expected ContextTooLong")
        } catch (_: ModelError.ContextTooLong) {
            // expected
        }
        assertEquals(1, model.attempts)
        assertTrue(brain.modelName == "kaggle-qwen3-coder-30b")
    }
}
