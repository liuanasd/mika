package com.wangzan101.mika.cap.computesandbox

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.wangzan101.mika.core.cap.computesandbox.DisabledProvider
import com.wangzan101.mika.core.cap.computesandbox.HttpCloudSandboxProvider
import com.wangzan101.mika.core.cap.computesandbox.SandboxCheckReport
import com.wangzan101.mika.core.cap.computesandbox.SandboxCheckStep
import com.wangzan101.mika.core.cap.computesandbox.SandboxHealth
import com.wangzan101.mika.core.cap.computesandbox.SandboxProvider
import com.wangzan101.mika.core.cap.computesandbox.SandboxProviderKind
import com.wangzan101.mika.core.cap.computesandbox.SandboxResetResult
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class ComputeSandboxRuntimeState(
    val tunnelConnected: Boolean = false,
    val health: SandboxHealth? = null,
    val checking: Boolean = false,
    val checkSteps: List<SandboxCheckStep> = emptyList(),
    val lastError: String? = null,
)

/**
 * 计算沙盒进程级管理器：
 * - 管理配置密文（[ComputeSandboxStore]）与活动 [SandboxProvider]；
 * - 监听 Android 网络切换并在恢复时静默重建 SSH 隧道；
 * - 仅在用户启用且三项健康自检通过后向 Agent 暴露远程沙盒工具。
 */
