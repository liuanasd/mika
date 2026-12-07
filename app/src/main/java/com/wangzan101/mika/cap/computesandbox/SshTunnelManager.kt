package com.wangzan101.mika.cap.computesandbox

import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 轻量 SSH 本地端口转发隧道管理器（只做 `127.0.0.1:<localPort> -> 127.0.0.1:<remoteDaemonPort>` 转发）。
 * 严禁通过 SSH 执行任何宿主机 Shell 命令。
 */
class SshTunnelManager {
    private val mutex = Mutex()
    private var session: Session? = null
    private var localPort: Int = -1
    private var activeSignature: String = ""
    @Volatile
    var lastObservedFingerprint: String? = null
        private set

    fun isConnected(): Boolean = session?.isConnected == true && localPort > 0

    fun currentBaseUrlOrNull(): String? =
        if (isConnected()) "http://127.0.0.1:$localPort" else null

    suspend fun ensureConnected(config: ComputeSandboxConfig, forceReconnect: Boolean = false): String =
        mutex.withLock {
            val sig = config.connectionSignature()
            if (!forceReconnect && session?.isConnected == true && localPort > 0 && activeSignature == sig) {
                val alive = withContext(Dispatchers.IO) {
                    runCatching {
                        session?.sendKeepAliveMsg()
                        true
                    }.getOrDefault(false)
                }
                if (alive) {
                    return@withLock "http://127.0.0.1:$localPort"
                }
            }
            closeLocked()
            val port = withContext(Dispatchers.IO) {
                connectInternal(config)
            }
            activeSignature = sig
            localPort = port
            "http://127.0.0.1:$port"
        }

    suspend fun sendKeepAlive(): Boolean = mutex.withLock {
        val s = session ?: return@withLock false
        if (!s.isConnected) return@withLock false
        withContext(Dispatchers.IO) {
            runCatching {
                s.sendKeepAliveMsg()
                true
            }.getOrDefault(false)
        }
    }

    suspend fun invalidate() {
        mutex.withLock {
            closeLocked()
        }
    }

    fun closeNow() {
        runCatching { session?.disconnect() }
        session = null
        localPort = -1
        activeSignature = ""
    }

    private fun closeLocked() {
        runCatching { session?.disconnect() }
        session = null
        localPort = -1
        activeSignature = ""
    }

    private fun connectInternal(config: ComputeSandboxConfig): Int {
        val host = config.host.trim()
        val user = config.username.trim().ifEmpty { "aura-tunnel" }
        val keyBytes = config.privateKeyPem.trim().let { "$it\n" }.toByteArray(StandardCharsets.UTF_8)
        require(host.isNotEmpty()) { "未填写 VPS 主机地址" }
        require(config.privateKeyPem.contains("PRIVATE KEY")) { "SSH 私钥格式无效" }

        val jsch = JSch()
        configureEd25519ForJsch()

        var mismatchDetail: String? = null
        // Require an independently verified pin before any SSH connection or bearer-bearing probe.
        val expectedFp = requireNotNull(configuredFingerprint(config.hostFingerprint)) {
            "必须填写 VPS 的 SHA256 主机指纹，请通过可信的服务器控制台核对后重新配对"
        }
        jsch.hostKeyRepository = object : HostKeyRepository {
            override fun check(hostKeyHost: String?, key: ByteArray?): Int {
                if (key == null) return HostKeyRepository.NOT_INCLUDED
                val actualFp = sha256Fingerprint(key)
                lastObservedFingerprint = actualFp
                if (actualFp != expectedFp) {
                    mismatchDetail = "服务器主机指纹与配对信息不匹配（期望 $expectedFp，实际 $actualFp）"
                    return HostKeyRepository.CHANGED
                }
                return HostKeyRepository.OK
            }

            override fun add(hostkey: HostKey?, ui: UserInfo?) {}
            override fun remove(host: String?, type: String?) {}
            override fun remove(host: String?, type: String?, key: ByteArray?) {}
            override fun getKnownHostsRepositoryID(): String = "aura-memory-known-hosts"
            override fun getHostKey(): Array<HostKey> = emptyArray()
            override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
        }

        jsch.addIdentity("aura-tunnel", keyBytes, null, null)
        val s = jsch.getSession(user, host, config.sshPort.coerceIn(1, 65535))
        s.setConfig("StrictHostKeyChecking", "yes")
        s.setConfig(
            "server_host_key",
            "ssh-ed25519,rsa-sha2-512,rsa-sha2-256,ecdsa-sha2-nistp256,ssh-rsa",
        )
        s.setConfig("PreferredAuthentications", "publickey")
        s.setConfig("PubkeyAcceptedAlgorithms", "ssh-ed25519,rsa-sha2-512,rsa-sha2-256,ecdsa-sha2-nistp256")
        s.setConfig("SignatureEd25519", "com.jcraft.jsch.bc.SignatureEd25519")
        s.setConfig("KeyPairGenEdDSA", "com.jcraft.jsch.bc.KeyPairGenEdDSA")
        s.setConfig("XDH", "com.jcraft.jsch.bc.XDH")
        s.timeout = 20_000
        s.serverAliveInterval = 15_000
        s.serverAliveCountMax = 2

        try {
            s.connect(15_000)
            val assigned = s.setPortForwardingL("127.0.0.1", 0, "127.0.0.1", config.remoteDaemonPort)
            session = s
            return assigned
        } catch (t: Throwable) {
            runCatching { s.disconnect() }
            if (mismatchDetail != null) {
                throw IOException(mismatchDetail, t)
            }
            throw IOException(translateSshError(t, config), t)
        }
    }

