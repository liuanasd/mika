package com.wangzan101.mika.core.cap.computesandbox

import java.io.Closeable
import kotlinx.serialization.Serializable

enum class SandboxProviderKind {
    DISABLED,
    SSH_TUNNEL_VPS,
    HTTP_CLOUD,
}

@Serializable
data class SandboxHealth(
    val ok: Boolean,
    val status: String,
    val isolationMode: String = "docker",
    val freeMemMb: Long = 0L,
    val totalMemMb: Long = 0L,
    val memLimit: String = "",
    val pidsLimit: Int = 0,
    val activeContainers: Int = 0,
    val preinstalledTools: List<String> = emptyList(),
    val netIsolatedBridge: String = "",
    val error: String? = null,
)

@Serializable
data class SandboxExecResult(
    val ok: Boolean,
    val taskId: String = "",
    val status: String = "",
    val stdout: String = "",
    val stderr: String = "",
    val exitCode: Int = -1,
    val timedOut: Boolean = false,
    val durationMs: Long = 0L,
    val error: String? = null,
)

@Serializable
data class SandboxFileWriteResult(
    val ok: Boolean,
    val path: String = "",
    val size: Int = 0,
    val error: String? = null,
)

@Serializable
data class SandboxFileReadResult(
    val ok: Boolean,
    val path: String = "",
    val content: String = "",
    val size: Int = 0,
    val truncated: Boolean = false,
    val error: String? = null,
)

class SandboxBinaryReadResult(
    val ok: Boolean,
    val path: String = "",
    val bytes: ByteArray = ByteArray(0),
    val size: Int = 0,
    val truncated: Boolean = false,
    val error: String? = null,
)

@Serializable
data class SandboxResetResult(
    val ok: Boolean,
    val status: String = "",
    val error: String? = null,
)

data class SandboxCheckStep(
    val index: Int,
    val title: String,
    val passed: Boolean,
    val detail: String,
)

data class SandboxCheckReport(
    val passed: Boolean,
    val steps: List<SandboxCheckStep>,
    val health: SandboxHealth? = null,
    val errorSummary: String? = null,
)

/** 将 WorkspaceKey / ConversationId 等清洗为仅含 `[A-Za-z0-9_-]` 的安全沙盒会话编号（解决 `p:xxx` 含冒号触发 HTTP 400 的问题）。 */
object SandboxSessionIds {
    private val INVALID_CHARS = Regex("[^A-Za-z0-9_-]")

    fun sanitize(raw: String): String {
        val cleaned = INVALID_CHARS.replace(raw.trim().replace(':', '-'), "-")
            .trim('-')
            .take(64)
        return cleaned.ifEmpty { "default" }
    }
}

/**
 * 可插拔计算沙盒提供方抽象：
 * - [DisabledProvider]：未启用；
 * - App 侧 `SshTunnelVpsProvider`：用户自配 Linux VPS（SSH 仅转发 127.0.0.1:18765）；
 * - [HttpCloudSandboxProvider]：预留给第三方托管或官方云沙盒 HTTP API。
 */
interface SandboxProvider : Closeable {
    val id: String
    val kind: SandboxProviderKind

    /** 仅当用户在设置中开启沙盒且健康自检通过时返回 true，决定 Agent 是否看得到沙盒工具。 */
    fun isEnabledAndHealthy(): Boolean

    /** 供系统提示词动态展示的预装工具与 Python 库列表（来自 /health）。 */
    fun preinstalledTools(): List<String> = emptyList()

    suspend fun health(): SandboxHealth

    suspend fun exec(
        sessionId: String,
        command: String,
        timeoutSec: Int = 60,
        allowNetwork: Boolean = false,
        sync: Boolean = false,
    ): SandboxExecResult

    suspend fun writeFile(
        sessionId: String,
        path: String,
        content: String,
    ): SandboxFileWriteResult

    /** Never implement append by treating a failed or partial read as empty. */
    suspend fun appendFile(sessionId: String, path: String, content: String): SandboxFileWriteResult =
        SandboxFileWriteResult(ok = false, path = path, error = "append_source_unverified")

    suspend fun readFile(
        sessionId: String,
        path: String,
        maxBytes: Int = 256 * 1024,
    ): SandboxFileReadResult

    suspend fun writeFileBytes(
        sessionId: String,
        path: String,
        bytes: ByteArray,
    ): SandboxFileWriteResult = writeFile(sessionId, path, String(bytes, Charsets.UTF_8))

    suspend fun readFileBytes(
        sessionId: String,
        path: String,
        maxBytes: Int = 16 * 1024 * 1024,
    ): SandboxBinaryReadResult {
        val textRes = readFile(sessionId, path, maxBytes)
        return SandboxBinaryReadResult(
            ok = textRes.ok,
            path = textRes.path,
            bytes = textRes.content.toByteArray(Charsets.UTF_8),
            size = textRes.size,
            truncated = textRes.truncated,
            error = textRes.error,
        )
    }

    suspend fun reset(sessionId: String): SandboxResetResult

    suspend fun runSelfCheck(): SandboxCheckReport

    override fun close() {}
}

object DisabledProvider : SandboxProvider {
    override val id: String = "disabled"
    override val kind: SandboxProviderKind = SandboxProviderKind.DISABLED

    override fun isEnabledAndHealthy(): Boolean = false

    override suspend fun health(): SandboxHealth =
        SandboxHealth(ok = false, status = "disabled", error = "计算沙盒未启用")

    override suspend fun exec(
        sessionId: String,
        command: String,
        timeoutSec: Int,
        allowNetwork: Boolean,
        sync: Boolean,
    ): SandboxExecResult = SandboxExecResult(ok = false, status = "disabled", error = "计算沙盒未启用或尚未通过健康自检")

    override suspend fun writeFile(sessionId: String, path: String, content: String): SandboxFileWriteResult =
        SandboxFileWriteResult(ok = false, path = path, error = "计算沙盒未启用或尚未通过健康自检")

    override suspend fun readFile(sessionId: String, path: String, maxBytes: Int): SandboxFileReadResult =
        SandboxFileReadResult(ok = false, path = path, error = "计算沙盒未启用或尚未通过健康自检")

    override suspend fun writeFileBytes(sessionId: String, path: String, bytes: ByteArray): SandboxFileWriteResult =
        SandboxFileWriteResult(ok = false, path = path, error = "计算沙盒未启用或尚未通过健康自检")

    override suspend fun readFileBytes(sessionId: String, path: String, maxBytes: Int): SandboxBinaryReadResult =
        SandboxBinaryReadResult(ok = false, path = path, error = "计算沙盒未启用或尚未通过健康自检")

    override suspend fun reset(sessionId: String): SandboxResetResult =
        SandboxResetResult(ok = false, error = "计算沙盒未启用")

    override suspend fun runSelfCheck(): SandboxCheckReport = SandboxCheckReport(
        passed = false,
        steps = listOf(SandboxCheckStep(1, "沙盒状态检查", false, "当前为未启用状态")),
        errorSummary = "请先配置并启用计算沙盒",
    )
}
