package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.run.record.RunSink
import com.wangzan101.mika.core.screen.uistate.ScreenPort
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.testing.ScriptedScreen
import com.wangzan101.mika.core.testing.Screen
import com.wangzan101.mika.core.testing.answerReply
import com.wangzan101.mika.core.testing.button
import com.wangzan101.mika.core.testing.label
import com.wangzan101.mika.core.tool.FakeScreen
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AgentLoop 计量接线测试：四段耗时、连续任务隔离、异常中断汇总。
 * 用手动假时钟（var now + clock = { now }）：各 fake 在关键点拨快时钟，
 * 各段耗时就是假时钟的读数差，与真机快慢无关。
 */
class AgentLoopMetricsTest {

    private var callSeq = 0
    private fun call(name: String, args: String = "{}") = Part.ToolCall("call${++callSeq}", name, args)
    private fun reply(vararg parts: Part) = ModelReply(parts.toList(), StopReason.ToolUse, null)
    private fun tools(vararg calls: Part.ToolCall) = reply(*calls)
    private fun finish(answer: String = "done") = answerReply(answer)

    /** 调模型前先拨快假时钟：LLM 段在假时钟上可见。 */
    private class AdvancingModel(
        private val inner: FakeModel,
        private val advance: () -> Unit,
    ) : ChatModel by inner {
        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            advance()
            return inner.complete(system, messages, tools)
        }
    }

    /** 读屏就拨快假时钟：动作段在假时钟上可见。 */
    private class AdvancingScreen(
        private val inner: ScreenPort,
        private val advance: () -> Unit,
    ) : ScreenPort by inner {
        override suspend fun snapshot(): ScreenSnapshot {
            advance()
            return inner.snapshot()
        }

        override suspend fun peek(): ScreenSnapshot {
            advance()
            return inner.peek()
        }

        override suspend fun screenshotPng(): ByteArray? {
            advance()
            return inner.screenshotPng()
        }
    }

    private fun metricsLoop(
        model: ChatModel,
        metrics: StepMetricsRecorder,
        waiter: UiSettledWaiter?,
        isSettled: (() -> Boolean)?,
        clock: () -> Long,
        screen: ScreenPort = FakeScreen(),
    ) = AgentLoop(
        model, toolDispatcher(screen, inlineScreen = true, recordFrames = true), "BASE",
        maxSteps = 60,
        sink = RunSink.NONE,
        retry = RetryPolicy(jitter = { 1.0 }),
        clock = clock,
        metrics = metrics,
        settledWaiter = waiter,
        isSettled = isSettled,
    )

    private fun assertPositiveMs(line: String, key: String) {
        val v = Regex("\"$key\":(\\d+)").find(line)?.groupValues?.get(1)?.toLongOrNull()
        assertTrue("$key should be > 0 in: $line", v != null && v > 0)
    }

    @Test
    fun fourSegmentsAreRecorded() = runTest {
        var now = 1000L
        val clock = { now }
        val lines = mutableListOf<String>()
        val recorder = StepMetricsRecorder(clock = clock, onLine = { lines.add(it) })
        val waiter = UiSettledWaiter(pollMs = 10, stableMs = 20, timeoutMs = 1000, delayFn = { now += it }, clock = clock)
        val screen = AdvancingScreen(ScriptedScreen(listOf(
            Screen("com.example.app", listOf(button("@e1", "群聊"))),
            Screen("com.example.app", listOf(button("@e1", "消息"))),
            Screen("com.example.app", listOf(label("@e1", "完成"))),
        ))) { now += 15 }
        val model = AdvancingModel(FakeModel(reply(call("phone_run", """{"commands":[{"op":"tap","targetText":"群聊"},{"op":"tap","targetText":"消息"}]}""")), finish())) { now += 25 }
        val end = metricsLoop(model, recorder, waiter, { true }, clock, screen).run("打开消息")
        assertTrue(end is TaskState.Succeeded)
        assertEquals(2, lines.size)
        val line = lines.first()
        // capture 段在假环境里恒为 0：该段只做内存里的运行时状态组装与工具列表刷新，不读屏；
        // 真正的截图发生在动作执行时（见 ran.picture），已计进 action 段。这里只断言键存在。
        assertTrue(line.contains("\"capture_ms\":"))
        assertPositiveMs(line, "llm_rtt_ms")
        assertPositiveMs(line, "action_ms")
        assertPositiveMs(line, "wait_ms")
    }

    @Test
    fun consecutiveTasksDoNotMixData() = runTest {
        var now = 1000L
        val clock = { now }
        val recorder = StepMetricsRecorder(clock = clock, onLine = {})
        val modelA = AdvancingModel(FakeModel(tools(call("phone_list_apps")), finish("好了"))) { now += 25 }
        metricsLoop(modelA, recorder, null, null, clock).run("看看装了什么")
        val summaryA = recorder.summary("看看装了什么")
        assertTrue(summaryA.contains("\"taskId\":\"看看装了什么\""))
        assertTrue(summaryA.contains("\"total_steps\":2"))
        val modelB = AdvancingModel(FakeModel(tools(call("phone_list_apps")), finish("好了"))) { now += 25 }
        metricsLoop(modelB, recorder, null, null, clock).run("再看看")
        val summaryB = recorder.summary("再看看")
        assertTrue(summaryB.contains("\"taskId\":\"再看看\""))
        assertTrue(summaryB.contains("\"total_steps\":2"))
        val summaryA2 = recorder.summary("看看装了什么")
        assertTrue(summaryA2.contains("\"total_steps\":0"))
    }

    @Test
    fun exceptionInterruptionStillSummarizes() = runTest {
        var now = 1000L
        val clock = { now }
        val lines = mutableListOf<String>()
        val recorder = StepMetricsRecorder(clock = clock, onLine = { lines.add(it) })
        val model = FakeModel(RuntimeException("boom"))
        val end = metricsLoop(model, recorder, null, null, clock).run("看看装了什么")
        assertTrue(end !is TaskState.Succeeded)
        assertEquals(1, lines.size)
        val summary = recorder.summary("看看装了什么")
        assertTrue(summary.contains("\"total_steps\":1"))
    }
}