class ComputeSandboxManager(
    context: Context,
    private val appScope: CoroutineScope,
) {
    private val appContext = context.applicationContext
    val store: ComputeSandboxStore = ComputeSandboxStore.create(appContext)
    private val tunnel = SshTunnelManager()
    private val sshProvider = SshTunnelVpsProvider(store, tunnel)
    private val cloudProvider = HttpCloudSandboxProvider(
        baseUrlProvider = { store.current.cloudBaseUrl },
        tokenProvider = { store.current.bearerToken },
        enabledAndHealthyCheck = { store.isEnabledAndVerified() },
        preinstalledToolsProvider = { store.current.lastPreinstalledTools },
    )

    val config: StateFlow<ComputeSandboxConfig> = store.state

    private val _runtime = MutableStateFlow(ComputeSandboxRuntimeState())
    val runtime: StateFlow<ComputeSandboxRuntimeState> = _runtime.asStateFlow()

    private val callbackRegistered = AtomicBoolean(false)
    private var keepAliveJob: Job? = null

    init {
        registerNetworkObserver()
        if (store.isEnabledAndVerified()) {
            startKeepAliveLoop()
        }
    }

    fun provider(): SandboxProvider {
        val cfg = store.current
        if (!cfg.enabled || !cfg.verified) return DisabledProvider
        return when (cfg.providerKind) {
            SandboxProviderKind.SSH_TUNNEL_VPS -> sshProvider
            SandboxProviderKind.HTTP_CLOUD -> cloudProvider
            SandboxProviderKind.DISABLED -> DisabledProvider
        }
    }

    /** 未启用或未通过自检时返回 null，RunToolStage 不挂载任何远程沙盒工具。 */
    fun activeProviderOrNull(): SandboxProvider? =
        provider().takeIf { it.isEnabledAndHealthy() }

    suspend fun verifyAndEnable(candidate: ComputeSandboxConfig): SandboxCheckReport {
        _runtime.value = _runtime.value.copy(checking = true, checkSteps = emptyList(), lastError = null)
        return try {
            val normalized = candidate.copy(
                host = candidate.host.trim(),
                username = candidate.username.trim().ifEmpty { "aura-tunnel" },
                bearerToken = candidate.bearerToken.trim(),
                privateKeyPem = candidate.privateKeyPem.trim(),
                defaultTimeoutSec = candidate.defaultTimeoutSec.coerceIn(5, 300),
            )
            val report = when (normalized.providerKind) {
                SandboxProviderKind.HTTP_CLOUD -> cloudProvider.runSelfCheck()
                else -> sshProvider.runSelfCheckFor(normalized) { steps ->
                    _runtime.value = _runtime.value.copy(checkSteps = steps)
                }
            }
            if (report.passed && report.health != null) {
                val h = report.health!!
                store.markVerifiedAndEnable(
                    candidate = normalized,
                    isolationMode = h.isolationMode,
                    freeMemMb = h.freeMemMb,
                    discoveredFingerprint = sshProvider.observedFingerprint(),
                    preinstalledTools = h.preinstalledTools,
                )
                tunnel.invalidate()
                if (normalized.providerKind == SandboxProviderKind.SSH_TUNNEL_VPS) {
                    runCatching { tunnel.ensureConnected(store.current, forceReconnect = true) }
                }
                startKeepAliveLoop()
                _runtime.value = ComputeSandboxRuntimeState(
                    tunnelConnected = tunnel.isConnected(),
                    health = h,
                    checking = false,
                    checkSteps = report.steps,
                    lastError = null,
                )
            } else {
                store.save {
                    normalized.copy(enabled = false, verified = false)
                }
                _runtime.value = _runtime.value.copy(
                    tunnelConnected = false,
                    checking = false,
                    checkSteps = report.steps,
                    lastError = report.errorSummary,
                )
            }
            report
        } finally {
            _runtime.value = _runtime.value.copy(checking = false)
        }
    }

    suspend fun refreshHealth(): SandboxHealth? {
        val p = activeProviderOrNull() ?: return null
        return runCatching {
            val h = p.health()
            _runtime.value = _runtime.value.copy(
                tunnelConnected = tunnel.isConnected(),
                health = h,
                lastError = if (h.ok) null else h.error,
            )
            if (h.ok) {
                store.save {
                    it.copy(
                        lastIsolationMode = h.isolationMode,
                        lastFreeMemMb = h.freeMemMb,
                        lastCheckedAtMs = System.currentTimeMillis(),
                        lastPreinstalledTools = h.preinstalledTools.takeIf { t -> t.isNotEmpty() } ?: it.lastPreinstalledTools,
                    )
                }
            }
            h
        }.getOrElse { t ->
            _runtime.value = _runtime.value.copy(
                tunnelConnected = false,
                lastError = t.message,
            )
            null
        }
    }

    suspend fun resetSandbox(sessionId: String = "default"): SandboxResetResult {
        val p = activeProviderOrNull()
            ?: return SandboxResetResult(ok = false, error = "计算沙盒尚未启用或未通过自检")
        val res = runCatching { p.reset(sessionId) }
            .getOrElse { SandboxResetResult(ok = false, error = it.message ?: "重置失败") }
        if (res.ok) {
            refreshHealth()
        }
        return res
    }

    fun setAllowNetwork(allow: Boolean) {
        store.save { it.copy(allowNetwork = allow) }
    }

    fun setDefaultTimeoutSec(sec: Int) {
        store.save { it.copy(defaultTimeoutSec = sec.coerceIn(5, 300)) }
    }

    fun disable() {
        keepAliveJob?.cancel()
        keepAliveJob = null
        tunnel.closeNow()
        store.setDisabled()
        _runtime.value = ComputeSandboxRuntimeState()
    }

    fun clearConfig() {
        keepAliveJob?.cancel()
        keepAliveJob = null
        tunnel.closeNow()
        store.clear()
        _runtime.value = ComputeSandboxRuntimeState()
    }

    private fun startKeepAliveLoop() {
        if (keepAliveJob?.isActive == true) return
        keepAliveJob = appScope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(25_000)
                val cfg = store.current
                if (!cfg.enabled || !cfg.verified || cfg.providerKind != SandboxProviderKind.SSH_TUNNEL_VPS) {
                    continue
                }
                val alive = tunnel.sendKeepAlive()
                if (!alive) {
                    runCatching {
                        tunnel.ensureConnected(cfg, forceReconnect = true)
                    }
                }
                _runtime.value = _runtime.value.copy(tunnelConnected = tunnel.isConnected())
            }
        }
    }

    private fun registerNetworkObserver() {
        if (!callbackRegistered.compareAndSet(false, true)) return
        val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching {
            cm.registerNetworkCallback(
                req,
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        val cfg = store.current
                        if (!cfg.enabled || !cfg.verified || cfg.providerKind != SandboxProviderKind.SSH_TUNNEL_VPS) return
                        appScope.launch(Dispatchers.IO) {
                            tunnel.invalidate()
                            runCatching { tunnel.ensureConnected(cfg, forceReconnect = true) }
                            _runtime.value = _runtime.value.copy(tunnelConnected = tunnel.isConnected())
                        }
                    }

                    override fun onLost(network: Network) {
                        appScope.launch(Dispatchers.IO) {
                            tunnel.invalidate()
                            _runtime.value = _runtime.value.copy(tunnelConnected = false)
                        }
                    }
                },
            )
        }
    }
}
