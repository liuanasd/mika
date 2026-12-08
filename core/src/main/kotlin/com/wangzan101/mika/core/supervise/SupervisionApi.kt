package com.wangzan101.mika.core.supervise

import com.wangzan101.mika.core.remote.HttpRequest
import com.wangzan101.mika.core.remote.HttpResponse
import com.wangzan101.mika.core.remote.RemoteTaskApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * 强 AI 监督专用的单任务隔离 HTTP 接口（`/api/v1/supervise/...`）：
 * - 拒绝直接带浏览器的 `Origin`（必须经过已认证网关剥离 `Origin` 后转发）；
 * - 按调用方来源地址独立限流防暴力猜解令牌；
 * - 仅使用 [SupervisionStore] 签发的单任务可撤销令牌，绝不回退到手机全局访问令牌；
 * - 严格锁定只能读写授权的那一个 `task_id`，不暴露设备、历史、对话或其它任务。
 */
class SupervisionApi(
    private val store: SupervisionStore,
    private val port: SupervisionPort,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxFailures: Int = 5,
    private val windowMs: Long = 60_000L,
    private val lockMs: Long = 60_000L,
) {
    private class Failures(var count: Int, var since: Long, var lockedUntil: Long)
    private val failures = HashMap<String, Failures>()

    fun handle(req: HttpRequest): HttpResponse {
        if (req.header("origin") != null) {
            return RemoteTaskApi.error(403, "access_denied", "Browser requests are not allowed")
        }
        val who = req.source
        val now = clock()
        synchronized(failures) {
            val f = failures[who]
            if (f != null && f.lockedUntil > now) {
                val wait = ((f.lockedUntil - now + 999) / 1000).coerceAtLeast(1)
                return RemoteTaskApi.error(429, "access_denied", "Too many failed attempts", mapOf("Retry-After" to wait.toString()))
            }
        }
        val token = presentedToken(req)
        return try {
            route(req, token, who, now)
        } catch (e: ApiError) {
            RemoteTaskApi.error(e.status, e.code, e.message.orEmpty(), e.headers)
        }
    }

    private fun route(req: HttpRequest, token: String?, who: String, now: Long): HttpResponse {
        if (req.path == SESSION_PATH) {
            method(req, "GET")
            val grant = store.authenticateSession(token) ?: run {
                recordFailure(who, now)
                throw ApiError(401, "invalid_supervision_token", "Missing, wrong or revoked supervision token", mapOf("WWW-Authenticate" to "Bearer"))
            }
            clearFailures(who)
            return ok(buildJsonObject {
                put("authorized", true)
                put("task_id", grant.taskId)
                put("supervisor_id", grant.supervisorId)
                put("supervisor_name", grant.supervisorName)
                putJsonArray("scopes") { grant.scopes.forEach { add(it.wire) } }
            })
        }

        if (!req.path.startsWith(TASKS_PREFIX)) {
            throw ApiError(404, "not_found", "No such supervision endpoint")
        }
        val parts = req.path.removePrefix(TASKS_PREFIX).split('/')
        if (parts.size !in 1..2 || !ID.matches(parts[0])) {
            throw ApiError(404, "not_found", "No such supervision endpoint")
        }
        val taskId = parts[0]
        val action = parts.getOrNull(1)
        val required = when (action) {
            null -> SupervisionScope.READ_TASK
            "plan", "guidance" -> SupervisionScope.STEER_TASK
            else -> throw ApiError(404, "not_found", "No such supervision endpoint")
        }

        val auth = store.authenticate(token, taskId, required)
        when (auth.kind) {
            SupervisionStore.AuthOutcomeKind.INVALID_OR_REVOKED -> {
                recordFailure(who, now)
                throw ApiError(401, "invalid_supervision_token", "Missing, wrong or revoked supervision token", mapOf("WWW-Authenticate" to "Bearer"))
            }
            SupervisionStore.AuthOutcomeKind.FORBIDDEN_TASK -> {
                clearFailures(who)
                throw ApiError(403, "forbidden_task", "Token is not authorized for task $taskId")
            }
            SupervisionStore.AuthOutcomeKind.FORBIDDEN_SCOPE -> {
                clearFailures(who)
                throw ApiError(403, "insufficient_scope", "Token lacks required scope ${required.wire}")
            }
            SupervisionStore.AuthOutcomeKind.OK -> clearFailures(who)
        }
        val grant = checkNotNull(auth.grant)

        return when (action) {
            null -> {
                method(req, "GET")
                val snap = port.snapshot(taskId) ?: throw ApiError(404, "task_not_found", "Task $taskId was not found")
                ok(store.viewOf(snap).toJson())
            }
            "plan" -> {
                method(req, "POST")
                val body = parseBody(req, setOf("task_type", "route", "checkpoints", "acceptance_criteria"))
                val taskType = reqString(body, "task_type", MAX_TEXT)
                val route = strList(body, "route")
                val checkpoints = strList(body, "checkpoints")
                val criteria = strList(body, "acceptance_criteria")
                val plan = SupervisionPlan(
                    taskType = taskType,
                    route = route,
                    checkpoints = checkpoints,
                    acceptanceCriteria = criteria,
                    updatedAtMs = now,
                    updatedBy = grant.supervisorId,
                )
                store.setPlan(taskId, plan)
                ok(buildJsonObject {
                    put("ok", true)
                    put("task_id", taskId)
                    put("plan", plan.toJson())
                })
            }
            "guidance" -> {
                method(req, "POST")
                val body = parseBody(req, setOf("guidance_id", "observed", "why_pivot", "next_step", "proof"))
                val guidanceId = reqString(body, "guidance_id", 80)
                if (!GUIDANCE_ID.matches(guidanceId)) throw ApiError(400, "invalid_argument", "guidance_id has invalid characters")
                val guidance = SupervisionGuidance(
                    guidanceId = guidanceId,
                    observed = reqString(body, "observed", 600),
                    whyPivot = reqString(body, "why_pivot", 600),
                    nextStep = reqString(body, "next_step", 1_000),
                    proof = reqString(body, "proof", 600),
                    supervisorId = grant.supervisorId,
                    createdAtMs = now,
                )
                when (val r = store.submitGuidance(taskId, guidance) { msgId, prompt -> port.steerSupervised(taskId, msgId, prompt) }) {
                    is GuidanceSubmissionResult.Accepted -> ok(buildJsonObject {
                        put("accepted", true)
                        put("deduplicated", false)
                        put("task_id", taskId)
                        put("guidance", r.status.toJson())
                    }, status = 202)
                    is GuidanceSubmissionResult.Deduplicated -> ok(buildJsonObject {
                        put("accepted", true)
                        put("deduplicated", true)
                        put("task_id", taskId)
                        put("guidance", r.status.toJson())
                    }, status = 200)
                    GuidanceSubmissionResult.NotRunning ->
                        throw ApiError(409, "task_not_running", "Task $taskId is not running; guidance cannot start a new task.")
                }
            }
            else -> throw ApiError(404, "not_found", "No such supervision endpoint")
        }
    }

    private fun presentedToken(req: HttpRequest): String? = req.header("authorization")?.let { h ->
        if (h.length > 7 && h.substring(0, 7).equals("Bearer ", ignoreCase = true)) h.substring(7).trim() else null
    }

    private fun recordFailure(who: String, now: Long) = synchronized(failures) {
        val f = failures.getOrPut(who) { Failures(0, now, 0) }
        if (now - f.since > windowMs) { f.count = 0; f.since = now }
        f.count++
        if (f.count >= maxFailures) { f.lockedUntil = now + lockMs; f.count = 0; f.since = now }
        if (failures.size > 256) failures.entries.minByOrNull { it.value.since }?.let { failures.remove(it.key) }
    }

    private fun clearFailures(who: String) = synchronized(failures) { failures.remove(who) }

    private fun method(req: HttpRequest, expected: String) {
        if (req.method != expected) throw ApiError(405, "method_not_allowed", "Method not allowed", mapOf("Allow" to expected))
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
        val v = body[key]
        if (v == null || v is JsonNull) throw ApiError(400, "invalid_argument", "$key is required")
        val p = v as? JsonPrimitive ?: throw ApiError(400, "invalid_argument", "$key must be a string")
        if (!p.isString) throw ApiError(400, "invalid_argument", "$key must be a string")
        val trimmed = p.content.trim()
        if (trimmed.isEmpty()) throw ApiError(400, "invalid_argument", "$key must not be blank")
        if (trimmed.length > maxLen) throw ApiError(400, "invalid_argument", "$key exceeds $maxLen characters")
        return trimmed
    }

    private fun strList(body: JsonObject, key: String): List<String> {
        val v = body[key] ?: return emptyList()
        if (v is JsonNull) return emptyList()
        val arr = v as? JsonArray ?: throw ApiError(400, "invalid_argument", "$key must be an array")
        if (arr.size > 20) throw ApiError(400, "invalid_argument", "$key exceeds 20 items")
        return arr.map { elem ->
            val p = elem as? JsonPrimitive
            if (p == null || !p.isString) throw ApiError(400, "invalid_argument", "$key items must be strings")
            p.content.trim().take(MAX_TEXT)
        }.filter { it.isNotEmpty() }
    }

    private fun ok(body: JsonObject, status: Int = 200) = HttpResponse.json(status, body.toString())

    private class ApiError(val status: Int, val code: String, message: String, val headers: Map<String, String> = emptyMap()) : Exception(message)

    companion object {
        const val PREFIX = "/api/v1/supervise"
        const val SESSION_PATH = "$PREFIX/session"
        private const val TASKS_PREFIX = "$PREFIX/tasks/"
        private const val MAX_TEXT = 300
        private val ID = Regex("[A-Za-z0-9_-]{1,120}")
        private val GUIDANCE_ID = Regex("[A-Za-z0-9._-]{1,80}")

        fun owns(path: String): Boolean = path == PREFIX || path.startsWith("$PREFIX/")
    }
}