    companion object {
        @Volatile
        private var jschConfigured = false

        private fun configureEd25519ForJsch() {
            if (jschConfigured) return
            synchronized(this) {
                if (jschConfigured) return
                // 仅写入 JSch 自身算法映射，避免改动全局 java.security.Security Provider 顺序
                runCatching {
                    Class.forName("com.jcraft.jsch.bc.SignatureEd25519")
                    JSch.setConfig("SignatureEd25519", "com.jcraft.jsch.bc.SignatureEd25519")
                    JSch.setConfig("KeyPairGenEdDSA", "com.jcraft.jsch.bc.KeyPairGenEdDSA")
                    JSch.setConfig("XDH", "com.jcraft.jsch.bc.XDH")
                }
                jschConfigured = true
            }
        }

        internal fun sha256Fingerprint(keyBytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(keyBytes)
            val b64 = Base64.getEncoder().withoutPadding().encodeToString(digest)
            return "SHA256:$b64"
        }

        internal fun configuredFingerprint(raw: String?): String? {
            val normalized = normalizeFingerprint(raw) ?: return null
            if (!normalized.startsWith("SHA256:")) return null
            val digest = runCatching { Base64.getDecoder().decode(normalized.removePrefix("SHA256:")) }.getOrNull()
            return normalized.takeIf { digest?.size == 32 }
        }

        internal fun normalizeFingerprint(raw: String?): String? {
            val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return if (s.startsWith("SHA256:", ignoreCase = false)) {
                "SHA256:" + s.removePrefix("SHA256:").trimEnd('=')
            } else {
                s.trimEnd('=')
            }
        }

        internal fun translateSshError(t: Throwable, config: ComputeSandboxConfig): String {
            val msg = (t.message ?: "").lowercase()
            return when {
                "auth fail" in msg || "userauth fail" in msg ->
                    "SSH 公钥认证被拒绝，请核对 VPS 上 aura-tunnel 的 authorized_keys 与配对私钥是否匹配"
                "hostkey" in msg || "fingerprint" in msg ->
                    "VPS 主机指纹校验失败，若重装过系统请重新运行 install.sh 并扫码配对"
                "econnrefused" in msg || "connection refused" in msg ->
                    "VPS SSH 端口(${config.sshPort})拒绝连接，请检查 sshd 状态与防火墙/安全组"
                "timed out" in msg || "timeout" in msg ->
                    "连接 VPS 超时(${config.host}:${config.sshPort})，请检查公网 IP、端口及网络连通性"
                "unknownhost" in msg || "unable to resolve" in msg ->
                    "无法解析 VPS 主机地址「${config.host}」"
                "portforwarding" in msg || "administratively prohibited" in msg ->
                    "SSH 端口转发被服务端拒绝，请检查 sshd_config 中 Match User aura-tunnel 的 PermitOpen 127.0.0.1:${config.remoteDaemonPort}"
                else -> "SSH 隧道连接失败：${t.message ?: t.javaClass.simpleName}"
            }
        }
    }
}
