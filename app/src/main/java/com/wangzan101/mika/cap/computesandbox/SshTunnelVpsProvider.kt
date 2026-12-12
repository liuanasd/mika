package com.wangzan101.mika.cap.computesandbox

import com.wangzan101.mika.core.cap.computesandbox.DaemonHttpClient
import com.wangzan101.mika.core.cap.computesandbox.SandboxCheckReport
import com.wangzan101.mika.core.cap.computesandbox.SandboxCheckStep
import com.wangzan101.mika.core.cap.computesandbox.SandboxExecResult
import com.wangzan101.mika.core.cap.computesandbox.SandboxFileReadResult
import com.wangzan101.mika.core.cap.computesandbox.SandboxFileWriteResult
import com.wangzan101.mika.core.cap.computesandbox.SandboxHealth
import com.wangzan101.mika.core.cap.computesandbox.SandboxProvider
import com.wangzan101.mika.core.cap.computesandbox.SandboxProviderKind
import com.wangzan101.mika.core.cap.computesandbox.SandboxResetResult
import okhttp3.OkHttpClient

/**
 * 基于 SSH 本地端口转发（127.0.0.1:<localPort> -> 127.0.0.1:18765）的 BYO-VPS 计算沙盒实现。
 */
class SshTunnelVpsProvider(
    private val store: ComputeSandboxStore,
    private val tunnel: SshTunnelManager,
    client: OkHttpClient? = null,
) : SandboxProvider {
    override val id: String = "ssh_tunnel_vps"
    override val kind: SandboxProviderKind = SandboxProviderKind.SSH_TUNNEL_VPS
    private val http = DaemonHttpClient(bypassProxy = true, client = client)

    override fun isEnabledAndHealthy(): Boolean = store.isEnabledAndVerified()

    override fun preinstalledTools(): List<String> = store.current.lastPreinstalledTools

    private suspend fun baseUrl(forceReconnect: Boolean = false): String =
        tunnel.ensureConnected(store.current, forceReconnect = forceReconnect)

    override suspend fun health(): SandboxHealth =
        http.health({ baseUrl(forceReconnect = false) }, store.current.bearerToken)

    override suspend fun exec(
        sessionId: String,
        command: String,
        timeoutSec: Int,
        allowNetwork: Boolean,
        sync: Boolean,
    ): SandboxExecResult = http.exec(
        resolveBaseUrl = { baseUrl(forceReconnect = false) },
        recoverBaseUrl = { baseUrl(forceReconnect = true) },
        token = store.current.bearerToken,
        sessionId = sessionId,
        command = command,
        timeoutSec = timeoutSec,
        allowNetwork = allowNetwork,
        sync = sync,
    )

    override suspend fun writeFile(sessionId: String, path: String, content: String): SandboxFileWriteResult =
        http.writeFile({ baseUrl(false) }, store.current.bearerToken, sessionId, path, content, recoverBaseUrl = { baseUrl(true) })

    override suspend fun appendFile(sessionId: String, path: String, content: String): SandboxFileWriteResult =
        http.appendFile({ baseUrl(false) }, store.current.bearerToken, sessionId, path, content)

    override suspend fun readFile(sessionId: String, path: String, maxBytes: Int): SandboxFileReadResult =
        http.readFile({ baseUrl(false) }, store.current.bearerToken, sessionId, path, maxBytes, recoverBaseUrl = { baseUrl(true) })

    override suspend fun writeFileBytes(sessionId: String, path: String, bytes: ByteArray) =
        http.writeFileBytes({ baseUrl(false) }, store.current.bearerToken, sessionId, path, bytes, recoverBaseUrl = { baseUrl(true) })

    override suspend fun readFileBytes(sessionId: String, path: String, maxBytes: Int) =
        http.readFileBytes({ baseUrl(false) }, store.current.bearerToken, sessionId, path, maxBytes, recoverBaseUrl = { baseUrl(true) })

    override suspend fun reset(sessionId: String): SandboxResetResult =
        http.reset({ baseUrl(false) }, store.current.bearerToken, sessionId)

    override suspend fun runSelfCheck(): SandboxCheckReport = runSelfCheckFor(store.current)

    /**
     * 对候选配置依次执行三项健康自检（SSH 隧道连通性 → 容器内 `echo ok` → 隔离模式与可用内存）：
     * 仅全部通过后才允许启用，任何一步失败都输出明确可读的中文排错提示。
     */
    suspend fun runSelfCheckFor(
        candidate: ComputeSandboxConfig,
        onStepUpdate: ((List<SandboxCheckStep>) -> Unit)? = null,
    ): SandboxCheckReport {
        val steps = mutableListOf(
            SandboxCheckStep(1, "SSH 隧道连通性", false, "等待检测..."),
            SandboxCheckStep(2, "容器内 echo ok 执行", false, "等待前置步骤完成"),
            SandboxCheckStep(3, "读取隔离模式与宿主机内存", false, "等待前置步骤完成"),
        )
        onStepUpdate?.invoke(steps.toList())

        val probeTunnel = SshTunnelManager()
        val probeHttp = DaemonHttpClient(bypassProxy = true)
        try {
            // 1. SSH 隧道连通性
            val base = try {
                probeTunnel.ensureConnected(candidate, forceReconnect = true)
            } catch (t: Throwable) {
                val msg = t.message ?: "SSH 连接失败"
                steps[0] = steps[0].copy(passed = false, detail = msg)
                onStepUpdate?.invoke(steps.toList())
                return SandboxCheckReport(passed = false, steps = steps.toList(), errorSummary = msg)
            }
            steps[0] = steps[0].copy(passed = true, detail = "隧道已建立 (${candidate.maskedHost()}:${candidate.sshPort})")
            onStepUpdate?.invoke(steps.toList())

            // 2. 容器内 echo ok 执行
            val execRes = try {
                probeHttp.exec(
                    resolveBaseUrl = { base },
                    recoverBaseUrl = null,
                    token = candidate.bearerToken,
                    sessionId = "selfcheck",
                    command = "echo ok",
                    timeoutSec = 20,
                    allowNetwork = false,
                    sync = true,
                )
            } catch (t: Throwable) {
                val detail = "无法访问 VPS 守护进程 127.0.0.1:${candidate.remoteDaemonPort}，请检查 aura-sandboxd 服务是否运行：${t.message}"
                steps[1] = steps[1].copy(passed = false, detail = detail)
                onStepUpdate?.invoke(steps.toList())
                return SandboxCheckReport(passed = false, steps = steps.toList(), errorSummary = detail)
            }
            val echoOk = execRes.ok && execRes.exitCode == 0 && execRes.stdout.trim() == "ok"
            if (!echoOk) {
                val reason = when {
                    execRes.error?.contains("401") == true || execRes.status == "http_401" ->
                        "Bearer Token 鉴权失败（401），请核对配对串或 /etc/aura-sandbox/token"
                    !execRes.error.isNullOrBlank() ->
                        "容器执行异常：${execRes.error}"
                    else ->
                        "容器执行返回 exit=${execRes.exitCode}, stdout=${execRes.stdout.trim()}"
                }
                steps[1] = steps[1].copy(passed = false, detail = reason)
                onStepUpdate?.invoke(steps.toList())
                return SandboxCheckReport(passed = false, steps = steps.toList(), errorSummary = reason)
            }
            steps[1] = steps[1].copy(passed = true, detail = "容器返回 ok（耗时 ${execRes.durationMs} ms）")
            onStepUpdate?.invoke(steps.toList())

            // 3. 读取隔离模式与内存
            val health = try {
                probeHttp.health({ base }, candidate.bearerToken)
            } catch (t: Throwable) {
                val detail = "读取 /health 失败：${t.message}"
                steps[2] = steps[2].copy(passed = false, detail = detail)
                onStepUpdate?.invoke(steps.toList())
                return SandboxCheckReport(passed = false, steps = steps.toList(), errorSummary = detail)
            }
            if (!health.ok) {
                val detail = health.error ?: "沙盒健康状态异常（${health.status}）"
                steps[2] = steps[2].copy(passed = false, detail = detail)
                onStepUpdate?.invoke(steps.toList())
                return SandboxCheckReport(passed = false, steps = steps.toList(), health = health, errorSummary = detail)
            }
            val isoLabel = if (health.isolationMode == "gvisor") "gVisor (runsc)" else "受限 Docker"
            steps[2] = steps[2].copy(
                passed = true,
                detail = "隔离模式: $isoLabel · 可用内存 ${health.freeMemMb}/${health.totalMemMb} MiB · 容器限额 ${health.memLimit}",
            )
            onStepUpdate?.invoke(steps.toList())

            return SandboxCheckReport(
                passed = true,
                steps = steps.toList(),
                health = health,
                errorSummary = null,
            )
        } finally {
            probeTunnel.closeNow()
        }
    }

    fun observedFingerprint(): String? = tunnel.lastObservedFingerprint

    override fun close() {
        tunnel.closeNow()
    }
}
