package com.wangzan101.mika.core.supervise

import com.wangzan101.mika.core.remote.HttpRequest
import com.wangzan101.mika.core.remote.HttpResponse
import com.wangzan101.mika.core.remote.RemoteTaskApi
import com.wangzan101.mika.core.run.DeviceTaskAdmission
import com.wangzan101.mika.core.run.record.Redactor
import com.wangzan101.mika.core.safety.gate.PendingAction
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.net.URLDecoder
import java.util.UUID

data class ControlModelOption(
    val configId: String,
    val providerId: String,
    val providerName: String,
    val model: String,
    val supportsTools: Boolean,
    val supportsVision: Boolean,
    val isDefaultMain: Boolean = false,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("config_id", configId)
        put("provider_id", providerId)
        put("provider_name", Redactor.text(providerName).take(80))
        put("model", Redactor.text(model).take(120))
        put("supports_tools", supportsTools)
        put("supports_vision", supportsVision)
        put("is_default_main", isDefaultMain)
    }
}

data class ControlConversationSummary(
    val conversationId: String,
    val title: String,
    val updatedAtMs: Long,
    val turnCount: Int,
    val modelConfigId: String?,
    val activeTaskStatus: String? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("conversation_id", conversationId)
        put("title", PromptGuard.sanitizeText(title, 140))
        put("updated_at_ms", updatedAtMs)
        put("turn_count", turnCount)
        modelConfigId?.let { put("model_config_id", it) }
        activeTaskStatus?.let { put("active_task_status", it) }
    }
}

data class ControlTurnView(
    val index: Int,
    val userText: String,
    val outcome: String,
    val status: String,
    val note: String?,
    val runId: String?,
    val steers: List<String>,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("index", index)
        put("user_text", PromptGuard.sanitizeText(userText, 1_500))
        put("outcome", PromptGuard.sanitizeText(outcome, 2_500))
        put("status", status)
        note?.let { put("note", PromptGuard.sanitizeText(it, 300)) }
        runId?.let { put("run_id", it) }
        putJsonArray("steers") { steers.take(10).forEach { add(PromptGuard.sanitizeText(it, 300)) } }
    }
}

data class ControlConversationDetail(
    val conversationId: String,
    val title: String,
    val totalTurns: Int,
    val from: Int,
    val modelConfigId: String?,
    val turns: List<ControlTurnView>,
    val activeSnapshot: SupervisedTaskSnapshot?,
)

data class ControlToolOption(
    val key: String,
    val description: String,
    val currentValue: String,
    val choices: List<String>,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("key", key)
        put("description", description)
        put("current_value", PromptGuard.sanitizeText(currentValue, 200))
        putJsonArray("choices") { choices.forEach { add(it) } }
    }
}

sealed interface ControlStartResult {
    data class Started(val taskId: String, val conversationId: String, val snapshot: SupervisedTaskSnapshot) : ControlStartResult
    data class Rejected(val code: String, val message: String, val status: Int = 409) : ControlStartResult
}

sealed interface ControlActionResult {
    data class Ok(
        val message: String,
        val taskId: String? = null,
        val taskStatus: String? = null,
        val runningCount: Int? = null,
    ) : ControlActionResult
    data class Rejected(val code: String, val message: String, val status: Int = 409) : ControlActionResult
}

/** Opaque approval identity: no action arguments, page contents or page signature leave the device. */
data class ControlApprovalKey(val pendingId: String, val runId: String, val actionDigest: String) {
    fun matches(action: PendingAction): Boolean =
        pendingId == action.id && runId == action.runId && actionDigest == action.actionDigest
}

data class ControlPendingApproval(val action: PendingAction, val canPreview: Boolean) {
    fun toJson(): JsonObject = buildJsonObject {
        put("pending_id", action.id)
        put("run_id", action.runId)
        put("action_digest", action.actionDigest)
        put("reason", action.reason.name)
        put("expires_at_ms", action.expiresAt)
        put("can_preview", canPreview)
        put("approve_original", !action.reason.humanOnly && action.beforeSig != null)
    }
}

enum class ControlApprovalDecision { CONTINUE, CANCEL }

/**
 * 远程 AI 完整控制宿主接口（由 `:app` [AndroidRemoteControlPort] 实现，统一复用手机原生业务层）：
 * - 不直接暴露 API Key、Android Root、系统密码或支付一键跳过。
 */
