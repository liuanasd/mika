package com.wangzan101.mika.core.telemetry

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream

/**
 * 本地运行与资源行为审计记录（对齐 OpenTelemetry GenAI & Mobile 语义约定）。
 * 仅在后台旁路采集，不阻塞主链路，不记录 API Key、令牌或用户敏感原文。
 */
@Serializable
data class AuditEvent(
    val tsMs: Long,
    /** op（操作行为）| res（资源采样）| alert（异常告警） */
    val kind: String,
    val opName: String,
    val status: String = "ok",
    val runId: String? = null,
    val durationMs: Long? = null,
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val cachedTokens: Int? = null,
    val model: String? = null,
    val appPackage: String? = null,
    val detail: String? = null,
    val metrics: Map<String, Double> = emptyMap(),
)

/** 某一时刻的进程资源与 UI 流畅度快照（含 AndroidX JankStats 掉帧统计）。 */
@Serializable
data class ResourceSnapshot(
    val sampledAtMs: Long = 0L,
    val javaHeapUsedMb: Double = 0.0,
    val javaHeapMaxMb: Double = 0.0,
    val nativeHeapMb: Double = 0.0,
    val totalPssMb: Double = 0.0,
    val threadCount: Int = 0,
    val rxKb: Long = 0L,
    val txKb: Long = 0L,
    val batteryPct: Int = -1,
    val charging: Boolean = false,
    val thermalStatus: String = "none",
    val screenInteractive: Boolean = true,
    val activeTasks: Int = 0,
    val activeVirtualDisplays: Int = 0,
    val totalFrames: Long = 0L,
    val jankFrames: Long = 0L,
    val maxFrameMs: Double = 0.0,
    val displayFps: Double = 0.0,
) {
    val jankPct: Double
        get() = if (totalFrames <= 0L) 0.0 else (jankFrames.toDouble() * 100.0 / totalFrames.toDouble())
}

@Serializable
data class ToolAuditStat(
    val tool: String,
    val calls: Int,
    val failures: Int,
    val avgDurationMs: Long,
    val maxDurationMs: Long,
)

@Serializable
data class ModelAuditStat(
    val model: String,
    val calls: Int,
    val avgLatencyMs: Long,
    val maxLatencyMs: Long,
    val totalInputTokens: Long,
    val totalOutputTokens: Long,
    val avgTps: Double = 0.0,
    val peakTps: Double = 0.0,
)

/** 单步四阶段耗时拆解统计（感知 / 模型 / 动作 / 等待）。 */
@Serializable
data class StepTimingStat(
    val steps: Int,
    val avgPerceiveMs: Long,
    val avgLlmMs: Long,
    val avgActMs: Long,
    val avgWaitMs: Long,
    val p95TotalMs: Long,
    val visionSteps: Int,
)

@Serializable
data class AuditSummary(
    val generatedAtMs: Long,
    val totalOps: Int,
    val totalAlerts: Int,
    val toolStats: List<ToolAuditStat>,
    val modelStats: List<ModelAuditStat>,
    val peakPssMb: Double,
    val peakJavaHeapMb: Double,
    val alerts: List<String>,
    val latestResource: ResourceSnapshot?,
    val stepTiming: StepTimingStat? = null,
)

