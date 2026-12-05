package com.wangzan101.mika.core.cap.computesandbox

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

data class SandboxPairingPayload(
    val host: String,
    val sshPort: Int = 22,
    val username: String = "aura-tunnel",
    val remoteDaemonPort: Int = 18765,
    val bearerToken: String,
    val privateKeyPem: String,
    val hostFingerprint: String? = null,
)

/**
 * 解析/编码 `aura-sandbox://v1?...` 配对串（支持 `kz` gzip+base64url 与 `k` base64url 两种私钥编码）。
 */
object SandboxPairingUri {
    const val SCHEME = "aura-sandbox"

    fun parse(raw: String): Result<SandboxPairingPayload> = runCatching {
        val trimmed = raw.trim()
        require(trimmed.startsWith("$SCHEME://", ignoreCase = true)) {
            "配对串格式不正确，需以 $SCHEME:// 开头"
        }
        val uri = URI(trimmed)
        val params = parseQuery(uri.rawQuery ?: "")
        val host = params["h"]?.trim().orEmpty()
        require(host.isNotEmpty()) { "配对串缺少 VPS 主机地址 (h)" }

        val sshPort = params["p"]?.toIntOrNull() ?: 22
        require(sshPort in 1..65535) { "SSH 端口超出有效范围 (1-65535)" }

        val username = params["u"]?.trim().takeIf { !it.isNullOrEmpty() } ?: "aura-tunnel"
        val remotePort = params["rp"]?.toIntOrNull() ?: 18765
        require(remotePort in 1..65535) { "沙盒守护端口超出有效范围 (1-65535)" }

        val token = params["t"]?.trim().orEmpty()
        require(token.length >= 16) { "配对串缺少有效的 Bearer Token (t)" }

        val privateKeyPem = when {
            !params["kz"].isNullOrBlank() -> decodeGzipBase64Url(params.getValue("kz"))
            !params["k"].isNullOrBlank() -> decodeBase64Url(params.getValue("k"))
            else -> throw IllegalArgumentException("配对串缺少 SSH 私钥参数 (kz/k)")
        }.trim()
        require("PRIVATE KEY" in privateKeyPem) { "SSH 私钥内容格式无效" }

        val fp = params["fp"]?.trim()?.takeIf { it.isNotEmpty() }
        SandboxPairingPayload(
            host = host,
            sshPort = sshPort,
            username = username,
            remoteDaemonPort = remotePort,
            bearerToken = token,
            privateKeyPem = privateKeyPem + "\n",
            hostFingerprint = fp,
        )
    }

    fun encode(payload: SandboxPairingPayload): String {
        val compressed = ByteArrayOutputStream().use { bos ->
            GZIPOutputStream(bos).use { gz ->
                gz.write(payload.privateKeyPem.toByteArray(StandardCharsets.UTF_8))
            }
            bos.toByteArray()
        }
        val kz = Base64.getUrlEncoder().withoutPadding().encodeToString(compressed)
        val fields = linkedMapOf(
            "h" to payload.host,
            "p" to payload.sshPort.toString(),
            "u" to payload.username,
            "rp" to payload.remoteDaemonPort.toString(),
            "t" to payload.bearerToken,
            "kz" to kz,
        )
        payload.hostFingerprint?.takeIf { it.isNotBlank() }?.let { fields["fp"] = it }
        val query = fields.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        return "$SCHEME://v1?$query"
    }

    private fun parseQuery(rawQuery: String): Map<String, String> {
        if (rawQuery.isBlank()) return emptyMap()
        val out = linkedMapOf<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val idx = pair.indexOf('=')
            val k = URLDecoder.decode(if (idx >= 0) pair.substring(0, idx) else pair, "UTF-8")
            val v = URLDecoder.decode(if (idx >= 0) pair.substring(idx + 1) else "", "UTF-8")
            out[k] = v
        }
        return out
    }

    private fun decodeBase64Url(s: String): String {
        val padded = padBase64Url(s)
        val bytes = Base64.getUrlDecoder().decode(padded)
        return String(bytes, StandardCharsets.UTF_8)
    }

    private fun decodeGzipBase64Url(s: String): String {
        val padded = padBase64Url(s)
        val compressed = Base64.getUrlDecoder().decode(padded)
        return GZIPInputStream(ByteArrayInputStream(compressed)).use { gz ->
            String(gz.readBytes(), StandardCharsets.UTF_8)
        }
    }

    private fun padBase64Url(raw: String): String {
        val clean = raw.trim().replace('+', '-').replace('/', '_')
        val mod = clean.length % 4
        return if (mod == 0) clean else clean + "=".repeat(4 - mod)
    }
}
