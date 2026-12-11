package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.StreamingChatModel
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.testing.answerReply
import com.wangzan101.mika.core.tool.FakeScreen
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 免费模型轮询:主模型一直不回复时,不等整轮 60 秒无输出超时,25 秒后换下一个免费模型。 */
class ModelCallerSilentPollTest {
    private val caps = Capabilities(toolCalls = true, vision = false, contextTokens = 32_000, reasoning = false)
    private val history = listOf(Message(Role.User, listOf(Part.Text("你好")), Author.User))

    private class Silent(override val name: String) : ChatModel {
        var calls = 0
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 32_000, reasoning = false)
        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            calls++
            awaitCancellation()
        }
    }

    private class Answerer(override val name: String) : ChatModel {
        var calls = 0
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 32_000, reasoning = false)
        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            calls++
            return answerReply("ok-$name")
        }
    }

    /** 先安静一阵,再开始吐字,之后慢慢答完。 */
    private class SlowStreamer(override val name: String, private val firstOutputMs: Long, private val finishMs: Long) : StreamingChatModel {
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 32_000, reasoning = false)
        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
            completeStreaming(system, messages, tools) {}
        override suspend fun completeStreaming(system: String, messages: List<Message>, tools: List<ToolSpec>, onText: (String) -> Unit): ModelReply {
            delay(firstOutputMs)
            onText("ok")
            delay(finishMs - firstOutputMs)
            return answerReply("ok-$name")
        }
    }

    @Test fun silentMainSwitchesToTheNextFreeModelBeforeTheIdleLimit() = runTest {
        val main = Silent("cn:glm-5.4")
        val backup = Answerer("cn:hy4flash-free")
        val events = mutableListOf<RunEvent>()
        val caller = ModelCaller(main, toolDispatcher(FakeScreen()), null, SpeedFlags.OFF,
            RetryPolicy(maxRetries = 3, jitter = { 0.0 }), events::add, { 0 }, fallbacks = listOf(backup))
            .also { it.reset("") }
        val reply = caller.ask(history, emptyList(), step = 1)
        assertEquals(listOf(Part.Text("ok-cn:hy4flash-free")), reply.parts)
        assertSame(backup, caller.lastMainUsed)
        assertEquals(1, main.calls)
        assertEquals(ModelCaller.SILENT_FAILOVER_MS, currentTime)
        assertTrue(currentTime < MODEL_WAIT_IDLE_MS)
        assertTrue(events.filterIsInstance<RunEvent.State>().any { it.name == "model_switch" })
    }

    @Test fun streamingMainThatAlreadyStartedAnsweringIsNotCutAtTheSilentLimit() = runTest {
        val main = SlowStreamer("slow", firstOutputMs = 10_000, finishMs = 40_000)
        val backup = Answerer("backup")
        val caller = ModelCaller(main, toolDispatcher(FakeScreen()), null, SpeedFlags.OFF, RetryPolicy.NONE, {}, { 0 },
            fallbacks = listOf(backup))
            .also { it.reset("") }
        val reply = caller.ask(history, emptyList(), step = 1, onText = {})
        assertEquals(listOf(Part.Text("ok-slow")), reply.parts)
        assertEquals(0, backup.calls)
    }
}
