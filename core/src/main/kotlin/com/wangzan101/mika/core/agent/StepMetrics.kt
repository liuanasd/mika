package com.wangzan101.mika.core.agent

/**
 * 单步耗时/计量指标:记录一步里各阶段的耗时、截图与可点节点数、token 数等。
 * [toJsonLine] 手写字符串拼接输出单行 JSON,不引入序列化库,键名固定见下方实现。
 */
data class StepMetrics(
    val taskId: String, val stepIndex: Int,
    val captureMs: Long, val llmRttMs: Long, val actionMs: Long, val waitMs: Long,
    val sentImage: Boolean, val imageBytes: Int, val clickableNodes: Int, val historyImages: Int,
    val promptTokens: Int, val completionTokens: Int,
) {
    fun toJsonLine(): String = buildString {
        append('{')
        append("\"taskId\":").append(json(taskId))
        append(",\"step\":").append(stepIndex)
        append(",\"capture_ms\":").append(captureMs)
        append(",\"llm_rtt_ms\":").append(llmRttMs)
        append(",\"action_ms\":").append(actionMs)
        append(",\"wait_ms\":").append(waitMs)
        append(",\"sent_image\":").append(sentImage)
        append(",\"image_bytes\":").append(imageBytes)
        append(",\"clickable_nodes\":").append(clickableNodes)
        append(",\"history_images\":").append(historyImages)
        append(",\"prompt_tokens\":").append(promptTokens)
        append(",\"completion_tokens\":").append(completionTokens)
        append('}')
    }

    private companion object {
        fun json(s: String): String = buildString {
            append('"')
            for (c in s) when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
            append('"')
        }
    }
}

/**
 * 按任务记录多步指标:一次 [startStep] 起一步,依次 [markCapture]/[markLlm]/[markAction]/[markWait] 计各阶段耗时,
 * [setStepInfo] 补上截图/token 等静态信息,[endStep] 拼出该步 JSON 行并回调 [onLine]。
 * [summary] 汇总某个任务并清空该任务数据,可继续记下一个任务。
 */
class StepMetricsRecorder(
    val clock: () -> Long = System::currentTimeMillis,
    val onLine: (String) -> Unit = {},
) {
    private data class StepBuilder(
        val taskId: String, val step: Int,
        val startMs: Long,
        var captureMs: Long = 0,
        var llmRttMs: Long = 0,
        var actionMs: Long = 0,
        var waitMs: Long = 0,
        var sentImage: Boolean = false,
        var imageBytes: Int = 0,
        var clickableNodes: Int = 0,
        var historyImages: Int = 0,
        var promptTokens: Int = 0,
        var completionTokens: Int = 0,
    )

    private var current: StepBuilder? = null
    private val finished = mutableMapOf<String, MutableList<StepMetrics>>()
    private val replayCounts = mutableMapOf<String, Int>()
    private val replayDurationsMs = mutableMapOf<String, Long>()

    fun recordReplayStep(taskId: String, durationMs: Long = 0L) {
        if (taskId.isEmpty()) return
        replayCounts[taskId] = (replayCounts[taskId] ?: 0) + 1
        replayDurationsMs[taskId] = (replayDurationsMs[taskId] ?: 0L) + durationMs.coerceAtLeast(0L)
    }

    fun recordReplaySteps(taskId: String, count: Int, durationMs: Long = 0L) {
        if (taskId.isEmpty() || count <= 0) return
        replayCounts[taskId] = (replayCounts[taskId] ?: 0) + count
        replayDurationsMs[taskId] = (replayDurationsMs[taskId] ?: 0L) + durationMs.coerceAtLeast(0L)
    }

    fun startStep(taskId: String, step: Int) {
        current = StepBuilder(taskId, step, clock())
    }

    fun markCapture(ms: Long) {
        current?.captureMs = ms
    }

    fun markLlm(ms: Long) {
        current?.llmRttMs = ms
    }

    fun markAction(ms: Long) {
        current?.actionMs = ms
    }

    fun markWait(ms: Long) {
        current?.waitMs = ms
    }

    fun setStepInfo(sentImage: Boolean, imageBytes: Int, clickableNodes: Int, historyImages: Int, promptTokens: Int, completionTokens: Int) {
        current?.let {
            it.sentImage = sentImage
            it.imageBytes = imageBytes
            it.clickableNodes = clickableNodes
            it.historyImages = historyImages
            it.promptTokens = promptTokens
            it.completionTokens = completionTokens
        }
    }

    fun endStep(): String {
        val b = current ?: return ""
        val metrics = StepMetrics(
            taskId = b.taskId, stepIndex = b.step,
            captureMs = b.captureMs, llmRttMs = b.llmRttMs, actionMs = b.actionMs, waitMs = b.waitMs,
            sentImage = b.sentImage, imageBytes = b.imageBytes, clickableNodes = b.clickableNodes, historyImages = b.historyImages,
            promptTokens = b.promptTokens, completionTokens = b.completionTokens,
        )
        current = null
        if (b.taskId.isNotEmpty()) {
            finished.getOrPut(b.taskId) { mutableListOf() }.add(metrics)
        }
        val line = metrics.toJsonLine()
        onLine(line)
        return line
    }

    fun summary(taskId: String): String {
        val steps = finished.remove(taskId).orEmpty()
        val llmSteps = steps.size
        val replaySteps = replayCounts.remove(taskId) ?: 0
        val replayMs = replayDurationsMs.remove(taskId) ?: 0L
        val totalSteps = llmSteps + replaySteps
        val sumCapture = steps.sumOf { it.captureMs }
        val sumLlm = steps.sumOf { it.llmRttMs }
        val sumAction = steps.sumOf { it.actionMs }
        val sumWait = steps.sumOf { it.waitMs }
        val totalPrompt = steps.sumOf { it.promptTokens }
        val imageSteps = steps.count { it.sentImage }
        val ratio = if (llmSteps == 0) 0.0 else imageSteps.toDouble() / llmSteps

        val totalMsValue = steps.sumOf { it.captureMs + it.llmRttMs + it.actionMs + it.waitMs } + replayMs

        return buildString {
            append("MIKA_TASK_SUMMARY ")
            append('{')
            append("\"taskId\":").append(json(taskId))
            append(",\"total_steps\":").append(totalSteps)
            append(",\"llm_steps\":").append(llmSteps)
            append(",\"replay_steps\":").append(replaySteps)
            append(",\"replay_ms\":").append(replayMs)
            append(",\"total_ms\":").append(totalMsValue)
            append(",\"sum_capture_ms\":").append(sumCapture)
            append(",\"sum_llm_rtt_ms\":").append(sumLlm)
            append(",\"sum_action_ms\":").append(sumAction)
            append(",\"sum_wait_ms\":").append(sumWait)
            append(",\"total_prompt_tokens\":").append(totalPrompt)
            append(",\"image_steps_ratio\":").append(ratio)
            append('}')
        }
    }

    private companion object {
        fun json(s: String): String = buildString {
            append('"')
            for (c in s) when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
            append('"')
        }
    }
}
