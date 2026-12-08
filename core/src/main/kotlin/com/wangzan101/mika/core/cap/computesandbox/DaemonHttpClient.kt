package com.wangzan101.mika.core.cap.computesandbox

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
import kotlinx.coroutines.withContext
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
import okhttp3.RequestBody.Companion.toRequestBody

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
     * 若轮询过程中因 Android 切网/退后台导致隧道短暂断开，会调用 [recoverBaseUrl] 静默重建隧道并继续拉取同一 `task_id`，不丢失执行结果。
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

        var currentBase = resolveBaseUrl().trimEnd('/')
        val initialResp = withContext(Dispatchers.IO) {
            try {
                postJson(currentBase, "/exec", token, payload)
            } catch (e: IOException) {
                if (recoverBaseUrl != null) {
                    currentBase = recoverBaseUrl().trimEnd('/')
                    postJson(currentBase, "/exec", token, payload)
                } else {
                    throw e
                }
            }
        }
        val (code, rawBody) = initialResp
        val obj = parseObj(rawBody)
            ?: return SandboxExecResult(ok = false, status = "http_$code", error = "守护进程响应格式无效 (HTTP $code)")
        val initial = obj.toExecResult()
        if (code == 200 || initial.status != "running" || initial.taskId.isBlank()) {
            return if (code in 200..299) initial else initial.copy(ok = false, error = initial.error ?: "HTTP $code")
        }

        val taskId = initial.taskId
        val deadlineMs = System.currentTimeMillis() + (clampedTimeout + 15) * 1000L
        var consecutiveErrors = 0

        try {
            while (System.currentTimeMillis() < deadlineMs) {
                delay(800)
                val poll = withContext(Dispatchers.IO) {
                    try {
                        val req = Request.Builder()
                            .url("$currentBase/tasks/$taskId")
                            .header("Authorization", "Bearer $token")
                            .get()
                            .build()
                        executeCall(req)
                    } catch (e: IOException) {
                        if (recoverBaseUrl != null) {
                            currentBase = recoverBaseUrl().trimEnd('/')
                            val req = Request.Builder()
                                .url("$currentBase/tasks/$taskId")
                                .header("Authorization", "Bearer $token")
                                .get()
                                .build()
                            executeCall(req)
                        } else {
                            throw e
                        }
                    }
                }
                consecutiveErrors = 0
                val pCode = poll.first
                val pObj = parseObj(poll.second)
                if (pCode == 404) {
                    return SandboxExecResult(ok = false, taskId = taskId, status = "not_found", error = "远端任务记录不存在或已过期")
                }
                if (pCode !in 200..299 || pObj == null) {
                    return SandboxExecResult(ok = false, taskId = taskId, status = "http_$pCode", error = pObj?.str("error") ?: "轮询任务状态失败 (HTTP $pCode)")
                }
                val snap = pObj.toExecResult()
                if (snap.status != "running") {
                    return snap
                }
            }
            // 超出客户端预期截止仍未结束时发送 kill
            killQuietly(currentBase, token, taskId)
            return SandboxExecResult(ok = false, taskId = taskId, status = "timed_out", timedOut = true, exitCode = 124, error = "等待远端命令执行超时")
        } catch (ce: CancellationException) {
            withContext(NonCancellable + Dispatchers.IO) {
                killQuietly(currentBase, token, taskId)
            }
            throw ce
        } catch (io: IOException) {
            consecutiveErrors++
            return SandboxExecResult(ok = false, taskId = taskId, status = "transport_error", error = io.message ?: "连接沙盒守护进程失败")
        }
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
                .post(payload.toRequestBody(jsonMedia))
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
        return try {
            executeCall(buildReq(base))
        } catch (io: IOException) {
            if (recoverBaseUrl == null) throw io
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
        val body = buildJsonObject { put("session_id", SandboxSessionIds.sanitize(sessionId)) }.toString()
        val (code, raw) = postJson(base, "/sandbox/reset", token, body)
        val obj = parseObj(raw)
        if (code !in 200..299 || obj == null) {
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
            .post(payload.toRequestBody(jsonMedia))
            .build()
        return executeCall(req)
    }

    private fun executeCall(req: Request): Pair<Int, String> =
        http.newCall(req).execute().use { resp ->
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
