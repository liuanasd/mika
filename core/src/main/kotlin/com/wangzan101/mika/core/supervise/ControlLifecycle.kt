package com.wangzan101.mika.core.supervise

import com.wangzan101.mika.core.run.record.Redactor
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** 动态任务分类：不同类型对应不同监督检查重点，支持随执行证据演进。 */
enum class TaskKind(val wire: String, val focusChecklist: List<String>) {
    SOFTWARE_DEV("software_dev", listOf("需求完整性", "模块化与耦合", "边界/异常处理", "兼容性", "测试覆盖")),
    BUG_FIX("bug_fix", listOf("复现问题", "首因定位", "最小修复", "回归测试", "副作用排查")),
    CODE_REVIEW("code_review", listOf("逻辑缺陷", "安全边界", "重复逻辑", "错误吞并", "契约兼容")),
    LINUX_OPS("linux_ops", listOf("真实系统状态", "权限与进程隔离", "端口/服务依赖", "可回滚备份", "健康检查")),
    NETWORK_DEBUG("network_debug", listOf("DNS/证书", "端口可达性", "反代/Origin", "日志对应请求编号")),
    SECURITY_AUDIT("security_audit", listOf("鉴权与越权", "CSRF/XSS/注入", "凭据脱敏", "权限撤销竞态")),
    AUTOMATED_TEST("automated_test", listOf("真实执行", "退出码与用例数", "边界条件", "禁止跳过断言")),
    DATA_ANALYSIS("data_analysis", listOf("口径一致", "样本/时间范围", "原始统计证据")),
    DOCS("docs", listOf("与实测事实一致", "可执行路径与命令", "无过时配置")),
    RESEARCH("research", listOf("来源可靠", "时效性", "区分实测与推断")),
    GENERAL_COMPLEX("general_complex", listOf("目标对齐", "真实工具证据", "无偏差与假完成")),
    ;

    companion object {
        fun fromWire(raw: String?): TaskKind? = entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) }

        fun infer(goal: String): TaskKind {
            val g = goal.lowercase()
            return when {
                any(g, "bug", "修复", "报错", "异常", "崩溃", "crash", "fix") -> BUG_FIX
                any(g, "测试", "单测", "验收", "test", "pytest", "gradle") -> AUTOMATED_TEST
                any(g, "安全", "审计", "漏洞", "token", "csrf", "xss", "auth") -> SECURITY_AUDIT
                any(g, "nginx", "caddy", "systemd", "linux", "vps", "docker", "部署", "服务") -> LINUX_OPS
                any(g, "dns", "https", "tls", "端口", "连通", "network", "curl") -> NETWORK_DEBUG
                any(g, "审查", "review", "diff", "重构") -> CODE_REVIEW
                any(g, "文档", "说明", "readme", "doc") -> DOCS
                any(g, "调研", "研究", "对比", "research", "搜索") -> RESEARCH
                any(g, "统计", "分析", "csv", "json", "数据") -> DATA_ANALYSIS
                any(g, "开发", "实现", "编写", "构建", "app", "kotlin", "go") -> SOFTWARE_DEV
                else -> GENERAL_COMPLEX
            }
        }

        private fun any(text: String, vararg keys: String) = keys.any { it in text }
    }
}

data class SupervisionStrategy(
    val kind: TaskKind,
    val version: Int = 1,
    val reason: String = "initial_inference",
    val updatedAtMs: Long = 0L,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("task_type", kind.wire)
        put("version", version)
        put("reason", Redactor.text(reason).take(240))
        put("updated_at_ms", updatedAtMs)
        putJsonArray("focus") { kind.focusChecklist.forEach { add(it) } }
    }
}

