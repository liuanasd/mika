package com.wangzan101.mika.core.cap.computesandbox

import com.wangzan101.mika.core.net.awaitBody
import java.io.IOException
import java.net.Proxy
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink

/**
 * 与 VPS 本地守护进程 `aura-sandboxd` 及兼容云沙盒 API 通信的轻量 HTTP 客户端。
 * 当 [bypassProxy] 为 true（SSH 本地回环端口转发场景）时强制 `Proxy.NO_PROXY`，避免被系统 VPN/Clash 拦截。
 */
class DaemonHttpClient(
    bypassProxy: Boolean = true,
    client: OkHttpClient? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private val http: OkHttpClient = client ?: OkHttpClient.Builder().apply {
        connectTimeout(10, TimeUnit.SECONDS)
        readTimeout(75, TimeUnit.SECONDS)
        writeTimeout(30, TimeUnit.SECONDS)
        if (bypassProxy) {
            proxy(Proxy.NO_PROXY)
        }
    }.build()

    // No automatic request-body replay or credential-bearing redirects. In
    // particular, a Retry-After response is not an authorization to rerun exec.
    private val control = http.newBuilder()
        .cache(null)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .authenticator(okhttp3.Authenticator.NONE)
        .proxyAuthenticator(okhttp3.Authenticator.NONE)
        .build()
    private val urgent = control.newBuilder().callTimeout(4, TimeUnit.SECONDS).build()

    private fun once(payload: String) = object : RequestBody() {
        private val bytes = payload.toByteArray(StandardCharsets.UTF_8)
        override fun contentType() = jsonMedia
        override fun contentLength() = bytes.size.toLong()
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
    }

    private companion object {
        val TASK_ID = Regex("[A-Za-z0-9_-]{1,80}")
    }

    suspend fun health(
        resolveBaseUrl: suspend () -> String,
        token: String,
    ): SandboxHealth = withContext(Dispatchers.IO) {
        val base = resolveBaseUrl().trimEnd('/')
        val req = Request.Builder()
            .url("$base/health")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        val (code, body) = executeCall(req)
        val obj = parseObj(body)
        if (code !in 200..299 || obj == null) {
            return@withContext SandboxHealth(
                ok = false,
                status = "http_$code",
                error = obj?.str("error") ?: "健康检查返回异常状态 HTTP $code",
            )
        }
        SandboxHealth(
            ok = obj.bool("ok") ?: false,
            status = obj.str("status") ?: "unknown",
            isolationMode = obj.str("isolation_mode") ?: "docker",
            freeMemMb = obj.long("free_mem_mb") ?: 0L,
            totalMemMb = obj.long("total_mem_mb") ?: 0L,
            memLimit = obj.str("mem_limit") ?: "",
            pidsLimit = obj.int("pids_limit") ?: 0,
            activeContainers = obj.int("active_containers") ?: 0,
            preinstalledTools = obj.strList("preinstalled_tools"),
            netIsolatedBridge = obj.str("net_isolated_bridge") ?: "",
            error = obj.str("error"),
        )
    }

    /**
     * 执行命令，遇到 HTTP 202 长任务转异步轮询 `GET /tasks/{task_id}`。
     * 运行中可用 [recoverBaseUrl] 重建隧道核对同一 `task_id`。已确认终止请求后，只在原通道
     * 限时读取同一任务，不能确认时返回 UNKNOWN，不重连、不重发。
     */
    suspend fun exec(
        resolveBaseUrl: suspend () -> String,
        recoverBaseUrl: (suspend () -> String)?,
        token: String,
        sessionId: String,
        command: String,
        timeoutSec: Int,
        allowNetwork: Boolean,
        sync: Boolean = false,
    ): SandboxExecResult {
        val clampedTimeout = timeoutSec.coerceIn(1, 600)
        val safeSid = SandboxSessionIds.sanitize(sessionId)
        val payload = buildJsonObject {
            put("session_id", safeSid)
            put("command", command)
            put("timeout_sec", clampedTimeout)
            put("allow_network", allowNetwork)
            put("sync", sync)
            if (!sync) put("sync_wait_ms", 8_000)
        }.toString()

        val firstBase = resolveBaseUrl().trimEnd('/')
        var currentBase = firstBase
        var observedId = ""
        var pendingTimeout: Boolean? = null
        fun unknown() = SandboxExecResult(
            ok = false, taskId = observedId, status = "UNKNOWN",
            error = "远端命令结果未确认。请核对原任务和工作区，不要重复提交。",
        )
        fun remember(snap: SandboxExecResult): SandboxExecResult? {
            val stopping = pendingTimeout
            // Once this exact task is stopping, stale running/completed snapshots
            // or a changed timeout reason cannot establish a terminal outcome.
            if (stopping != null && (stopping != snap.timedOut ||
                    snap.status !in setOf("kill_requested", "timed_out", "killed"))) return null
            // Capture before the cancellable handoff back from IO.
            observedId = snap.taskId
            if (snap.status == "kill_requested") pendingTimeout = snap.timedOut
            return snap
        }
        fun observe(code: Int, raw: String, expected: String?) =
            verifiedSnapshot(code, raw, safeSid, expected)?.let(::remember)
        fun SandboxExecResult.pending() = status == "running" || status == "kill_requested"

        try {
            // No client-assigned idempotency identifier in this protocol. Once the POST may
            // have crossed the wire, even an IOException or an empty response is ambiguous.
            val initial = withContext(Dispatchers.IO) {
                val (code, raw) = postJson(firstBase, "/exec", token, payload)
                observe(code, raw, null)
            } ?: return unknown()
            if (!initial.pending()) return initial
            val taskId = observedId
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(clampedTimeout + 15L)
            fun remaining() = deadline - System.nanoTime()
            fun statusRequest() = Request.Builder().url("$currentBase/tasks/$taskId")
                .header("Authorization", "Bearer $token").get().build()

            fun poll(): SandboxExecResult? {
                if (remaining() <= 0L) return null
                val call = control.newCall(statusRequest())
                call.timeout().deadlineNanoTime(deadline)
                return call.execute().use { response ->
                    observe(response.code, response.body?.string().orEmpty(), taskId)
                }
            }

            // No JSch recovery after kill_requested: a blocking reconnect may ignore
            // coroutine cancellation. Bound queueing, headers AND consuming the body;
            // a late callback must never publish state after the caller timed out.
            suspend fun pollStopping(): SandboxExecResult? {
                val now = System.nanoTime()
                val cap = minOf(deadline - now, TimeUnit.SECONDS.toNanos(4))
                if (cap <= 0L) return null
                val readDeadline = now + cap
                val call = control.newCall(statusRequest())
                call.timeout().deadlineNanoTime(readDeadline)
                val budgetMs = TimeUnit.NANOSECONDS.toMillis(readDeadline - System.nanoTime())
                if (budgetMs <= 0L) return null
                val snap = withTimeoutOrNull(budgetMs) {
                    call.awaitBody { response ->
                        verifiedSnapshot(response.code, response.body?.string().orEmpty(), safeSid, taskId)
                    }
                } ?: return null
                if (readDeadline - System.nanoTime() <= 0L) return null
                return remember(snap)
            }

            while (remaining() > 0L) {
                val waitMs = minOf(800L, TimeUnit.NANOSECONDS.toMillis(remaining()))
                if (waitMs <= 0L) break
                delay(waitMs)
                if (remaining() <= 0L) break
                val snap = if (pendingTimeout != null) {
                    // Any transport failure here goes straight to scoped UNKNOWN.
                    pollStopping()
                } else withContext(Dispatchers.IO) {
                    try {
                        poll()
                    } catch (e: IOException) {
                        // Closing a response can fail after observe() has latched STOP.
                        if (pendingTimeout != null || remaining() <= 0L) return@withContext null
                        val reconnect = recoverBaseUrl ?: throw e
                        currentBase = withTimeoutOrNull(TimeUnit.NANOSECONDS.toMillis(remaining())) {
                            reconnect().trimEnd('/')
                        } ?: return@withContext null
                        poll()
                    }
                }
                if (snap == null || remaining() <= 0L) return unknown()
                if (!snap.pending()) return snap
            }
            // This timeout bounds our observation, not the remote execution. A cancel
            // request is not an exit status. Never manufacture exit code 124 or 137.
            if (pendingTimeout == null) withContext(NonCancellable + Dispatchers.IO) {
                killQuietly(currentBase, token, taskId)
            }
            return unknown()
        } catch (ce: CancellationException) {
            if (observedId.isNotEmpty() && pendingTimeout == null) withContext(NonCancellable + Dispatchers.IO) {
                killQuietly(currentBase, token, observedId)
            }
            throw ce
        } catch (_: Exception) {
            return unknown()
        }
    }

    private fun verifiedSnapshot(code: Int, raw: String, session: String, expectedId: String?): SandboxExecResult? {
        if (code != 200 && (code != 202 || expectedId != null)) return null
        val obj = parseObj(raw) ?: return null
        val id = obj.str("task_id") ?: return null
        if (!TASK_ID.matches(id) || expectedId != null && id != expectedId || obj.str("session_id") != session) return null
        val reply = obj.toExecResult()
        if (obj["ok"] != JsonPrimitive(reply.ok) || obj["exit_code"] != JsonPrimitive(reply.exitCode) ||
            obj["timed_out"] != JsonPrimitive(reply.timedOut) || reply.durationMs < 0 ||
            obj["duration_ms"] != JsonPrimitive(reply.durationMs)) return null
        val termination = obj.str("termination")
        if ("termination" in obj && termination == null) return null
        val stopping = reply.status in setOf("kill_requested", "timed_out", "killed", "cancelled_before_start")
        if (!stopping && termination != null && termination != "not_requested") return null
        if (code == 202 && reply.status !in setOf("running", "kill_requested")) return null
        val pendingCode = if (expectedId == null) 202 else 200
        val valid = when (reply.status) {
            "running" -> !reply.ok && !reply.timedOut && reply.exitCode == -1 && code == pendingCode
            "kill_requested" -> !reply.ok && reply.exitCode == -1 && termination == "requested" &&
                code == pendingCode && "error" !in obj && obj.str("stdout") == "" && obj.str("stderr") == "" &&
                raw.trim() == obj.toString()
            "completed" -> reply.ok && !reply.timedOut && reply.exitCode == 0 && reply.error == null
            "failed" -> !reply.ok && !reply.timedOut && reply.exitCode > 0
            "timed_out" -> !reply.ok && reply.timedOut && reply.exitCode == -1 && termination == "confirmed"
            "killed", "cancelled_before_start" -> !reply.ok && !reply.timedOut && reply.exitCode == -1 && termination == "confirmed"
            else -> false
        }
        return reply.takeIf { valid }
    }

    suspend fun writeFile(
        resolveBaseUrl: suspend () -> String,
        token: String,
        sessionId: String,
        path: String,
        content: String,
        recoverBaseUrl: (suspend () -> String)? = null,
    ): SandboxFileWriteResult = writeFileBytes(
        resolveBaseUrl = resolveBaseUrl,
        token = token,
        sessionId = sessionId,
        path = path,
        bytes = content.toByteArray(StandardCharsets.UTF_8),
        recoverBaseUrl = recoverBaseUrl,
    )

    suspend fun writeFileBytes(
        resolveBaseUrl: suspend () -> String,
        token: String,
        sessionId: String,
        path: String,
        bytes: ByteArray,
        recoverBaseUrl: (suspend () -> String)? = null,
    ): SandboxFileWriteResult = withContext(Dispatchers.IO) {
        val safeSid = SandboxSessionIds.sanitize(sessionId)
        val b64 = Base64.getEncoder().encodeToString(bytes)
        val payload = buildJsonObject {
            put("session_id", safeSid)
            put("path", path)
            put("content_base64", b64)
        }.toString()
        val (code, raw) = executeWithRecovery(resolveBaseUrl, recoverBaseUrl) { base ->
            Request.Builder()
                .url("$base/files/upload")
                .header("Authorization", "Bearer $token")
                .post(once(payload))
                .build()
        }
        val obj = parseObj(raw)
        if (code !in 200..299 || obj == null) {
            return@withContext SandboxFileWriteResult(ok = false, path = path, error = obj?.str("error") ?: "写入失败 (HTTP $code)")
        }
        SandboxFileWriteResult(
            ok = obj.bool("ok") ?: true,
            path = obj.str("path") ?: path,
            size = obj.int("size") ?: bytes.size,
            error = obj.str("error"),
        )
    }

    /** Same endpoint/session for both halves, no POST retry and no optimistic
     * legacy fallback. Only an explicit missing leaf permits a no-replace create. */
    suspend fun appendFile(
        resolveBaseUrl: suspend () -> String,
        token: String,
        sessionId: String,
        path: String,
        content: String,
    ): SandboxFileWriteResult = withContext(Dispatchers.IO) {
        fun refused() = SandboxFileWriteResult(ok = false, path = path, error = "append_source_unverified")
        fun unknown() = SandboxFileWriteResult(ok = false, path = path, error = "append_result_unverified")
        if (SandboxSessionIds.sanitize(sessionId) != sessionId || path.isBlank() ||
            path.trim() != path || '\\' in path) return@withContext refused()
        val base = resolveBaseUrl().trimEnd('/')
        val query = URLEncoder.encode(path, "UTF-8")
        val req = Request.Builder().url("$base/files/download?session_id=$sessionId&path=$query")
            .header("Authorization", "Bearer $token").get().build()
        val (code, raw) = try {
            control.newCall(req).execute().use { response ->
                val body = response.body ?: return@withContext refused()
                // 2 MiB source plus base64 overhead and the small JSON envelope.
                if (body.source().request(3L * 1024 * 1024 + 1)) return@withContext refused()
                response.code to body.string()
            }
        } catch (_: IOException) {
            return@withContext refused()
        }
        val obj = appendReceipt(raw) ?: return@withContext refused()
        if (obj.str("session_id") != sessionId || obj.str("path") != path) return@withContext refused()
        val missing = code == 404 && obj.size == 5 && obj["ok"] == JsonPrimitive(false) &&
            obj.str("code") == "LEAF_MISSING" && obj.str("error") == "file not found"
        val suffix = content.toByteArray(Charsets.UTF_8)
        val bytes = if (missing) {
            suffix
        } else {
            if (code != 200 || obj.size != 5 || obj["ok"] != JsonPrimitive(true)) return@withContext refused()
            val b64 = obj.str("content_base64") ?: return@withContext refused()
            val previous = try {
                Base64.getDecoder().decode(b64)
            } catch (_: IllegalArgumentException) {
                return@withContext refused()
            }
            if (previous.size > 2 * 1024 * 1024 || obj["size"] != JsonPrimitive(previous.size) ||
                Base64.getEncoder().encodeToString(previous) != b64) return@withContext refused()
            previous + suffix
        }
        // Omit "path" entirely for creation, so an older daemon that ignores
        // unknown fields cannot misinterpret this as an unconditional overwrite.
        val payload = buildJsonObject {
            put("session_id", sessionId)
            put(if (missing) "create_only_path" else "path", path)
            put("content_base64", Base64.getEncoder().encodeToString(bytes))
        }
        ensureActive()
        val (status, result) = try {
            postJson(base, "/files/upload", token, payload.toString())
        } catch (_: IOException) {
            return@withContext unknown()
        }
        val receipt = appendReceipt(result) ?: return@withContext unknown()
        val expected = "/workspace/" + path.removePrefix("/workspace/").removePrefix("./")
        if (status != 200 || receipt["ok"] != JsonPrimitive(true) ||
            receipt.str("path") != expected || receipt["size"] != JsonPrimitive(bytes.size) ||
            receipt.size != (if (missing) 4 else 3) ||
            (missing && receipt["created"] != JsonPrimitive(true))) return@withContext unknown()
        SandboxFileWriteResult(ok = true, path = expected, size = bytes.size)
    }

    /**
     * Both append envelopes are flat JSON objects of at most five scalar fields.
     * Count their member separators outside strings before the JSON decoder
     * collapses keys. Any duplicate (including escaped spellings of a key)
     * reduces the distinct decoded key count. Never compare encoders' bytes:
     * Go may escape HTML characters in otherwise identical path strings.
     */
    private fun appendReceipt(raw: String): JsonObject? {
        var quoted = false
        var escaped = false
        var members = 0
        var opened = false
        for (ch in raw) {
            if (quoted) {
                if (ch < ' ') return null
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> quoted = false
                }
            } else {
                when (ch) {
                    '"' -> quoted = true
                    '{' -> {
                        if (opened) return null
                        opened = true
                    }
                    '[', ']' -> return null
                    ':' -> {
                        members++
                        if (members > 5) return null
                    }
                }
            }
        }
        if (!opened || quoted) return null
        // Syntax, string escapes and complete input are handled by the JSON parser.
        return parseObj(raw)?.takeIf { it.size == members && it.values.all { v -> v is JsonPrimitive } }
    }

    suspend fun readFile(
        resolveBaseUrl: suspend () -> String,
        token: String,
        sessionId: String,
        path: String,
        maxBytes: Int = 256 * 1024,
        recoverBaseUrl: (suspend () -> String)? = null,
    ): SandboxFileReadResult {
        val bin = readFileBytes(
            resolveBaseUrl = resolveBaseUrl,
            token = token,
            sessionId = sessionId,
            path = path,
            maxBytes = maxBytes.coerceIn(1024, 2 * 1024 * 1024),
            recoverBaseUrl = recoverBaseUrl,
        )
        return SandboxFileReadResult(
            ok = bin.ok,
            path = bin.path,
            content = String(bin.bytes, StandardCharsets.UTF_8),
            size = bin.size,
            truncated = bin.truncated,
            error = bin.error,
        )
    }

    suspend fun readFileBytes(
        resolveBaseUrl: suspend () -> String,
        token: String,
        sessionId: String,
        path: String,
        maxBytes: Int = 16 * 1024 * 1024,
        recoverBaseUrl: (suspend () -> String)? = null,
    ): SandboxBinaryReadResult = withContext(Dispatchers.IO) {
        val safeSid = SandboxSessionIds.sanitize(sessionId)
        val qSid = URLEncoder.encode(safeSid, "UTF-8")
        val qPath = URLEncoder.encode(path, "UTF-8")
        val (code, raw) = executeWithRecovery(resolveBaseUrl, recoverBaseUrl) { base ->
            Request.Builder()
                .url("$base/files/download?session_id=$qSid&path=$qPath")
                .header("Authorization", "Bearer $token")
                .get()
                .build()
        }
        val obj = parseObj(raw)
        if (code !in 200..299 || obj == null) {
            return@withContext SandboxBinaryReadResult(ok = false, path = path, error = obj?.str("error") ?: "读取失败 (HTTP $code)")
        }
        val b64 = obj.str("content_base64") ?: ""
        val decoded = if (b64.isEmpty()) ByteArray(0) else Base64.getDecoder().decode(b64)
        val limit = maxBytes.coerceIn(1024, 20 * 1024 * 1024)
        val truncated = decoded.size > limit
        val sliced = if (truncated) decoded.copyOf(limit) else decoded
        SandboxBinaryReadResult(
            ok = obj.bool("ok") ?: true,
            path = obj.str("path") ?: path,
            bytes = sliced,
            size = obj.int("size") ?: decoded.size,
            truncated = truncated,
            error = obj.str("error"),
        )
    }

    private suspend fun executeWithRecovery(
        resolveBaseUrl: suspend () -> String,
        recoverBaseUrl: (suspend () -> String)?,
        buildReq: (String) -> Request,
    ): Pair<Int, String> {
        val base = resolveBaseUrl().trimEnd('/')
        val request = buildReq(base)
        return try {
            executeCall(request)
        } catch (io: IOException) {
            if (recoverBaseUrl == null || request.method != "GET") throw io
            val recovered = recoverBaseUrl().trimEnd('/')
            executeCall(buildReq(recovered))
        }
    }

    suspend fun reset(
        resolveBaseUrl: suspend () -> String,
        token: String,
        sessionId: String,
    ): SandboxResetResult = withContext(Dispatchers.IO) {
        val base = resolveBaseUrl().trimEnd('/')
        if (!Regex("[A-Za-z0-9_-]{1,64}").matches(sessionId))
            return@withContext SandboxResetResult(ok = false, error = "拒绝重置未指定或无效的会话")
        val body = buildJsonObject { put("session_id", sessionId) }.toString()
        val (code, raw) = postJson(base, "/sandbox/reset", token, body)
        val obj = parseObj(raw)
        if (code != 200 || obj == null || obj["ok"] != JsonPrimitive(true) || obj.str("status") != "reset") {
            return@withContext SandboxResetResult(ok = false, error = obj?.str("error") ?: "重置失败 (HTTP $code)")
        }
        SandboxResetResult(
            ok = obj.bool("ok") ?: true,
            status = obj.str("status") ?: "reset",
            error = obj.str("error"),
        )
    }

    private fun killQuietly(base: String, token: String, taskId: String) {
        runCatching { postJson(base, "/tasks/$taskId/kill", token, "{}") }
    }

    private fun postJson(base: String, path: String, token: String, payload: String): Pair<Int, String> {
        val req = Request.Builder()
            .url("$base$path")
            .header("Authorization", "Bearer $token")
            .post(once(payload))
            .build()
        return executeCall(req)
    }

    private fun executeCall(req: Request): Pair<Int, String> =
        (if (req.url.encodedPath.endsWith("/kill")) urgent else control).newCall(req).execute().use { resp ->
            resp.code to (resp.body?.string() ?: "")
        }

    private fun parseObj(raw: String): JsonObject? =
        runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()

    private fun JsonObject.toExecResult(): SandboxExecResult = SandboxExecResult(
        ok = bool("ok") ?: false,
        taskId = str("task_id") ?: "",
        status = str("status") ?: "",
        stdout = str("stdout") ?: "",
        stderr = str("stderr") ?: "",
        exitCode = int("exit_code") ?: -1,
        timedOut = bool("timed_out") ?: false,
        durationMs = long("duration_ms") ?: 0L,
        error = str("error"),
    )

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    private fun JsonObject.strList(key: String): List<String> = (this[key] as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() } }
    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
}

