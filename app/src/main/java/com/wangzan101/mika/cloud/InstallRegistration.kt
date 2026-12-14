package com.wangzan101.mika.cloud

import com.wangzan101.mika.core.cloud.CloudHttpError
import com.wangzan101.mika.core.model.ModelError
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One key per installation. Keep the domain and SPKI bytes in sync with Relay. */
internal fun installFingerprint(spki: ByteArray): String {
    require(spki.isNotEmpty())
    return MessageDigest.getInstance("SHA-256").apply { update("mika-install-spki-v1:".toByteArray()) }
        .digest(spki).joinToString("") { "%02x".format(it.toInt() and 255) }
}

/** Encrypt token and fingerprint as one record. No data-class toString containing credentials. */
internal class InstallCredential(val token: String, val fingerprint: String) {
    init {
        require(tokenFormat.matches(token) && fingerprintFormat.matches(fingerprint))
    }

    fun encode() = "v2:$fingerprint:$token".toByteArray()

    companion object {
        private val tokenFormat = Regex("[A-Za-z0-9_-]{43}")
        private val fingerprintFormat = Regex("[0-9a-f]{64}")

        fun decode(plaintext: ByteArray, legacyFingerprint: () -> String): InstallCredential {
            val value = plaintext.decodeToString()
            // VC88 stored only the encrypted token. Retain its original binding on OTA.
            if (tokenFormat.matches(value)) return InstallCredential(value, legacyFingerprint())
            val parts = value.split(':', limit = 3)
            require(parts.size == 3 && parts[0] == "v2")
            return InstallCredential(parts[2], parts[1])
        }
    }
}

/** A concurrent UI refresh must not invalidate the in-flight single-use nonce or retry its failure. */
internal class RegistrationLane {
    private val mutex = Mutex()
    @Volatile private var generation = Any()

    suspend fun run(block: suspend () -> Unit) {
        val observed = generation
        mutex.withLock {
            if (observed !== generation) return
            block()
            generation = Any() // cancellation does not suppress a waiting caller
        }
    }
}

internal class RegistrationFailure(val code: String) : Exception()

internal inline fun <T> registrationStep(code: String, action: () -> T): T = try {
    action()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    throw RegistrationFailure(code)
}

private val registrationCodes = setOf(
    "INVALID_DEVICE_KEY", "INVALID_CHALLENGE", "INVALID_REGISTRATION", "CHALLENGE_EXPIRED",
    "CHALLENGE_CONSUMED", "SIGNATURE_INVALID", "DEVICE_FINGERPRINT_BOUND", "DEVICE_KEY_BOUND",
    "RATE_LIMITED", "CONTROL_STORAGE_UNAVAILABLE", "CLIENT_UPDATE_REQUIRED",
)

internal fun registrationError(error: Exception): String = when (error) {
    is CancellationException -> throw error
    is RegistrationFailure -> error.code
    is CloudHttpError -> {
        val status = error.status.takeIf { it in 100..599 } ?: 502
        val code = error.code.takeIf(registrationCodes::contains) ?: "REQUEST_FAILED"
        "REGISTER_HTTP_${status}_$code"
    }
    is IOException, is ModelError.Network, is ModelError.Proxy -> "REGISTER_NETWORK_FAILED"
    else -> "REGISTER_INVALID_RESPONSE"
}

private val registerHttp = Regex("REGISTER_HTTP_([1-5][0-9]{2})_([A-Z_]+)")

internal fun registrationMessage(code: String): String? = when (code) {
    "REGISTER_NETWORK_FAILED" -> "设备注册失败（NETWORK_FAILED），请检查网络后重新连接。"
    "REGISTER_KEYSTORE_FAILED" -> "无法使用本机安全密钥（KEYSTORE_FAILED），请解锁手机后重新连接。"
    "REGISTER_STORAGE_FAILED" -> "无法读写本机加密凭据（STORAGE_FAILED），请检查存储空间后重新连接。"
    "REGISTER_INVALID_RESPONSE" -> "设备注册响应无效（INVALID_RESPONSE），请稍后重新连接。"
    else -> registerHttp.matchEntire(code)?.let { match ->
        val status = match.groupValues[1]
        val reason = match.groupValues[2].takeIf(registrationCodes::contains) ?: "REQUEST_FAILED"
        val hint = when (status) {
            "429" -> "注册请求过于频繁，请稍后重新连接。"
            "409" -> "设备绑定冲突，请核对设备授权后重新连接。"
            else -> "请稍后重新连接。"
        }
        "设备注册失败（HTTP $status · $reason），$hint"
    }
}