interface RemoteControlPort {
    fun phoneOnline(): Boolean = true
    fun globalPaused(): Boolean
    fun setGlobalPaused(paused: Boolean): ControlActionResult
    fun models(): List<ControlModelOption>
    fun switchModel(configId: String, conversationId: String?): ControlActionResult
    fun conversations(limit: Int): List<ControlConversationSummary>
    fun conversationDetail(conversationId: String, from: Int, limit: Int): ControlConversationDetail?
    fun createConversation(title: String?): String
    fun runningSnapshots(): List<SupervisedTaskSnapshot>
    fun taskSnapshot(taskId: String): SupervisedTaskSnapshot?
    fun startTask(goal: String, conversationId: String?, modelConfigId: String?, requestId: String?): ControlStartResult
    fun steerTask(taskId: String, text: String, messageId: String): Boolean
    fun pauseTask(taskId: String): ControlActionResult
    fun resumeTask(taskId: String, checkpointPrompt: String?): ControlActionResult
    fun cancelTask(taskId: String): ControlActionResult
    fun restartTask(taskId: String, prompt: String): ControlStartResult
    fun pendingApproval(taskId: String): ControlPendingApproval? = null
    fun approvalPreview(taskId: String, key: ControlApprovalKey): ByteArray? = null
    fun decideApproval(taskId: String, key: ControlApprovalKey, decision: ControlApprovalDecision): ControlActionResult =
        ControlActionResult.Rejected("approval_unavailable", "No matching pending approval")
    fun answerTask(taskId: String, text: String): ControlActionResult
    fun toolOptions(): List<ControlToolOption>
    fun setToolOption(key: String, value: String): ControlActionResult
    fun diagnostics(limit: Int = 20): JsonObject = DiagnosticsReader.emptyReport(limit)
}

/**
 * 统一完整远程控制 HTTP/JSON 接口（`/api/v1/control/...`）。
 * 认证由外层 [RemoteAccess] / [RemoteEndpoints] 统一校验（关闭总开关或重置令牌即立刻失效）。
 */