/**
 * 预留给后续接入第三方云沙盒 API 或 Aura 官方托管沙盒服务（同协议 HTTPS 直连）。
 */
class HttpCloudSandboxProvider(
    private val baseUrlProvider: () -> String,
    private val tokenProvider: () -> String,
    private val enabledAndHealthyCheck: () -> Boolean,
    private val preinstalledToolsProvider: () -> List<String> = { emptyList() },
    client: OkHttpClient? = null,
) : SandboxProvider {
    override val id: String = "http_cloud"
    override val kind: SandboxProviderKind = SandboxProviderKind.HTTP_CLOUD
    private val http = DaemonHttpClient(bypassProxy = false, client = client)

    override fun isEnabledAndHealthy(): Boolean =
        enabledAndHealthyCheck() && baseUrlProvider().isNotBlank() && tokenProvider().isNotBlank()

    override fun preinstalledTools(): List<String> = preinstalledToolsProvider()

    override suspend fun health(): SandboxHealth = http.health({ baseUrlProvider() }, tokenProvider())

    override suspend fun exec(
        sessionId: String,
        command: String,
        timeoutSec: Int,
        allowNetwork: Boolean,
        sync: Boolean,
    ): SandboxExecResult = http.exec({ baseUrlProvider() }, null, tokenProvider(), sessionId, command, timeoutSec, allowNetwork, sync)

    override suspend fun writeFile(sessionId: String, path: String, content: String): SandboxFileWriteResult =
        http.writeFile({ baseUrlProvider() }, tokenProvider(), sessionId, path, content)

    override suspend fun appendFile(sessionId: String, path: String, content: String): SandboxFileWriteResult =
        http.appendFile({ baseUrlProvider() }, tokenProvider(), sessionId, path, content)

    override suspend fun readFile(sessionId: String, path: String, maxBytes: Int): SandboxFileReadResult =
        http.readFile({ baseUrlProvider() }, tokenProvider(), sessionId, path, maxBytes)

    override suspend fun writeFileBytes(sessionId: String, path: String, bytes: ByteArray): SandboxFileWriteResult =
        http.writeFileBytes({ baseUrlProvider() }, tokenProvider(), sessionId, path, bytes)

    override suspend fun readFileBytes(sessionId: String, path: String, maxBytes: Int): SandboxBinaryReadResult =
        http.readFileBytes({ baseUrlProvider() }, tokenProvider(), sessionId, path, maxBytes)

    override suspend fun reset(sessionId: String): SandboxResetResult =
        http.reset({ baseUrlProvider() }, tokenProvider(), sessionId)

    override suspend fun runSelfCheck(): SandboxCheckReport {
        val h = runCatching { health() }.getOrElse {
            return SandboxCheckReport(
                passed = false,
                steps = listOf(SandboxCheckStep(1, "云端 API 连通性", false, it.message ?: "连接失败")),
                errorSummary = it.message,
            )
        }
        if (!h.ok) {
            return SandboxCheckReport(
                passed = false,
                steps = listOf(SandboxCheckStep(1, "云端 API 连通性", false, h.error ?: h.status)),
                health = h,
                errorSummary = h.error,
            )
        }
        val ex = runCatching { exec("selfcheck", "echo ok", timeoutSec = 15, allowNetwork = false, sync = true) }.getOrElse {
            return SandboxCheckReport(
                passed = false,
                steps = listOf(
                    SandboxCheckStep(1, "云端 API 连通性", true, "HTTP 接口在线"),
                    SandboxCheckStep(2, "容器执行验证 (echo ok)", false, it.message ?: "执行失败"),
                ),
                health = h,
                errorSummary = it.message,
            )
        }
        val execOk = ex.ok && ex.exitCode == 0 && ex.stdout.trim() == "ok"
        return SandboxCheckReport(
            passed = execOk,
            steps = listOf(
                SandboxCheckStep(1, "云端 API 连通性", true, "HTTP 接口在线"),
                SandboxCheckStep(2, "容器执行验证 (echo ok)", execOk, if (execOk) "退出码 0，输出 ok" else (ex.error ?: ex.stderr)),
                SandboxCheckStep(3, "运行环境指标", true, "隔离=${h.isolationMode}，可用内存=${h.freeMemMb} MiB"),
            ),
            health = h,
            errorSummary = if (execOk) null else (ex.error ?: "容器验证未返回预期结果"),
        )
    }
}