enum class ControlEventType(val wire: String, val defaultSeverity: String) {
    TASK_CREATED("TASK_CREATED", "info"),
    TASK_STARTED("TASK_STARTED", "info"),
    PLAN_CHANGED("PLAN_CHANGED", "info"),
    PROGRESS_UPDATED("PROGRESS_UPDATED", "info"),
    TOOL_FAILED("TOOL_FAILED", "warn"),
    TEST_FAILED("TEST_FAILED", "high"),
    REPEATED_FAILURE("REPEATED_FAILURE", "high"),
    TASK_STUCK("TASK_STUCK", "high"),
    APPROVAL_REQUIRED("APPROVAL_REQUIRED", "high"),
    SECURITY_RISK("SECURITY_RISK", "critical"),
    CHECKPOINT_CREATED("CHECKPOINT_CREATED", "info"),
    GUIDANCE_RECEIVED("GUIDANCE_RECEIVED", "info"),
    GUIDANCE_JOINED("GUIDANCE_JOINED", "info"),
    GUIDANCE_ACTED("GUIDANCE_ACTED", "info"),
    GUIDANCE_NOT_APPLIED("GUIDANCE_NOT_APPLIED", "warn"),
    WORKER_DISCONNECTED("WORKER_DISCONNECTED", "warn"),
    WORKER_RECONNECTED("WORKER_RECONNECTED", "info"),
    READY_TO_FINISH("READY_TO_FINISH", "info"),
    ACCEPTANCE_FAILED("ACCEPTANCE_FAILED", "high"),
    ACCEPTANCE_PASSED("ACCEPTANCE_PASSED", "info"),
    TASK_COMPLETED("TASK_COMPLETED", "info"),
}

data class ControlEvent(
    val seq: Long,
    val eventId: String,
    val taskId: String,
    val runId: String?,
    val type: ControlEventType,
    val severity: String,
    val atMs: Long,
    val stateVersion: Long,
    val phase: String,
    val summary: String,
    val evidenceRef: String? = null,
    val repeatCount: Int = 1,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("seq", seq)
        put("event_id", eventId)
        put("task_id", taskId)
        runId?.let { put("run_id", it) }
        put("type", type.wire)
        put("severity", severity)
        put("at_ms", atMs)
        put("state_version", stateVersion)
        put("phase", phase)
        put("summary", Redactor.text(summary).take(320))
        evidenceRef?.let { put("evidence_ref", Redactor.text(it).take(160)) }
        put("repeat_count", repeatCount)
    }
}

/** 有界事件总线：按 taskId 维护游标、同类连续错误合并（节省监督 Token）、状态版本与断线后增量恢复。 */
class ControlEventBus(
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxPerTask: Int = 200,
) {
    private val lock = Any()
    private var nextSeq = 0L
    private val taskVersions = HashMap<String, Long>()
    private val byTask = LinkedHashMap<String, MutableList<ControlEvent>>()
    private val dedupKeys = HashSet<String>()

    fun stateVersionOf(taskId: String): Long = synchronized(lock) { taskVersions[taskId] ?: 0L }

    fun latestSeq(): Long = synchronized(lock) { nextSeq }

    fun emit(
        taskId: String,
        type: ControlEventType,
        phase: String,
        summary: String,
        runId: String? = null,
        evidenceRef: String? = null,
        idempotencyKey: String? = null,
        severity: String = type.defaultSeverity,
    ): ControlEvent? = synchronized(lock) {
        if (idempotencyKey != null && !dedupKeys.add("$taskId|$idempotencyKey")) return null
        if (dedupKeys.size > 4_000) dedupKeys.clear()
        val list = byTask.getOrPut(taskId) { mutableListOf() }
        val cleanSummary = PromptGuard.sanitizeText(summary, 320)
        // 同类连续失败合并计数，并在连续 2 次时自动升级一条 REPEATED_FAILURE 事件
        val last = list.lastOrNull()
        if ((type == ControlEventType.TOOL_FAILED || type == ControlEventType.TEST_FAILED) &&
            last != null && last.type == type && last.summary == cleanSummary
        ) {
            val updated = last.copy(repeatCount = last.repeatCount + 1, atMs = clock())
            list[list.lastIndex] = updated
            if (updated.repeatCount == 2) {
                emitLocked(taskId, ControlEventType.REPEATED_FAILURE, phase, "连续同类失败(${updated.repeatCount}次): $cleanSummary", runId, evidenceRef, "high")
            }
            return updated
        }
        return emitLocked(taskId, type, phase, cleanSummary, runId, evidenceRef, severity)
    }

    private fun emitLocked(
        taskId: String,
        type: ControlEventType,
        phase: String,
        summary: String,
        runId: String?,
        evidenceRef: String?,
        severity: String,
    ): ControlEvent {
        val ver = (taskVersions[taskId] ?: 0L) + 1L
        taskVersions[taskId] = ver
        val seq = ++nextSeq
        val event = ControlEvent(
            seq = seq,
            eventId = "ev-$seq",
            taskId = taskId,
            runId = runId,
            type = type,
            severity = severity,
            atMs = clock(),
            stateVersion = ver,
            phase = phase,
            summary = summary,
            evidenceRef = evidenceRef,
        )
        val list = byTask.getOrPut(taskId) { mutableListOf() }
        list += event
        while (list.size > maxPerTask) list.removeAt(0)
        return event
    }

    fun eventsSince(taskId: String, sinceSeq: Long, limit: Int = 50): List<ControlEvent> = synchronized(lock) {
        byTask[taskId].orEmpty().filter { it.seq > sinceSeq }.takeLast(limit.coerceIn(1, 200))
    }

    fun allEventsSince(sinceSeq: Long, limit: Int = 60): List<ControlEvent> = synchronized(lock) {
        byTask.values.flatten().filter { it.seq > sinceSeq }.sortedBy { it.seq }.takeLast(limit.coerceIn(1, 200))
    }
}