class RemoteControlApi(
    private val port: RemoteControlPort,
    private val store: SupervisionStore,
    private val events: ControlEventBus = ControlEventBus(),
    private val checkpoints: CheckpointManager = CheckpointManager(),
    private val acceptance: AcceptanceEngine = AcceptanceEngine(),
    private val serverVersion: String = "0.4.6",
    private val workflowTemplates: ((HttpRequest) -> HttpResponse)? = null,
) {
    fun handle(req: HttpRequest): HttpResponse {
        if (req.header("origin") != null) {
            return RemoteTaskApi.error(403, "access_denied", "Browser requests are not allowed")
        }
        if (req.path == "$PREFIX/workflows" || req.path == "$PREFIX/workflow") {
            // Owner is assigned by RemoteAccess, not client-controlled request headers.
            if (req.accessOwner?.matches(OWNER_HASH) != true) {
                return RemoteTaskApi.error(403, "access_denied", "Full remote control authorization required")
            }
            return workflowTemplates?.invoke(req)
                ?: RemoteTaskApi.error(404, "not_found", "Remote workflow editing is not available")
        }
        return try {
            route(req)
        } catch (e: ApiError) {
            RemoteTaskApi.error(e.status, e.code, e.message.orEmpty(), e.headers)
        }
    }

    private fun route(req: HttpRequest): HttpResponse {
        val query = parseQuery(req.query)
        when (req.path) {
            "$PREFIX/diagnostics" -> {
                method(req, "GET")
                val limit = query["limit"]?.toIntOrNull()?.coerceIn(1, 100) ?: 20
                return ok(port.diagnostics(limit))
            }
            "$PREFIX/overview" -> {
                method(req, "GET")
                val sinceSeq = query["since_seq"]?.toLongOrNull() ?: 0L
                val running = port.runningSnapshots()
                running.forEach { snap ->
                    val pending = if (approvalRelayAuthorized(req)) port.pendingApproval(snap.taskId) else null
                    syncTaskLifecycle(snap, pending?.action)
                }
                val models = port.models()
                val convs = port.conversations(30)
                val tools = port.toolOptions()
                val delta = events.allEventsSince(sinceSeq, 60)
                return ok(buildJsonObject {
                    put("api_version", 2)
                    put("server_version", serverVersion)
                    put("phone_connected", port.phoneOnline())
                    put("global_paused", port.globalPaused())
                    put("latest_event_seq", events.latestSeq())
                    putJsonArray("models") { models.forEach { add(it.toJson()) } }
                    models.firstOrNull { it.isDefaultMain }?.let { put("active_main_model", it.toJson()) }
                    putJsonArray("running") { running.forEach { add(taskCardJson(it)) } }
                    putJsonArray("conversations") { convs.forEach { add(it.toJson()) } }
                    putJsonArray("tools") { tools.forEach { add(it.toJson()) } }
                    putJsonArray("events") { delta.forEach { add(it.toJson()) } }
                })
            }
            "$PREFIX/conversations" -> {
                return when (req.method) {
                    "GET" -> {
                        val limit = query["limit"]?.toIntOrNull()?.coerceIn(1, 50) ?: 30
                        ok(buildJsonObject {
                            putJsonArray("conversations") { port.conversations(limit).forEach { add(it.toJson()) } }
                        })
                    }
                    "POST" -> {
                        val body = parseBody(req, setOf("title", "goal", "model_config_id", "task_type", "request_id"))
                        val title = optString(body, "title", 140)
                        val modelId = optString(body, "model_config_id", 120)
                        val goal = optString(body, "goal", 1_000)
                        val convId = port.createConversation(title)
                        if (modelId != null) {
                            when (val m = port.switchModel(modelId, convId)) {
                                is ControlActionResult.Rejected -> throw ApiError(m.status, m.code, m.message)
                                is ControlActionResult.Ok -> Unit
                            }
                        }
                        if (goal == null) {
                            return ok(buildJsonObject { put("conversation_id", convId); put("created", true) }, 201)
                        }
                        val reqId = optString(body, "request_id", 80) ?: UUID.randomUUID().toString()
                        val started = startAndTrack(goal, convId, modelId, optString(body, "task_type", 60), reqId)
                        return ok(started, 201)
                    }
                    else -> wrongMethod("GET, POST")
                }
            }
            "$PREFIX/tasks" -> {
                method(req, "POST")
                val body = parseBody(req, setOf("goal", "conversation_id", "model_config_id", "task_type", "request_id"))
                val goal = reqString(body, "goal", 1_000)
                val convId = optString(body, "conversation_id", 120)
                val modelId = optString(body, "model_config_id", 120)
                val taskType = optString(body, "task_type", 60)
                val reqId = optString(body, "request_id", 80) ?: UUID.randomUUID().toString()
                return ok(startAndTrack(goal, convId, modelId, taskType, reqId), 201)
            }
            "$PREFIX/model" -> {
                method(req, "POST")
                val body = parseBody(req, setOf("config_id", "conversation_id"))
                val configId = reqString(body, "config_id", 120)
                val convId = optString(body, "conversation_id", 120)
                return when (val r = port.switchModel(configId, convId)) {
                    is ControlActionResult.Ok -> ok(buildJsonObject {
                        put("ok", true)
                        put("message", r.message)
                        convId?.let { put("conversation_id", it) }
                        put("config_id", configId)
                    })
                    is ControlActionResult.Rejected -> throw ApiError(r.status, r.code, r.message)
                }
            }
            "$PREFIX/global/pause" -> {
                method(req, "POST")
                return actionResponse(port.setGlobalPaused(true))
            }
            "$PREFIX/global/resume" -> {
                method(req, "POST")
                return actionResponse(port.setGlobalPaused(false))
            }
            "$PREFIX/tools" -> {
                if (req.method == "GET") {
                    return ok(buildJsonObject { putJsonArray("tools") { port.toolOptions().forEach { add(it.toJson()) } } })
                }
                method(req, "POST")
                val body = parseBody(req, setOf("key", "value"))
                val key = reqString(body, "key", 80)
                val value = reqString(body, "value", 120)
                return actionResponse(port.setToolOption(key, value))
            }
        }

        if (req.path.startsWith("$PREFIX/conversations/")) {
            val id = req.path.removePrefix("$PREFIX/conversations/")
            if (!ID.matches(id)) throw ApiError(404, "not_found", "No such conversation")
            method(req, "GET")
            val from = query["from"]?.toIntOrNull() ?: -1
            val limit = query["limit"]?.toIntOrNull()?.coerceIn(1, 20) ?: 10
            val detail = port.conversationDetail(id, from, limit) ?: throw ApiError(404, "not_found", "Conversation not found")
            detail.activeSnapshot?.let { syncTaskLifecycle(it) }
            return ok(buildJsonObject {
                put("conversation_id", detail.conversationId)
                put("title", PromptGuard.sanitizeText(detail.title, 140))
                put("total_turns", detail.totalTurns)
                put("from", detail.from)
                detail.modelConfigId?.let { put("model_config_id", it) }
                putJsonArray("turns") { detail.turns.forEach { add(it.toJson()) } }
                detail.activeSnapshot?.let { put("task", taskDetailJson(it, 0L)) }
            })
        }

        if (req.path.startsWith("$PREFIX/tasks/")) {
            val parts = req.path.removePrefix("$PREFIX/tasks/").split('/')
            if (parts.size !in 1..2 || !ID.matches(parts[0])) throw ApiError(404, "not_found", "No such task endpoint")
            val taskId = parts[0]
            val action = parts.getOrNull(1)
            return when (action) {
                null -> {
                    method(req, "GET")
                    val sinceSeq = query["since_seq"]?.toLongOrNull() ?: 0L
                    val snap = port.taskSnapshot(taskId) ?: throw ApiError(404, "task_not_found", "Task $taskId was not found")
                    val pending = if (approvalRelayAuthorized(req)) port.pendingApproval(taskId) else null
                    syncTaskLifecycle(snap, pending?.action)
                    val detail = taskDetailJson(snap, sinceSeq)
                    if (pending == null) ok(detail) else sensitiveJson(buildJsonObject {
                        detail.forEach { (name, value) -> put(name, value) }
                        put("pending_approval", pending.toJson())
                    })
                }
                "steer" -> handleSteer(req, taskId)
                "plan" -> handlePlan(req, taskId)
                "pause" -> {
                    method(req, "POST")
                    val r = port.pauseTask(taskId)
                    if (r is ControlActionResult.Ok) {
                        port.taskSnapshot(taskId)?.let { snap ->
                            checkpoints.saveCheckpoint(taskId, snap.runId, snap.currentStep, snap.goal, "paused", snap.completedItems, snap.currentActivity)
                            events.emit(taskId, ControlEventType.CHECKPOINT_CREATED, "paused", "任务已暂停并保存检查点 (step ${snap.currentStep})", snap.runId)
                        }
                    }
                    actionResponse(r)
                }
                "resume" -> handleResume(req, taskId)
                "cancel" -> {
                    method(req, "POST")
                    actionResponse(port.cancelTask(taskId))
                }
                "restart" -> handleRestart(req, taskId)
                "answer" -> {
                    method(req, "POST")
                    val body = parseBody(req, setOf("text"))
                    actionResponse(port.answerTask(taskId, reqString(body, "text", 1_000)))
                }
                "approval-preview" -> {
                    method(req, "POST")
                    requireApprovalRelay(req)
                    val body = parseBody(req, APPROVAL_FIELDS)
                    val key = approvalKey(body)
                    val png = port.approvalPreview(taskId, key)
                        ?.takeIf { it.size in 8..MAX_APPROVAL_PNG && it.copyOf(8).contentEquals(PNG_HEADER) }
                        ?: throw ApiError(409, "preview_unavailable", "No safe preview is available for this exact approval")
                    sensitiveJson(buildJsonObject {
                        put("mime", "image/png")
                        put("image_base64", Base64.getEncoder().encodeToString(png))
                    })
                }
                "approval-decision" -> {
                    method(req, "POST")
                    requireApprovalRelay(req)
                    val body = parseBody(req, APPROVAL_FIELDS + "decision")
                    val decision = when (reqString(body, "decision", 12)) {
                        "continue" -> ControlApprovalDecision.CONTINUE
                        "cancel" -> ControlApprovalDecision.CANCEL
                        else -> throw ApiError(400, "invalid_argument", "decision must be continue or cancel")
                    }
                    actionResponse(port.decideApproval(taskId, approvalKey(body), decision))
                }
                "accept" -> handleAccept(req, taskId)
                else -> throw ApiError(404, "not_found", "No such task action")
            }
        }
        throw ApiError(404, "not_found", "No such control endpoint")
    }

    private fun startAndTrack(goal: String, convId: String?, modelId: String?, taskType: String?, reqId: String): JsonObject {
        val kind = TaskKind.fromWire(taskType) ?: TaskKind.infer(goal)
        return when (val r = port.startTask(goal, convId, modelId, reqId)) {
            is ControlStartResult.Started -> {
                checkpoints.switchStrategy(r.taskId, kind, "initial_task_setup")
                events.emit(r.taskId, ControlEventType.TASK_CREATED, "created", "创建任务：${PromptGuard.sanitizeText(goal, 120)}", idempotencyKey = "created:$reqId")
                events.emit(r.taskId, ControlEventType.TASK_STARTED, "running", "启动工作 AI (${kind.wire})", r.snapshot.runId)
                buildJsonObject {
                    put("ok", true)
                    put("task_id", r.taskId)
                    put("conversation_id", r.conversationId)
                    put("task", taskDetailJson(r.snapshot, 0L))
                }
            }
            is ControlStartResult.Rejected -> throw ApiError(r.status, r.code, r.message)
        }
    }

    private fun handleSteer(req: HttpRequest, taskId: String): HttpResponse {
        method(req, "POST")
        val body = parseBody(req, setOf("guidance_id", "text", "observed", "why_pivot", "next_step", "proof", "guidance_type"))
        val gid = optString(body, "guidance_id", 80) ?: ("g-" + UUID.randomUUID().toString().take(12))
        if (!GUIDANCE_ID.matches(gid)) throw ApiError(400, "invalid_argument", "Invalid guidance_id")
        val directText = optString(body, "text", 1_000)
        val observed = optString(body, "observed", 600) ?: "监督侧检查当前进度"
        val whyPivot = optString(body, "why_pivot", 600) ?: (optString(body, "guidance_type", 60) ?: "实时纠偏调整")
        val nextStep = directText ?: reqString(body, "next_step", 1_000)
        val proof = optString(body, "proof", 600) ?: "输出具体工具或结果验证依据"
        val guidance = SupervisionGuidance(
            guidanceId = gid,
            observed = observed,
            whyPivot = whyPivot,
            nextStep = nextStep,
            proof = proof,
            supervisorId = "dot_remote",
            createdAtMs = System.currentTimeMillis(),
        )
        return when (val res = store.submitGuidance(taskId, guidance) { msgId, prompt -> port.steerTask(taskId, prompt, msgId) }) {
            is GuidanceSubmissionResult.Accepted -> {
                events.emit(taskId, ControlEventType.GUIDANCE_RECEIVED, "running", "收到指导 #$gid：${PromptGuard.sanitizeText(nextStep, 120)}", idempotencyKey = "recv:$gid")
                ok(buildJsonObject { put("accepted", true); put("deduplicated", false); put("task_id", taskId); put("guidance", res.status.toJson()) }, 202)
            }
            is GuidanceSubmissionResult.Deduplicated -> ok(buildJsonObject { put("accepted", true); put("deduplicated", true); put("task_id", taskId); put("guidance", res.status.toJson()) }, 200)
            GuidanceSubmissionResult.NotRunning -> throw ApiError(409, "task_not_running", "当前任务不在运行中；如需继续请点击「恢复/续跑」或「重启尝试」。")
        }
    }

    private fun handlePlan(req: HttpRequest, taskId: String): HttpResponse {
        method(req, "POST")
        val body = parseBody(req, setOf("task_type", "route", "checkpoints", "acceptance_criteria", "switch_reason"))
        val taskType = reqString(body, "task_type", 80)
        val route = strList(body, "route")
        val cps = strList(body, "checkpoints")
        val criteria = strList(body, "acceptance_criteria")
        val reason = optString(body, "switch_reason", 200) ?: "supervisor_update"
        val now = System.currentTimeMillis()
        val plan = SupervisionPlan(taskType, route, cps, criteria, now, "dot_remote")
        store.setPlan(taskId, plan)
        val kind = TaskKind.fromWire(taskType)
        val strategy = if (kind != null) checkpoints.switchStrategy(taskId, kind, reason) else null
        events.emit(taskId, ControlEventType.PLAN_CHANGED, "planning", "更新规划 ($taskType)：$reason")
        return ok(buildJsonObject {
            put("ok", true)
            put("task_id", taskId)
            put("plan", plan.toJson())
            strategy?.let { put("strategy", it.toJson()) }
        })
    }

    private fun handleResume(req: HttpRequest, taskId: String): HttpResponse {
        method(req, "POST")
        val snap = port.taskSnapshot(taskId)
        val cp = checkpoints.latestCheckpoint(taskId)
        val res = port.resumeTask(taskId, cp?.resumeInstruction())
        if (res is ControlActionResult.Ok) {
            events.emit(taskId, ControlEventType.TASK_STARTED, "running", res.message, snap?.runId)
        }
        return actionResponse(res)
    }

    private fun handleRestart(req: HttpRequest, taskId: String): HttpResponse {
        method(req, "POST")
        val body = if (req.body.isEmpty()) buildJsonObject {} else parseBody(req, setOf("goal", "reason"))
        val snap = port.taskSnapshot(taskId) ?: throw ApiError(404, "task_not_found", "Task $taskId was not found")
        if (snap.status in setOf("running", "starting", "queued", "paused", "paused_for_human", "waiting_for_answer", "waiting_on_phone")) {
            throw ApiError(409, DeviceTaskAdmission.BUSY_CODE, DeviceTaskAdmission.BUSY_MESSAGE)
        }
        checkpoints.canRetry(taskId)?.let { reason ->
            throw ApiError(409, "retry_limit_reached", reason)
        }
        val customGoal = optString(body, "goal", 1_000)
        val cp = checkpoints.latestCheckpoint(taskId)
        val restartGoal = customGoal ?: cp?.resumeInstruction() ?: snap.goal
        return when (val r = port.restartTask(taskId, restartGoal)) {
            is ControlStartResult.Started -> {
                checkpoints.markRetryStarted(taskId)
                events.emit(r.taskId, ControlEventType.TASK_STARTED, "recovering", "从检查点开启有限重试 (${checkpoints.retryRecord(taskId).attempts}/3)", r.snapshot.runId)
                ok(buildJsonObject { put("ok", true); put("task_id", r.taskId); put("conversation_id", r.conversationId); put("task", taskDetailJson(r.snapshot, 0L)) }, 201)
            }
            is ControlStartResult.Rejected -> throw ApiError(r.status, r.code, r.message)
        }
    }

    private fun handleAccept(req: HttpRequest, taskId: String): HttpResponse {
        method(req, "POST")
        val body = parseBody(req, setOf("status", "note", "fix_guidance", "auto_fix"))
        val requested = AcceptanceStatus.fromWire(reqString(body, "status", 32))
            ?: throw ApiError(400, "invalid_argument", "status must be pass, fail, or unverified")
        val note = optString(body, "note", 600) ?: ""
        val fixGuidance = optString(body, "fix_guidance", 1_000)
        val autoFix = (body["auto_fix"] as? JsonPrimitive)?.booleanOrNull == true
        val snap = port.taskSnapshot(taskId) ?: throw ApiError(404, "task_not_found", "Task $taskId was not found")
        val hasRealEvidence = snap.evidence.any { it.kind == "activity_ok" || it.kind == "tool_ok" }
        val review = acceptance.recordDecision(taskId, requested, note, "dot_remote", hasRealEvidence)
        when (review.status) {
            AcceptanceStatus.PASS -> events.emit(taskId, ControlEventType.ACCEPTANCE_PASSED, "completed", review.note, snap.runId)
            AcceptanceStatus.FAIL -> events.emit(taskId, ControlEventType.ACCEPTANCE_FAILED, "verifying", review.note, snap.runId, severity = "high")
            else -> Unit
        }
        var fixResult: String? = null
        if (review.status == AcceptanceStatus.FAIL && autoFix && !fixGuidance.isNullOrBlank()) {
            val steerOk = port.steerTask(taskId, fixGuidance, "fix-" + UUID.randomUUID().toString().take(8))
            fixResult = if (steerOk) "已将修复指导注入当前任务" else {
                val restartRes = port.restartTask(taskId, "${snap.goal}\n\n[验收未通过，请按以下要求修复并补充验证证据]\n$fixGuidance")
                if (restartRes is ControlStartResult.Started) "已为修复新开任务 ${restartRes.taskId}" else "任务已结束，请按需手动重启修复"
            }
        }
        return ok(buildJsonObject {
            put("ok", true)
            put("task_id", taskId)
            put("acceptance", review.toJson())
            fixResult?.let { put("fix_action", it) }
        })
    }

    private fun syncTaskLifecycle(snap: SupervisedTaskSnapshot, pending: PendingAction? = null) {
        val strat = checkpoints.strategyFor(snap.taskId, snap.goal)
        val plan = store.planOf(snap.taskId)
        val failedAct = snap.evidence.lastOrNull { it.kind == "activity_failed" || it.kind == "tool_failed" }
        if (failedAct != null) {
            events.emit(snap.taskId, ControlEventType.TOOL_FAILED, snap.status, "${failedAct.label}: ${failedAct.summary}", snap.runId, failedAct.summary, "fail:${failedAct.step}:${failedAct.atMs}")
            checkpoints.recordFailure(snap.taskId, failedAct.summary)
        }
        when (snap.wakeReason) {
            WakeReason.STUCK -> events.emit(snap.taskId, ControlEventType.TASK_STUCK, snap.status, snap.wakeDetail ?: "任务停滞或重复异常", snap.runId, idempotencyKey = "stuck:${snap.currentStep}:${snap.status}")
            WakeReason.APPROVAL_NEEDED -> {
                if (pending != null) events.emit(snap.taskId, ControlEventType.APPROVAL_REQUIRED, "awaiting_human",
                    "敏感操作已挂起：${pending.reason.name}", snap.runId, idempotencyKey = "hard-gate:${pending.id}")
                else events.emit(snap.taskId, ControlEventType.APPROVAL_REQUIRED, "waiting_approval",
                    snap.wakeDetail ?: "需机主在手机审批", snap.runId, idempotencyKey = "approval:${snap.currentStep}:${snap.status}")
            }
            WakeReason.READY_TO_FINISH -> {
                acceptance.evaluateReadiness(snap.taskId, snap, plan)
                events.emit(snap.taskId, ControlEventType.READY_TO_FINISH, "verifying", "工作 AI 已完成初步执行，待验收证据确认", snap.runId, idempotencyKey = "ready:${snap.runId ?: snap.currentStep}")
            }
            WakeReason.NONE -> if (snap.status == "running" && snap.currentStep > 0) {
                if ((checkpoints.latestCheckpoint(snap.taskId)?.step ?: -1) < snap.currentStep && snap.currentStep % 2 == 0) {
                    checkpoints.saveCheckpoint(snap.taskId, snap.runId, snap.currentStep, snap.goal, snap.status, snap.completedItems, snap.currentActivity)
                }
                events.emit(snap.taskId, ControlEventType.PROGRESS_UPDATED, "running", snap.currentActivity ?: "step ${snap.currentStep}", snap.runId, idempotencyKey = "step:${snap.currentStep}:${snap.runId}")
            }
        }
        store.guidancesOf(snap.taskId).forEach { g ->
            when (g.state) {
                GuidanceState.JOINED -> events.emit(snap.taskId, ControlEventType.GUIDANCE_JOINED, snap.status, "指导 #${g.guidanceId} 已进入上下文", snap.runId, idempotencyKey = "joined:${g.guidanceId}")
                GuidanceState.ACTED -> events.emit(snap.taskId, ControlEventType.GUIDANCE_ACTED, snap.status, "指导 #${g.guidanceId} 已执行: ${g.evidence ?: ""}", snap.runId, g.evidence, "acted:${g.guidanceId}")
                GuidanceState.NOT_APPLIED -> events.emit(snap.taskId, ControlEventType.GUIDANCE_NOT_APPLIED, snap.status, "指导 #${g.guidanceId} 未生效", snap.runId, idempotencyKey = "na:${g.guidanceId}")
                GuidanceState.RECEIVED -> Unit
            }
        }
        if (snap.status == "done" && acceptance.review(snap.taskId).status == AcceptanceStatus.PASS) {
            events.emit(snap.taskId, ControlEventType.TASK_COMPLETED, "completed", "任务验收通过并完成", snap.runId, idempotencyKey = "done:${snap.runId ?: snap.taskId}")
        }
        // 保持 strat 被引用并可用于任务卡片摘要
        strat.kind
    }

    private fun taskCardJson(snap: SupervisedTaskSnapshot): JsonObject {
        val strat = checkpoints.strategyFor(snap.taskId, snap.goal)
        val view = store.viewOf(snap)
        val review = acceptance.review(snap.taskId)
        val retry = checkpoints.retryRecord(snap.taskId)
        return buildJsonObject {
            view.toJson().forEach { (k, v) -> put(k, v) }
            put("state_version", events.stateVersionOf(snap.taskId))
            put("strategy", strat.toJson())
            put("acceptance", review.toJson())
            put("retry_attempts", retry.attempts)
            put("retry_halted", retry.halted)
            checkpoints.latestCheckpoint(snap.taskId)?.let { put("latest_checkpoint", it.toJson()) }
        }
    }

    private fun taskDetailJson(snap: SupervisedTaskSnapshot, sinceSeq: Long): JsonObject {
        val base = taskCardJson(snap)
        val cps = checkpoints.checkpointsOf(snap.taskId)
        val delta = events.eventsSince(snap.taskId, sinceSeq, 60)
        return buildJsonObject {
            base.forEach { (k, v) -> put(k, v) }
            putJsonArray("checkpoints") { cps.forEach { add(it.toJson()) } }
            putJsonArray("events") { delta.forEach { add(it.toJson()) } }
            put("latest_event_seq", events.latestSeq())
        }
    }

    private fun actionResponse(r: ControlActionResult): HttpResponse = when (r) {
        is ControlActionResult.Ok -> ok(buildJsonObject {
            put("ok", true)
            put("message", r.message)
            r.taskId?.let { put("task_id", it) }
            r.taskStatus?.let { put("status", it) }
            r.runningCount?.let { put("running_count", it) }
        })
        is ControlActionResult.Rejected -> throw ApiError(r.status, r.code, r.message)
    }

    // RelayClient assigns the unspecified source, never a caller-supplied header. Do not
    // send screenshots or accept these decisions over the mini HTTP server on local LAN.
    private fun approvalRelayAuthorized(req: HttpRequest) =
        req.remote.isAnyLocalAddress && req.accessOwner?.matches(OWNER_HASH) == true

    private fun requireApprovalRelay(req: HttpRequest) {
        if (!approvalRelayAuthorized(req))
            throw ApiError(403, "access_denied", "Full authenticated supervision relay required")
    }

    private fun approvalKey(body: JsonObject): ControlApprovalKey {
        val id = reqString(body, "pending_id", 36)
        val run = reqString(body, "run_id", 120)
        val digest = reqString(body, "action_digest", 64)
        if (!APPROVAL_UUID.matches(id) || !OWNER_HASH.matches(digest))
            throw ApiError(400, "invalid_argument", "Invalid approval identity")
        return ControlApprovalKey(id, run, digest)
    }

    private fun sensitiveJson(body: JsonObject) =
        HttpResponse.json(200, body.toString(), mapOf("Cache-Control" to "private, no-store"))

    private fun method(req: HttpRequest, expected: String) {
        if (req.method != expected) wrongMethod(expected)
    }

    private fun wrongMethod(allow: String): Nothing =
        throw ApiError(405, "method_not_allowed", "Method not allowed", mapOf("Allow" to allow))

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        return raw.split('&').mapNotNull {
            val pair = it.split('=', limit = 2)
            if (pair.size != 2) null
            else runCatching { URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair[1], "UTF-8") }.getOrNull()
        }.toMap()
    }

    private fun parseBody(req: HttpRequest, allowed: Set<String>): JsonObject {
        if (req.header("content-type")?.substringBefore(';')?.trim()?.lowercase() != "application/json") {
            throw ApiError(415, "unsupported_media_type", "Content-Type must be application/json")
        }
        val obj = runCatching { Json.parseToJsonElement(req.body.toString(Charsets.UTF_8)) }.getOrNull() as? JsonObject
            ?: throw ApiError(400, "invalid_argument", "Body must be a JSON object")
        if (obj.keys.any { it !in allowed }) throw ApiError(400, "invalid_argument", "Unsupported request fields")
        return obj
    }

    private fun reqString(body: JsonObject, key: String, maxLen: Int): String {
        return optString(body, key, maxLen) ?: throw ApiError(400, "invalid_argument", "$key is required")
    }

    private fun optString(body: JsonObject, key: String, maxLen: Int): String? {
        val v = body[key] ?: return null
        if (v is JsonNull) return null
        val p = v as? JsonPrimitive ?: throw ApiError(400, "invalid_argument", "$key must be a string")
        if (!p.isString) throw ApiError(400, "invalid_argument", "$key must be a string")
        val s = p.content.trim()
        if (s.isEmpty()) return null
        if (s.length > maxLen) throw ApiError(400, "invalid_argument", "$key exceeds $maxLen characters")
        return s
    }

    private fun strList(body: JsonObject, key: String): List<String> {
        val v = body[key] ?: return emptyList()
        if (v is JsonNull) return emptyList()
        val arr = v as? JsonArray ?: throw ApiError(400, "invalid_argument", "$key must be an array")
        return arr.take(20).mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.trim()?.take(300)?.ifEmpty { null } }
    }

    private fun ok(body: JsonObject, status: Int = 200) = HttpResponse.json(status, body.toString())
    private class ApiError(val status: Int, val code: String, message: String, val headers: Map<String, String> = emptyMap()) : Exception(message)

    companion object {
        const val PREFIX = "/api/v1/control"
        private val OWNER_HASH = Regex("[0-9a-f]{64}")
        private val ID = Regex("[A-Za-z0-9_-]{1,120}")
        const val MAX_APPROVAL_PNG = 384 * 1024
        private val APPROVAL_FIELDS = setOf("pending_id", "run_id", "action_digest")
        private val APPROVAL_UUID = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        private val PNG_HEADER = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
        private val GUIDANCE_ID = Regex("[A-Za-z0-9._-]{1,80}")

        fun owns(path: String): Boolean = path == PREFIX || path.startsWith("$PREFIX/")
    }
}
