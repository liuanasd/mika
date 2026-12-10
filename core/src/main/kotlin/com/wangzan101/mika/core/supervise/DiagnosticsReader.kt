package com.wangzan101.mika.core.supervise

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * 只读诊断数据读取器：安全读取端侧私有目录下的 `step_metrics.jsonl` 与
 * `process_exit_reasons.jsonl`，供 `GET /api/v1/control/diagnostics` 输出。
 * 绝不暴露 API Key、令牌或用户敏感凭证，仅返回步级耗时摘要与进程退出取证。
 */
object DiagnosticsReader {
    private const val SUMMARY_PREFIX = "MIKA_TASK_SUMMARY "
    private val json = Json { ignoreUnknownKeys = true }
    private val vmRss = Regex("""^VmRSS:\s+(\d+)\s+kB\s*$""")

    /** Read Linux's current resident set size for this process in KiB. */
    fun processRssKb(status: File = File("/proc/self/status")): Long? = runCatching {
        status.useLines { lines ->
            lines.firstNotNullOfOrNull { vmRss.matchEntire(it)?.groupValues?.get(1)?.toLongOrNull() }
        }
    }.getOrNull()

    fun emptyReport(limit: Int = 20, nowMs: Long = System.currentTimeMillis()): JsonObject =
        buildJsonObject {
            put("generated_at_ms", nowMs)
            put("limit", limit)
            put("step_metrics_file_exists", false)
            put("process_exit_file_exists", false)
            putJsonArray("task_summaries") {}
            putJsonArray("recent_steps") {}
            putJsonArray("process_exit_reasons") {}
        }

    fun buildReport(
        stepMetricsFile: File?,
        processExitFile: File?,
        limit: Int = 20,
        nowMs: Long = System.currentTimeMillis(),
        extra: Map<String, JsonElement> = emptyMap(),
    ): JsonObject {
        val cappedLimit = limit.coerceIn(1, 100)
        val stepExists = stepMetricsFile?.isFile == true
        val exitExists = processExitFile?.isFile == true

        val summaries = mutableListOf<JsonObject>()
        val recentSteps = mutableListOf<JsonObject>()

        if (stepExists && stepMetricsFile != null) {
            val lines = readTailLines(stepMetricsFile, cappedLimit * 8)
            for (line in lines) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                if (trimmed.startsWith(SUMMARY_PREFIX)) {
                    val raw = trimmed.removePrefix(SUMMARY_PREFIX).trim()
                    parseJsonObject(raw)?.let { summaries.add(enrichSummary(it)) }
                } else if (trimmed.startsWith("{")) {
                    parseJsonObject(trimmed)?.let { recentSteps.add(it) }
                }
            }
        }

        val exitReasons = mutableListOf<JsonObject>()
        if (exitExists && processExitFile != null) {
            val lines = readTailLines(processExitFile, cappedLimit * 2)
            for (line in lines) {
                val trimmed = line.trim()
                if (trimmed.startsWith("{")) {
                    parseJsonObject(trimmed)?.let { exitReasons.add(it) }
                }
            }
        }

        return buildJsonObject {
            put("generated_at_ms", nowMs)
            put("limit", cappedLimit)
            put("step_metrics_file_exists", stepExists)
            put("process_exit_file_exists", exitExists)
            extra.forEach { (k, v) -> put(k, v) }
            putJsonArray("task_summaries") {
                summaries.takeLast(cappedLimit).forEach { add(it) }
            }
            putJsonArray("recent_steps") {
                recentSteps.takeLast(cappedLimit).forEach { add(it) }
            }
            putJsonArray("process_exit_reasons") {
                exitReasons.takeLast(cappedLimit).forEach { add(it) }
            }
        }
    }

    private fun enrichSummary(obj: JsonObject): JsonObject {
        val captureMs = (obj["sum_capture_ms"] as? JsonPrimitive)?.longOrNull ?: 0L
        val actionMs = (obj["sum_action_ms"] as? JsonPrimitive)?.longOrNull ?: 0L
        val waitMs = (obj["sum_wait_ms"] as? JsonPrimitive)?.longOrNull ?: 0L
        val replayMs = (obj["replay_ms"] as? JsonPrimitive)?.longOrNull ?: 0L
        val totalSteps = (obj["total_steps"] as? JsonPrimitive)?.longOrNull ?: 0L
        return buildJsonObject {
            obj.forEach { (k, v) -> put(k, v) }
            if ("llm_steps" !in obj) put("llm_steps", totalSteps)
            if ("replay_steps" !in obj) put("replay_steps", 0L)
            if ("device_ms" !in obj) put("device_ms", captureMs + actionMs + waitMs + replayMs)
        }
    }

    private fun parseJsonObject(raw: String): JsonObject? =
        runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()

    private fun readTailLines(file: File, maxLines: Int): List<String> {
        if (!file.isFile || maxLines <= 0) return emptyList()
        val ring = ArrayDeque<String>(maxLines + 1)
        runCatching {
            file.bufferedReader(Charsets.UTF_8).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    if (ring.size >= maxLines) ring.removeFirst()
                    ring.addLast(line)
                    line = reader.readLine()
                }
            }
        }
        return ring.toList()
    }
}