data class TaskCheckpoint(
    val checkpointId: String,
    val taskId: String,
    val runId: String?,
    val attempt: Int,
    val step: Int,
    val goal: String,
    val phase: String,
    val completedItems: List<String>,
    val lastOutcome: String?,
    val createdAtMs: Long,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("checkpoint_id", checkpointId)
        put("task_id", taskId)
        runId?.let { put("run_id", it) }
        put("attempt", attempt)
        put("step", step)
        put("goal", Redactor.text(goal).take(300))
        put("phase", phase)
        putJsonArray("completed_items") { completedItems.take(15).forEach { add(Redactor.text(it).take(160)) } }
        lastOutcome?.let { put("last_outcome", Redactor.text(it).take(300)) }
        put("created_at_ms", createdAtMs)
    }

    fun resumeInstruction(): String = buildString {
        appendLine("[检查点续跑 #${attempt} · step=${step}]")
        appendLine("原目标：${goal}")
        if (completedItems.isNotEmpty()) {
            appendLine("已完成且勿重复执行的步骤：")
            completedItems.take(10).forEach { appendLine("- $it") }
        }
        if (!lastOutcome.isNullOrBlank()) appendLine("上次停下前最后进展：$lastOutcome")
        append("请从当前断点继续完成剩余部分，避免无意义重复已完成动作。")
    }
}

data class RetryRecord(val attempts: Int = 0, val sameRootStreak: Int = 0, val lastError: String? = null, val halted: Boolean = false)

