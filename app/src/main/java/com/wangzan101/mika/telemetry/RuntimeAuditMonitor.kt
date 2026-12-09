package com.wangzan101.mika.telemetry

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.TrafficStats
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.view.Window
import androidx.metrics.performance.JankStats
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.telemetry.AuditAnalyzer
import com.wangzan101.mika.core.telemetry.AuditEvent
import com.wangzan101.mika.core.telemetry.AuditJsonlStore
import com.wangzan101.mika.core.telemetry.AuditSummary
import com.wangzan101.mika.core.telemetry.ResourceSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * 无侵入本地运行与资源监控引擎：
 * - 集成开源 AndroidX JankStats 监控真实 UI 渲染掉帧；
 * - 旁路订阅全部 RunEvent（模型调用、工具执行、状态变更、任务起止）写入滚动 NDJSON (`files/monitor/audit.jsonl`)；
 * - 低频后台采样进程内存 (Java/Native/PSS)、线程、网络流量、电量温控与虚拟屏状态；
 * - 自动释放内置审计监控脚本至 `files/monitor/mika_audit_monitor.py`，不干扰任何现有业务工作流。
 */
class RuntimeAuditMonitor(
    context: Context,
    private val scope: CoroutineScope,
    private val activeTasksProvider: () -> Int = { 0 },
    private val activeDisplaysProvider: () -> Int = { 0 },
) {
    private val appContext = context.applicationContext
    private val monitorDir = File(appContext.filesDir, "monitor")
    val store = AuditJsonlStore(monitorDir)
    val scriptFile: File get() = File(monitorDir, SCRIPT_NAME)

    private val totalFrames = AtomicLong(0L)
    private val jankFrames = AtomicLong(0L)
    @Volatile private var maxFrameNs = 0L

    private val ringLock = Any()
    private val ring = ArrayDeque<AuditEvent>(RING_CAPACITY)
    private data class PendingStepLlm(val llmMs: Long, val model: String?, val repliedAtMs: Long)
    private val pendingSteps = java.util.concurrent.ConcurrentHashMap<String, PendingStepLlm>()

    private val _events = MutableStateFlow<List<AuditEvent>>(emptyList())
    val events: StateFlow<List<AuditEvent>> = _events.asStateFlow()

    private val _resource = MutableStateFlow(ResourceSnapshot())
    val resource: StateFlow<ResourceSnapshot> = _resource.asStateFlow()

    private val _summary = MutableStateFlow(AuditAnalyzer.analyze(emptyList(), null))
    val summary: StateFlow<AuditSummary> = _summary.asStateFlow()

    private val prettyJson = Json { prettyPrint = true; encodeDefaults = true }

    init {
        scope.launch(Dispatchers.IO) {
            extractBundledScript()
            val recent = store.readRecent(RING_CAPACITY)
            synchronized(ringLock) {
                ring.clear()
                recent.forEach { ring.addLast(it) }
            }
            _events.value = recent
            sampleResources(persist = true)
            startBackgroundSampler()
        }
    }

    /** 将官方开源 AndroidX JankStats 旁路挂载到 Activity 窗口，零主线程阻塞。 */
    fun attachJankStats(window: Window): JankStats? = runCatching {
        JankStats.createAndTrack(window) { frameData ->
            totalFrames.incrementAndGet()
            if (frameData.isJank) jankFrames.incrementAndGet()
            val dur = frameData.frameDurationUiNanos
            if (dur > maxFrameNs) maxFrameNs = dur
        }
    }.getOrNull()

    /** 旁路记录任务全链路操作事件（永不抛异常，不阻塞调用方）。 */
    fun recordRunEvent(runId: String, e: RunEvent, appPackage: String? = null) {
        val audit = when (e) {
            is RunEvent.TaskStarted -> AuditEvent(
                tsMs = e.atMs,
                kind = "op",
                opName = "task.start",
                status = "ok",
                runId = runId,
                model = e.model,
                appPackage = appPackage,
                detail = e.goal.take(80),
            )
            is RunEvent.ModelReply -> {
                pendingSteps["$runId:${e.step}"] = PendingStepLlm(e.latencyMs, e.model, e.repliedAtMs ?: e.atMs)
                val outTok = e.outputTokens ?: 0
                val tpsMetrics = if (outTok > 0 && e.latencyMs > 0L) {
                    mapOf("tps" to round1(outTok * 1000.0 / e.latencyMs))
                } else emptyMap()
                AuditEvent(
                    tsMs = e.atMs,
                    kind = "op",
                    opName = "gen_ai.chat",
                    status = if (e.latencyMs >= AuditAnalyzer.SLOW_LLM_MS) "warn" else "ok",
                    runId = runId,
                    durationMs = e.latencyMs,
                    inputTokens = e.inputTokens,
                    outputTokens = e.outputTokens,
                    cachedTokens = e.cachedTokens,
                    model = e.model,
                    appPackage = appPackage,
                    detail = e.tool?.let { "tool=$it" } ?: "reply",
                    metrics = tpsMetrics,
                )
            }
            is RunEvent.ToolResult -> {
                val failed = e.resultJson.contains("\"ok\":false")
                val pending = pendingSteps.remove("$runId:${e.step}")
                val t = e.timing
                val waitMs = (e.waitMs.coerceAtLeast(0L) + (t?.settleMs ?: 0L).coerceAtLeast(0L))
                val isPerceiveTool = e.tool in PERCEIVE_TOOLS
                val measuredPerceive = ((t?.readMs ?: 0L) + (t?.shotMs ?: 0L)).coerceAtLeast(0L)
                val rawNonWait = (e.durationMs - waitMs).coerceAtLeast(0L)
                val perceiveMs = when {
                    measuredPerceive > 0L -> measuredPerceive
                    isPerceiveTool -> rawNonWait
                    e.resultJson.contains("\"screen\":") -> (rawNonWait / 4L).coerceAtMost(220L)
                    else -> 0L
                }
                val actMs = when {
                    isPerceiveTool -> 0L
                    (t?.gestureMs ?: 0L) > 0L -> t!!.gestureMs!!
                    else -> (rawNonWait - perceiveMs).coerceAtLeast(0L)
                }
                val llmMs = pending?.llmMs ?: 0L
                recordStepTiming(
                    runId = runId,
                    step = e.step,
                    perceiveMs = perceiveMs,
                    llmMs = llmMs,
                    actMs = actMs,
                    waitMs = waitMs,
                    usedVision = e.screenshotId != null,
                    model = pending?.model,
                    status = if (failed) "error" else "ok",
                    detail = "tool=${e.tool}",
                )
                AuditEvent(
                    tsMs = e.atMs,
                    kind = "op",
                    opName = "execute_tool:${e.tool}",
                    status = if (failed) "error" else if (e.durationMs >= AuditAnalyzer.SLOW_TOOL_MS) "warn" else "ok",
                    runId = runId,
                    durationMs = e.durationMs,
                    appPackage = appPackage,
                    detail = buildString {
                        if (e.waitMs > 0) append("wait=${e.waitMs}ms ")
                        if (e.changed != null) append("changed=${e.changed}")
                    }.trim().ifEmpty { null },
                )
            }
            is RunEvent.State -> {
                if (e.name !in WATCHED_STATES) return
                AuditEvent(
                    tsMs = e.atMs,
                    kind = "op",
                    opName = "state:${e.name}",
                    status = if (e.name.contains("fallback") || e.name.contains("truncated") || e.name == "model_wait_timeout" || e.name == "model_wait_failed") "warn" else "ok",
                    runId = runId,
                    appPackage = appPackage,
                    detail = e.detail.take(120),
                )
            }
            is RunEvent.TaskEnded -> {
                pendingSteps.keys.removeIf { it.startsWith("$runId:") }
                AuditEvent(
                    tsMs = e.atMs,
                    kind = "op",
                    opName = "task.end",
                    status = if (e.outcome == "succeeded") "ok" else "error",
                    runId = runId,
                    appPackage = appPackage,
                    detail = "${e.outcome}${e.kind?.let { "($it)" }.orEmpty()}: ${e.answerOrReason.take(120)}",
                )
            }
            else -> return
        }
        record(audit)
    }

    /** 旁路记录单步四阶段耗时埋点（感知 / 模型 / 动作 / 等待），写入本地审计日志供瓶颈分析。 */
    fun recordStepTiming(
        runId: String,
        step: Int,
        perceiveMs: Long,
        llmMs: Long,
        actMs: Long,
        waitMs: Long,
        usedVision: Boolean = false,
        model: String? = null,
        status: String = "ok",
        detail: String? = null,
    ) {
        val total = (perceiveMs + llmMs + actMs + waitMs).coerceAtLeast(0L)
        record(
            AuditEvent(
                tsMs = System.currentTimeMillis(),
                kind = "op",
                opName = "step.timing",
                status = status,
                runId = runId,
                durationMs = total,
                model = model?.takeIf { it.isNotBlank() },
                detail = buildString {
                    append("step=$step")
                    if (!detail.isNullOrBlank()) append(" $detail")
                    if (usedVision) append(" vision=1")
                },
                metrics = mapOf(
                    "perceive_ms" to perceiveMs.coerceAtLeast(0L).toDouble(),
                    "llm_ms" to llmMs.coerceAtLeast(0L).toDouble(),
                    "act_ms" to actMs.coerceAtLeast(0L).toDouble(),
                    "wait_ms" to waitMs.coerceAtLeast(0L).toDouble(),
                    "total_ms" to total.toDouble(),
                    "vision" to if (usedVision) 1.0 else 0.0,
                ),
            ),
        )
    }

    /** 旁路记录前台聊天回话（含实际命中的模型名、延迟、输出 Token/TPS 与失败原因，不阻塞主链路）。 */
    fun recordDeskCall(
        runId: String,
        model: String?,
        durationMs: Long,
        ok: Boolean,
        detail: String? = null,
        outputTokens: Int? = null,
        tps: Double? = null,
    ) {
        val tpsMap = tps?.takeIf { it > 0.0 }?.let { mapOf("tps" to round1(it)) } ?: emptyMap()
        record(
            AuditEvent(
                tsMs = System.currentTimeMillis(),
                kind = "op",
                opName = "desk.reply",
                status = if (ok) {
                    if (durationMs >= AuditAnalyzer.SLOW_LLM_MS) "warn" else "ok"
                } else "error",
                runId = runId,
                durationMs = durationMs,
                outputTokens = outputTokens,
                model = model?.takeIf { it.isNotBlank() },
                detail = detail?.take(160),
                metrics = tpsMap,
            ),
        )
    }

    /** 立即采样一次当前进程资源与 UI 帧指标并刷新汇总报告。 */
    fun sampleNow() {
        scope.launch(Dispatchers.IO) { sampleResources(persist = true) }
    }

    /** 清空本地审计日志并重置帧统计。 */
    fun clearLogs() {
        scope.launch(Dispatchers.IO) {
            store.clear()
            totalFrames.set(0L)
            jankFrames.set(0L)
            maxFrameNs = 0L
            synchronized(ringLock) { ring.clear() }
            _events.value = emptyList()
            sampleResources(persist = false)
        }
    }

    fun reportText(): String = AuditAnalyzer.formatReport(_summary.value)

    fun reportJson(): String = prettyJson.encodeToString(_summary.value)

    private fun record(event: AuditEvent) {
        scope.launch(Dispatchers.IO) {
            store.append(event)
            val snap = synchronized(ringLock) {
                if (ring.size >= RING_CAPACITY) ring.removeFirst()
                ring.addLast(event)
                ring.toList()
            }
            _events.value = snap
            _summary.value = AuditAnalyzer.analyze(snap, _resource.value)
        }
    }

    private suspend fun startBackgroundSampler() {
        while (scope.isActive) {
            val active = runCatching { activeTasksProvider() }.getOrDefault(0)
            delay(if (active > 0) ACTIVE_SAMPLE_INTERVAL_MS else IDLE_SAMPLE_INTERVAL_MS)
            sampleResources(persist = active > 0)
        }
    }

    private fun sampleResources(persist: Boolean) {
        val snap = runCatching { collectResourceSnapshot() }.getOrNull() ?: return
        _resource.value = snap
        val currentList = synchronized(ringLock) { ring.toList() }
        if (persist) {
            val resEvent = AuditEvent(
                tsMs = snap.sampledAtMs,
                kind = "res",
                opName = "resource.sample",
                status = if (snap.totalPssMb >= AuditAnalyzer.HIGH_PSS_MB || (snap.totalFrames >= 60 && snap.jankPct >= AuditAnalyzer.HIGH_JANK_PCT)) "warn" else "ok",
                metrics = mapOf(
                    "java_heap_mb" to round1(snap.javaHeapUsedMb),
                    "native_heap_mb" to round1(snap.nativeHeapMb),
                    "pss_mb" to round1(snap.totalPssMb),
                    "threads" to snap.threadCount.toDouble(),
                    "rx_kb" to snap.rxKb.toDouble(),
                    "tx_kb" to snap.txKb.toDouble(),
                    "jank_pct" to round1(snap.jankPct),
                    "display_fps" to round1(snap.displayFps),
                    "active_tasks" to snap.activeTasks.toDouble(),
                    "virtual_displays" to snap.activeVirtualDisplays.toDouble(),
                ),
            )
            store.append(resEvent)
            val updated = synchronized(ringLock) {
                if (ring.size >= RING_CAPACITY) ring.removeFirst()
                ring.addLast(resEvent)
                ring.toList()
            }
            _events.value = updated
            _summary.value = AuditAnalyzer.analyze(updated, snap)
        } else {
            _summary.value = AuditAnalyzer.analyze(currentList, snap)
        }
    }

    private fun collectResourceSnapshot(): ResourceSnapshot {
        val rt = Runtime.getRuntime()
        val javaUsedMb = (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0)
        val javaMaxMb = rt.maxMemory() / (1024.0 * 1024.0)
        val nativeMb = Debug.getNativeHeapAllocatedSize() / (1024.0 * 1024.0)
        val memInfo = Debug.MemoryInfo()
        Debug.getMemoryInfo(memInfo)
        val pssMb = memInfo.totalPss / 1024.0

        val uid = Process.myUid()
        val rx = TrafficStats.getUidRxBytes(uid).coerceAtLeast(0L) / 1024L
        val tx = TrafficStats.getUidTxBytes(uid).coerceAtLeast(0L) / 1024L

        val batteryIntent = runCatching {
            appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL

        val pm = appContext.getSystemService(PowerManager::class.java)
        val interactive = pm?.isInteractive ?: true
        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            when (pm?.currentThermalStatus) {
                PowerManager.THERMAL_STATUS_NONE -> "none"
                PowerManager.THERMAL_STATUS_LIGHT -> "light"
                PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
                PowerManager.THERMAL_STATUS_SEVERE -> "severe"
                PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
                PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
                PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
                else -> "unknown"
            }
        } else "unsupported"

        val activeDisplays = runCatching { activeDisplaysProvider() }.getOrDefault(0)
        val liveFps = if (activeDisplays > 0) com.wangzan101.mika.cap.phone.display.AgentDisplay.activeDisplayFps else 0.0

        return ResourceSnapshot(
            sampledAtMs = System.currentTimeMillis(),
            javaHeapUsedMb = javaUsedMb,
            javaHeapMaxMb = javaMaxMb,
            nativeHeapMb = nativeMb,
            totalPssMb = pssMb,
            threadCount = Thread.activeCount(),
            rxKb = rx,
            txKb = tx,
            batteryPct = pct,
            charging = charging,
            thermalStatus = thermal,
            screenInteractive = interactive,
            activeTasks = runCatching { activeTasksProvider() }.getOrDefault(0),
            activeVirtualDisplays = activeDisplays,
            totalFrames = totalFrames.get(),
            jankFrames = jankFrames.get(),
            maxFrameMs = maxFrameNs / 1_000_000.0,
            displayFps = liveFps,
        )
    }

    private fun extractBundledScript() {
        runCatching {
            monitorDir.mkdirs()
            appContext.assets.open(ASSET_SCRIPT_PATH).use { input ->
                scriptFile.outputStream().use { out -> input.copyTo(out) }
            }
            scriptFile.setReadable(true, false)
        }
    }

    private fun round1(v: Double): Double = kotlin.math.round(v * 10.0) / 10.0

    companion object {
        const val SCRIPT_NAME = "mika_audit_monitor.py"
        const val ASSET_SCRIPT_PATH = "monitor/$SCRIPT_NAME"
        private const val RING_CAPACITY = 200
        private const val ACTIVE_SAMPLE_INTERVAL_MS = 10_000L
        private const val IDLE_SAMPLE_INTERVAL_MS = 30_000L
        private val WATCHED_STATES = setOf(
            "vision_fallback", "screen_switch", "self_heal", "shizuku_reconnect",
            "model_switch", "truncated_call", "tool_call_as_text",
            "tool_result_in_history", "model_wait_started", "model_first_progress", "model_wait_completed",
            "model_wait_redirected", "model_wait_timeout", "model_wait_failed", "steer_received",
        )
        private val PERCEIVE_TOOLS = setOf(
            "observe", "list_elements", "read_screen", "diagnose", "view_past_screens",
        )
    }
}