/** 滚动 NDJSON 审计日志存储（单文件上限 2 MiB，满额自动轮转，任何 IO 失败静默降级）。 */
class AuditJsonlStore(
    private val dir: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
) {
    val logFile: File get() = File(dir, LOG_FILE_NAME)
    private val prevFile: File get() = File(dir, PREV_FILE_NAME)
    private val json = Json { encodeDefaults = false; ignoreUnknownKeys = true }

    @Synchronized
    fun append(event: AuditEvent) {
        runCatching {
            dir.mkdirs()
            val f = logFile
            if (f.exists() && f.length() >= maxBytes) {
                if (prevFile.exists()) prevFile.delete()
                f.renameTo(prevFile)
            }
            val line = json.encodeToString(event) + "\n"
            FileOutputStream(f, true).use { it.write(line.toByteArray(Charsets.UTF_8)) }
        }
    }

    @Synchronized
    fun readRecent(limit: Int = 200): List<AuditEvent> {
        val f = logFile
        if (!f.isFile) return emptyList()
        return runCatching {
            val lines = f.readLines(Charsets.UTF_8)
            lines.takeLast(limit.coerceIn(1, 2000)).mapNotNull { line ->
                if (line.isBlank()) null
                else runCatching { json.decodeFromString<AuditEvent>(line) }.getOrNull()
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun clear() {
        runCatching {
            if (logFile.exists()) logFile.delete()
            if (prevFile.exists()) prevFile.delete()
        }
    }

    companion object {
        const val LOG_FILE_NAME = "audit.jsonl"
        const val PREV_FILE_NAME = "audit.prev.jsonl"
        const val DEFAULT_MAX_BYTES = 2L * 1024L * 1024L
    }
}

/** 审计分析器：汇总全部操作耗时/失败率/模型吞吐与资源行为异常。 */
object AuditAnalyzer {
    const val HIGH_PSS_MB = 650.0
    const val HIGH_JANK_PCT = 10.0
    const val SLOW_LLM_MS = 30_000L
    const val SLOW_TOOL_MS = 10_000L

    fun analyze(
        events: List<AuditEvent>,
        latestRes: ResourceSnapshot? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): AuditSummary {
        val ops = events.filter { it.kind == "op" }
        val resEvents = events.filter { it.kind == "res" }

        val toolGroups = ops.filter { it.opName.startsWith("execute_tool:") }
            .groupBy { it.opName.removePrefix("execute_tool:") }
        val toolStats = toolGroups.map { (tool, list) ->
            val durs = list.mapNotNull { it.durationMs }
            ToolAuditStat(
                tool = tool,
                calls = list.size,
                failures = list.count { it.status != "ok" },
                avgDurationMs = if (durs.isEmpty()) 0L else durs.sum() / durs.size,
                maxDurationMs = durs.maxOrNull() ?: 0L,
            )
        }.sortedByDescending { it.calls }

        val modelGroups = ops.filter { (it.opName == "gen_ai.chat" || it.opName == "desk.reply") && !it.model.isNullOrBlank() }
            .groupBy { it.model!! }
        val modelStats = modelGroups.map { (model, list) ->
            val durs = list.mapNotNull { it.durationMs }
            val totalOut = list.sumOf { (it.outputTokens ?: 0).toLong() }
            val callTpsList = list.mapNotNull { ev ->
                ev.metrics["tps"]?.takeIf { it > 0.0 } ?: run {
                    val out = ev.outputTokens ?: 0
                    val dur = ev.durationMs ?: 0L
                    if (out > 0 && dur > 0L) out * 1000.0 / dur else null
                }
            }
            val totalTimedOut = list.filter { (it.outputTokens ?: 0) > 0 && (it.durationMs ?: 0L) > 0L }
                .sumOf { (it.outputTokens ?: 0).toLong() }
            val totalTimedMs = list.filter { (it.outputTokens ?: 0) > 0 && (it.durationMs ?: 0L) > 0L }
                .sumOf { it.durationMs ?: 0L }
            val avgTpsRaw = when {
                totalTimedOut > 0L && totalTimedMs > 0L -> totalTimedOut * 1000.0 / totalTimedMs
                callTpsList.isNotEmpty() -> callTpsList.average()
                else -> 0.0
            }
            val peakTpsRaw = callTpsList.maxOrNull() ?: 0.0
            ModelAuditStat(
                model = model,
                calls = list.size,
                avgLatencyMs = if (durs.isEmpty()) 0L else durs.sum() / durs.size,
                maxLatencyMs = durs.maxOrNull() ?: 0L,
                totalInputTokens = list.sumOf { (it.inputTokens ?: 0).toLong() },
                totalOutputTokens = totalOut,
                avgTps = kotlin.math.round(avgTpsRaw * 10.0) / 10.0,
                peakTps = kotlin.math.round(peakTpsRaw * 10.0) / 10.0,
            )
        }.sortedByDescending { it.calls }

        val peakPss = maxOf(
            latestRes?.totalPssMb ?: 0.0,
            resEvents.maxOfOrNull { it.metrics["pss_mb"] ?: 0.0 } ?: 0.0,
        )
        val peakJava = maxOf(
            latestRes?.javaHeapUsedMb ?: 0.0,
            resEvents.maxOfOrNull { it.metrics["java_heap_mb"] ?: 0.0 } ?: 0.0,
        )

        val alerts = mutableListOf<String>()
        if (peakPss >= HIGH_PSS_MB) {
            alerts += "内存偏高：峰值 PSS ${"%.1f".format(peakPss)} MB (阈值 ${HIGH_PSS_MB.toInt()} MB)"
        }
        if (latestRes != null && latestRes.totalFrames >= 60 && latestRes.jankPct >= HIGH_JANK_PCT) {
            alerts += "界面掉帧偏高：JankStats 掉帧率 ${"%.1f".format(latestRes.jankPct)}% (最长帧 ${"%.1f".format(latestRes.maxFrameMs)} ms)"
        }
        if (latestRes != null && latestRes.thermalStatus in setOf("severe", "critical", "emergency", "shutdown")) {
            alerts += "设备温控告警：当前热状态 ${latestRes.thermalStatus}，可能触发系统降频"
        }
        modelStats.filter { it.maxLatencyMs >= SLOW_LLM_MS }.forEach { m ->
            alerts += "模型慢响应：${m.model} 最慢 ${m.maxLatencyMs / 1000}s (均 ${m.avgLatencyMs / 1000}s)"
        }
        toolStats.filter { it.failures >= 2 }.forEach { t ->
            alerts += "工具高频失败：${t.tool} 失败 ${t.failures}/${t.calls} 次"
        }
        val failedTasks = ops.count { it.opName == "task.end" && it.status != "ok" }
        if (failedTasks > 0) {
            alerts += "近期任务异常结束：$failedTasks 次"
        }
        val failedDesk = ops.count { it.opName == "desk.reply" && it.status != "ok" }
        if (failedDesk > 0) {
            alerts += "前台聊天回话失败：$failedDesk 次"
        }

        val stepEvents = ops.filter { it.opName == "step.timing" }
        val stepTiming = if (stepEvents.isEmpty()) null else {
            val n = stepEvents.size
            val perceives = stepEvents.map { (it.metrics["perceive_ms"] ?: 0.0).toLong() }
            val llms = stepEvents.map { (it.metrics["llm_ms"] ?: 0.0).toLong() }
            val acts = stepEvents.map { (it.metrics["act_ms"] ?: 0.0).toLong() }
            val waits = stepEvents.map { (it.metrics["wait_ms"] ?: 0.0).toLong() }
            val totals = stepEvents.map {
                (it.metrics["total_ms"] ?: ((it.metrics["perceive_ms"] ?: 0.0) + (it.metrics["llm_ms"] ?: 0.0) + (it.metrics["act_ms"] ?: 0.0) + (it.metrics["wait_ms"] ?: 0.0))).toLong()
            }.sorted()
            val p95Idx = ((totals.size - 1) * 0.95).toInt().coerceIn(0, totals.lastIndex)
            val visionCount = stepEvents.count { (it.metrics["vision"] ?: 0.0) >= 0.5 }
            StepTimingStat(
                steps = n,
                avgPerceiveMs = perceives.sum() / n,
                avgLlmMs = llms.sum() / n,
                avgActMs = acts.sum() / n,
                avgWaitMs = waits.sum() / n,
                p95TotalMs = totals[p95Idx],
                visionSteps = visionCount,
            )
        }

        return AuditSummary(
            generatedAtMs = nowMs,
            totalOps = ops.size,
            totalAlerts = alerts.size,
            toolStats = toolStats.take(20),
            modelStats = modelStats.take(10),
            peakPssMb = peakPss,
            peakJavaHeapMb = peakJava,
            alerts = alerts,
            latestResource = latestRes,
            stepTiming = stepTiming,
        )
    }

    fun formatReport(summary: AuditSummary): String = buildString {
        appendLine("=== Aura 运行与资源行为审计报告 ===")
        summary.latestResource?.let { r ->
            appendLine("内存: Java ${"%.1f".format(r.javaHeapUsedMb)}/${"%.0f".format(r.javaHeapMaxMb)} MB | Native ${"%.1f".format(r.nativeHeapMb)} MB | PSS ${"%.1f".format(r.totalPssMb)} MB (峰值 ${"%.1f".format(summary.peakPssMb)} MB)")
            appendLine("线程与网络: 线程 ${r.threadCount} | 累计收 ${r.rxKb} KB / 发 ${r.txKb} KB")
            appendLine("流畅度(JankStats): 总帧 ${r.totalFrames} | 掉帧 ${r.jankFrames} (${"%.1f".format(r.jankPct)}%) | 最长帧 ${"%.1f".format(r.maxFrameMs)} ms | 虚拟屏帧率 ${"%.1f".format(r.displayFps)} fps")
            appendLine("设备状态: 电量 ${if (r.batteryPct >= 0) "${r.batteryPct}%" else "未知"}${if (r.charging) "(充电中)" else ""} | 温控 ${r.thermalStatus} | 亮屏=${r.screenInteractive} | 活跃任务=${r.activeTasks} | 虚拟屏=${r.activeVirtualDisplays}")
        }
        appendLine("统计操作总数: ${summary.totalOps} | 告警数: ${summary.totalAlerts}")
        summary.stepTiming?.let { st ->
            appendLine("\n[单步四阶段耗时拆解 (${st.steps} 步)]")
            appendLine("- 感知均 ${st.avgPerceiveMs}ms | 模型均 ${st.avgLlmMs}ms | 动作均 ${st.avgActMs}ms | 等待均 ${st.avgWaitMs}ms | 总计 P95 ${st.p95TotalMs}ms | 视觉步 ${st.visionSteps}/${st.steps}")
        }
        if (summary.alerts.isNotEmpty()) {
            appendLine("\n[异常告警]")
            summary.alerts.forEach { appendLine("- $it") }
        }
        if (summary.modelStats.isNotEmpty()) {
            appendLine("\n[模型调用统计]")
            summary.modelStats.forEach { m ->
                appendLine("- ${m.model}: ${m.calls} 次 | 均 ${m.avgLatencyMs}ms / 最慢 ${m.maxLatencyMs}ms | TPS 均 ${"%.1f".format(m.avgTps)} / 峰 ${"%.1f".format(m.peakTps)} tok/s | in=${m.totalInputTokens} out=${m.totalOutputTokens}")
            }
        }
        if (summary.toolStats.isNotEmpty()) {
            appendLine("\n[工具操作统计 Top]")
            summary.toolStats.take(10).forEach { t ->
                appendLine("- ${t.tool}: ${t.calls} 次 (失败 ${t.failures}) | 均 ${t.avgDurationMs}ms / 最慢 ${t.maxDurationMs}ms")
            }
        }
    }
}
