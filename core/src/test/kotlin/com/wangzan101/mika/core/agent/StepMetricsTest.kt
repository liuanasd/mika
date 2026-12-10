package com.wangzan101.mika.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StepMetricsTest {

    @Test
    fun endStepJsonContainsAllKeysAndCorrectValues() {
        val lines = mutableListOf<String>()
        val recorder = StepMetricsRecorder(clock = { 1000L }, onLine = { lines.add(it) })

        recorder.startStep("task-a", 0)
        recorder.markCapture(10L)
        recorder.markLlm(20L)
        recorder.markAction(30L)
        recorder.markWait(40L)
        recorder.setStepInfo(sentImage = true, imageBytes = 500, clickableNodes = 7, historyImages = 2, promptTokens = 11, completionTokens = 12)
        val line = recorder.endStep()

        assertEquals(1, lines.size)
        assertEquals(line, lines.first())

        val expected = listOf(
            "taskId", "step", "capture_ms", "llm_rtt_ms", "action_ms", "wait_ms",
            "sent_image", "image_bytes", "clickable_nodes", "history_images", "prompt_tokens", "completion_tokens",
        )
        for (key in expected) assertTrue("missing key $key", line.contains("\"$key\":"))

        assertTrue(line.contains("\"taskId\":\"task-a\""))
        assertTrue(line.contains("\"step\":0"))
        assertTrue(line.contains("\"capture_ms\":10"))
        assertTrue(line.contains("\"llm_rtt_ms\":20"))
        assertTrue(line.contains("\"action_ms\":30"))
        assertTrue(line.contains("\"wait_ms\":40"))
        assertTrue(line.contains("\"sent_image\":true"))
        assertTrue(line.contains("\"image_bytes\":500"))
        assertTrue(line.contains("\"clickable_nodes\":7"))
        assertTrue(line.contains("\"history_images\":2"))
        assertTrue(line.contains("\"prompt_tokens\":11"))
        assertTrue(line.contains("\"completion_tokens\":12"))
    }

    @Test
    fun summaryComputesSumsAndRatio() {
        val recorder = StepMetricsRecorder(clock = { 1000L })

        recorder.startStep("task-a", 0)
        recorder.markCapture(10L)
        recorder.markLlm(20L)
        recorder.markAction(30L)
        recorder.markWait(40L)
        recorder.setStepInfo(sentImage = true, imageBytes = 1, clickableNodes = 1, historyImages = 1, promptTokens = 5, completionTokens = 6)
        recorder.endStep()

        recorder.startStep("task-a", 1)
        recorder.markCapture(2L)
        recorder.markLlm(4L)
        recorder.markAction(6L)
        recorder.markWait(8L)
        recorder.setStepInfo(sentImage = false, imageBytes = 1, clickableNodes = 1, historyImages = 1, promptTokens = 7, completionTokens = 8)
        recorder.endStep()

        val summary = recorder.summary("task-a")

        assertTrue(summary.startsWith("MIKA_TASK_SUMMARY "))
        assertTrue(summary.contains("\"taskId\":\"task-a\""))
        assertTrue(summary.contains("\"total_steps\":2"))
        assertTrue(summary.contains("\"total_ms\":120"))
        assertTrue(summary.contains("\"sum_capture_ms\":12"))
        assertTrue(summary.contains("\"sum_llm_rtt_ms\":24"))
        assertTrue(summary.contains("\"sum_action_ms\":36"))
        assertTrue(summary.contains("\"sum_wait_ms\":48"))
        assertTrue(summary.contains("\"total_prompt_tokens\":12"))
        assertTrue(summary.contains("\"image_steps_ratio\":0.5"))
    }

    @Test
    fun consecutiveTasksDoNotMixData() {
        val recorder = StepMetricsRecorder(clock = { 1000L })

        recorder.startStep("task-a", 0)
        recorder.markCapture(1L)
        recorder.markLlm(1L)
        recorder.markAction(1L)
        recorder.markWait(1L)
        recorder.setStepInfo(sentImage = true, imageBytes = 1, clickableNodes = 1, historyImages = 1, promptTokens = 1, completionTokens = 1)
        recorder.endStep()

        val summaryA = recorder.summary("task-a")
        assertTrue(summaryA.contains("\"total_steps\":1"))
        assertTrue(summaryA.contains("\"total_ms\":4"))
        assertTrue(summaryA.contains("\"total_prompt_tokens\":1"))
        assertTrue(summaryA.contains("\"image_steps_ratio\":1.0"))

        recorder.startStep("task-b", 0)
        recorder.markCapture(10L)
        recorder.markLlm(10L)
        recorder.markAction(10L)
        recorder.markWait(10L)
        recorder.setStepInfo(sentImage = false, imageBytes = 1, clickableNodes = 1, historyImages = 1, promptTokens = 2, completionTokens = 2)
        recorder.endStep()

        val summaryB = recorder.summary("task-b")
        assertTrue(summaryB.contains("\"taskId\":\"task-b\""))
        assertTrue(summaryB.contains("\"total_steps\":1"))
        assertTrue(summaryB.contains("\"total_ms\":40"))
        assertTrue(summaryB.contains("\"total_prompt_tokens\":2"))
        assertTrue(summaryB.contains("\"image_steps_ratio\":0.0"))

        // 汇总后应清空,再次汇总应为空
        val summaryA2 = recorder.summary("task-a")
        assertTrue(summaryA2.contains("\"total_steps\":0"))
    }
}
