package com.wangzan101.mika.cap.computesandbox

import android.content.Context
import com.wangzan101.mika.core.cap.computesandbox.SandboxPairingPayload
import com.wangzan101.mika.core.cap.computesandbox.SandboxProviderKind
import com.wangzan101.mika.settings.KeyCipher
import com.wangzan101.mika.settings.KeystoreKeyCipher
import java.io.File
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class ComputeSandboxConfig(
    val enabled: Boolean = false,
    val verified: Boolean = false,
    val providerKind: SandboxProviderKind = SandboxProviderKind.SSH_TUNNEL_VPS,
    val host: String = "",
    val sshPort: Int = 22,
    val username: String = "aura-tunnel",
    val remoteDaemonPort: Int = 18765,
    val bearerToken: String = "",
    val privateKeyPem: String = "",
    val hostFingerprint: String? = null,
    val cloudBaseUrl: String = "",
    val allowNetwork: Boolean = false,
    val defaultTimeoutSec: Int = 60,
    val lastIsolationMode: String? = null,
    val lastFreeMemMb: Long? = null,
    val lastCheckedAtMs: Long = 0L,
    val lastPreinstalledTools: List<String> = emptyList(),
) {
    fun connectionSignature(): String = listOf(
        providerKind.name,
        host.trim(),
        sshPort.toString(),
        username.trim(),
        remoteDaemonPort.toString(),
        bearerToken.trim(),
        privateKeyPem.trim(),
        hostFingerprint?.trim().orEmpty(),
        cloudBaseUrl.trim(),
    ).joinToString("|")

    fun maskedHost(): String {
        val h = host.trim()
        if (h.isEmpty()) return "未配置"
        val parts = h.split('.')
        return if (parts.size == 4) "${parts[0]}.***.***.${parts[3]}" else h
    }

    fun applyPairing(p: SandboxPairingPayload): ComputeSandboxConfig = copy(
        providerKind = SandboxProviderKind.SSH_TUNNEL_VPS,
        host = p.host,
        sshPort = p.sshPort,
        username = p.username,
        remoteDaemonPort = p.remoteDaemonPort,
        bearerToken = p.bearerToken,
        privateKeyPem = p.privateKeyPem,
        hostFingerprint = p.hostFingerprint,
        enabled = false,
        verified = false,
    )
}

/**
 * 本地加密存储 BYO-VPS 配置（Host / SSH Ed25519 私钥 / Bearer Token）：
 * 全部经 [KeyCipher]（AndroidKeyStore AES/GCM）加密后落盘至私有目录，绝不上传任何中心服务器。
 */
class ComputeSandboxStore(
    private val file: File,
    private val cipher: KeyCipher,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val lock = Any()
    private val _state = MutableStateFlow(readFromDisk())
    val state: StateFlow<ComputeSandboxConfig> = _state.asStateFlow()

    val current: ComputeSandboxConfig get() = _state.value

    fun isEnabledAndVerified(): Boolean {
        val cfg = _state.value
        return cfg.enabled && cfg.verified && cfg.providerKind != SandboxProviderKind.DISABLED
    }

    fun save(transform: (ComputeSandboxConfig) -> ComputeSandboxConfig): ComputeSandboxConfig {
        synchronized(lock) {
            val prev = _state.value
            var next = transform(prev).let {
                it.copy(defaultTimeoutSec = it.defaultTimeoutSec.coerceIn(5, 300))
            }
            if (next.connectionSignature() != prev.connectionSignature() && !next.verified) {
                next = next.copy(enabled = false, verified = false)
            }
            writeToDisk(next)
            _state.value = next
            return next
        }
    }

    fun markVerifiedAndEnable(
        candidate: ComputeSandboxConfig,
        isolationMode: String,
        freeMemMb: Long,
        checkedAtMs: Long = System.currentTimeMillis(),
        discoveredFingerprint: String? = null,
        preinstalledTools: List<String> = candidate.lastPreinstalledTools,
    ): ComputeSandboxConfig = save {
        candidate.copy(
            enabled = true,
            verified = true,
            hostFingerprint = candidate.hostFingerprint?.takeIf { it.isNotBlank() } ?: discoveredFingerprint,
            lastIsolationMode = isolationMode,
            lastFreeMemMb = freeMemMb,
            lastCheckedAtMs = checkedAtMs,
            lastPreinstalledTools = preinstalledTools.takeIf { t -> t.isNotEmpty() } ?: candidate.lastPreinstalledTools,
        )
    }

    fun setDisabled(): ComputeSandboxConfig = save {
        it.copy(enabled = false)
    }

    fun clear(): ComputeSandboxConfig = synchronized(lock) {
        val empty = ComputeSandboxConfig()
        if (file.exists()) {
            file.delete()
        }
        _state.value = empty
        empty
    }

    private fun readFromDisk(): ComputeSandboxConfig {
        if (!file.isFile) return ComputeSandboxConfig()
        return runCatching {
            val encrypted = file.readBytes()
            val plain = cipher.decrypt(encrypted)
            json.decodeFromString<ComputeSandboxConfig>(String(plain, StandardCharsets.UTF_8))
        }.getOrElse {
            ComputeSandboxConfig()
        }
    }

    private fun writeToDisk(cfg: ComputeSandboxConfig) {
        file.parentFile?.mkdirs()
        val plain = json.encodeToString(cfg).toByteArray(StandardCharsets.UTF_8)
        val encrypted = cipher.encrypt(plain)
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeBytes(encrypted)
        if (!tmp.renameTo(file)) {
            file.writeBytes(encrypted)
            tmp.delete()
        }
    }

    companion object {
        private const val KEY_ALIAS = "mika-compute-sandbox-keys"

        fun create(context: Context): ComputeSandboxStore {
            val file = File(File(context.filesDir, "compute_sandbox"), "config.enc")
            return ComputeSandboxStore(file, KeystoreKeyCipher(KEY_ALIAS))
        }
    }
}