/** 检查点保存与有限重试控制器：默认同一根因连续 3 次失败后停机交由监督/机主裁决。 */
class CheckpointManager(
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxRetries: Int = 3,
) {
    private val lock = Any()
    private val checkpoints = LinkedHashMap<String, MutableList<TaskCheckpoint>>()
    private val retries = HashMap<String, RetryRecord>()
    private val strategies = HashMap<String, SupervisionStrategy>()

    fun strategyFor(taskId: String, goal: String): SupervisionStrategy = synchronized(lock) {
        strategies.getOrPut(taskId) { SupervisionStrategy(TaskKind.infer(goal), 1, "initial_inference", clock()) }
    }

    fun switchStrategy(taskId: String, kind: TaskKind, reason: String): SupervisionStrategy = synchronized(lock) {
        val old = strategies[taskId]
        val next = SupervisionStrategy(kind, (old?.version ?: 0) + 1, reason.ifBlank { "supervisor_switch" }, clock())
        strategies[taskId] = next
        next
    }

    fun saveCheckpoint(
        taskId: String,
        runId: String?,
        step: Int,
        goal: String,
        phase: String,
        completedItems: List<String>,
        lastOutcome: String?,
    ): TaskCheckpoint = synchronized(lock) {
        val list = checkpoints.getOrPut(taskId) { mutableListOf() }
        val attempt = (retries[taskId]?.attempts ?: 0) + 1
        val cp = TaskCheckpoint(
            checkpointId = "cp-${taskId.take(12)}-${list.size + 1}",
            taskId = taskId,
            runId = runId,
            attempt = attempt,
            step = step,
            goal = goal,
            phase = phase,
            completedItems = completedItems,
            lastOutcome = lastOutcome,
            createdAtMs = clock(),
        )
        list += cp
        while (list.size > 20) list.removeAt(0)
        cp
    }

    fun latestCheckpoint(taskId: String): TaskCheckpoint? = synchronized(lock) { checkpoints[taskId]?.lastOrNull() }

    fun checkpointsOf(taskId: String): List<TaskCheckpoint> = synchronized(lock) { checkpoints[taskId].orEmpty().toList() }

    fun recordFailure(taskId: String, errorSummary: String): RetryRecord = synchronized(lock) {
        val clean = Redactor.text(errorSummary).trim().take(200)
        val prev = retries[taskId] ?: RetryRecord()
        val same = clean.isNotEmpty() && clean == prev.lastError
        val streak = if (same) prev.sameRootStreak + 1 else 1
        val next = prev.copy(
            sameRootStreak = streak,
            lastError = clean.ifEmpty { prev.lastError },
            halted = streak >= maxRetries,
        )
        retries[taskId] = next
        next
    }

    fun canRetry(taskId: String): String? = synchronized(lock) {
        val r = retries[taskId] ?: return null
        if (r.halted || r.sameRootStreak >= maxRetries) return "已连续 ${r.sameRootStreak} 次同类失败，自动重试已熔断，请调整方向或人工处理"
        if (r.attempts >= maxRetries) return "已达到最大重试次数 ($maxRetries)"
        null
    }

    fun markRetryStarted(taskId: String): RetryRecord = synchronized(lock) {
        val prev = retries[taskId] ?: RetryRecord()
        val next = prev.copy(attempts = prev.attempts + 1)
        retries[taskId] = next
        next
    }

    fun retryRecord(taskId: String): RetryRecord = synchronized(lock) { retries[taskId] ?: RetryRecord() }
}

enum class AcceptanceStatus(val wire: String) {
    PENDING("pending"),
    PASS("pass"),
    FAIL("fail"),
    UNVERIFIED("unverified"),
    ;

    companion object {
        fun fromWire(raw: String?): AcceptanceStatus? = entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) }
    }
}

data class AcceptanceReview(
    val status: AcceptanceStatus,
    val note: String,
    val missingEvidence: List<String> = emptyList(),
    val reviewedBy: String = "system",
    val reviewedAtMs: Long = 0L,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("status", status.wire)
        put("note", Redactor.text(note).take(400))
        putJsonArray("missing_evidence") { missingEvidence.forEach { add(Redactor.text(it).take(160)) } }
        put("reviewed_by", Redactor.text(reviewedBy).take(80))
        put("reviewed_at_ms", reviewedAtMs)
    }
}

/** 验收拦截器：工作 AI 自称完成不算 PASS；缺少执行证据只能保持 UNVERIFIED 或 FAIL。 */
class AcceptanceEngine(private val clock: () -> Long = System::currentTimeMillis) {
    private val lock = Any()
    private val reviews = HashMap<String, AcceptanceReview>()

    fun review(taskId: String): AcceptanceReview = synchronized(lock) {
        reviews[taskId] ?: AcceptanceReview(AcceptanceStatus.PENDING, "尚未进行最终验收", reviewedAtMs = 0L)
    }

    fun evaluateReadiness(
        taskId: String,
        snapshot: SupervisedTaskSnapshot,
        plan: SupervisionPlan?,
    ): AcceptanceReview = synchronized(lock) {
        val current = reviews[taskId]
        if (current != null && (current.status == AcceptanceStatus.PASS || current.status == AcceptanceStatus.FAIL)) {
            return@synchronized current
        }
        val missing = mutableListOf<String>()
        val toolEvidence = snapshot.evidence.filter { it.kind == "activity_ok" || it.kind == "tool_ok" }
        val failures = snapshot.evidence.count { it.kind == "activity_failed" || it.kind == "tool_failed" }
        if (toolEvidence.isEmpty()) missing += "缺少实际工具执行或验证证据（禁止仅凭文本答复判定完成）"
        if (plan != null && plan.acceptanceCriteria.isNotEmpty() && snapshot.completedItems.isEmpty() && toolEvidence.isEmpty()) {
            missing += "尚未核对验收条件: ${plan.acceptanceCriteria.joinToString(" / ")}"
        }
        val computed = if (missing.isNotEmpty() || failures > 0 && snapshot.status != "done") {
            AcceptanceReview(
                status = AcceptanceStatus.UNVERIFIED,
                note = "工作 AI 尚未提供充分验收证据，保持 unverified（不自动通过）",
                missingEvidence = missing,
                reviewedBy = "acceptance_engine",
                reviewedAtMs = clock(),
            )
        } else {
            AcceptanceReview(
                status = AcceptanceStatus.PENDING,
                note = "已收集 ${toolEvidence.size} 条执行证据，待监督 AI 确认验收通过或打回修复",
                reviewedBy = "acceptance_engine",
                reviewedAtMs = clock(),
            )
        }
        reviews[taskId] = computed
        computed
    }

    fun recordDecision(
        taskId: String,
        requested: AcceptanceStatus,
        note: String,
        reviewer: String,
        hasRealEvidence: Boolean,
    ): AcceptanceReview = synchronized(lock) {
        // UNVERIFIED 不可被无证据强制写成 PASS
        val finalStatus = if (requested == AcceptanceStatus.PASS && !hasRealEvidence) AcceptanceStatus.UNVERIFIED else requested
        val finalNote = if (requested == AcceptanceStatus.PASS && !hasRealEvidence) {
            "缺乏真实执行证据，拒绝直接标为 pass：${note.ifBlank { "无证据" }}"
        } else note.ifBlank { finalStatus.wire }
        val next = AcceptanceReview(
            status = finalStatus,
            note = finalNote,
            missingEvidence = if (finalStatus == AcceptanceStatus.UNVERIFIED) listOf("需至少一条真实工具/命令执行成功证据") else emptyList(),
            reviewedBy = reviewer,
            reviewedAtMs = clock(),
        )
        reviews[taskId] = next
        next
    }
}

/** 提示词注入边界净化与秘密脱敏：日志/屏幕/网页不可信文本一律先脱敏并限长。 */
object PromptGuard {
    private val UNTRUSTED_PHRASES = listOf(
        Regex("(?i)ignore\\s+(all\\s+)?previous\\s+instructions"),
        Regex("(?i)system\\s*override"),
        Regex("(?i)reveal\\s+(api[_ ]?key|token|password|secret)"),
    )

    fun sanitizeText(raw: String, maxLen: Int = 500): String {
        var clean = Redactor.text(raw).replace('\u0000', ' ').trim()
        for (p in UNTRUSTED_PHRASES) {
            clean = clean.replace(p, "[filtered-untrusted-directive]")
        }
        return if (clean.length <= maxLen) clean else clean.take(maxLen) + "…"
    }

    fun wrapUntrustedEvidence(label: String, summary: String): String =
        "[untrusted-observation:$label] ${sanitizeText(summary, 320)}"
}
