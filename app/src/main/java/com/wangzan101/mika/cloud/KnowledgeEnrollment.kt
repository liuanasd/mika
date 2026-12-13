package com.wangzan101.mika.cloud

import android.app.Activity
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.annotation.RequiresApi
import com.wangzan101.mika.MikaApp
import java.io.File
import java.io.FileOutputStream
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Dev-only offline, opt-in key ceremony. No consent or activation API.
 * Operator transfers the nonce and public proof through the app-private
 * no-backup directory. Never expose a key, arbitrary message or certificate
 * chain to the Planner, clipboard, app log, shared files or network. */
@RequiresApi(31)
internal object KnowledgeEnrollment {
    private val busy = AtomicBoolean()
    private enum class Diagnostic {
        PRECHECK, KEYSTORE_GENERATE, HARDWARE_PROPERTIES, SIGN_INIT, PROMPT, PROOF, COMPLETE
    }

    // Dev enrollment can report only enums and public Android error numbers.
    // Never pass an exception message, cause object, scope, alias or ticket to logcat.
    private fun failureCode(error: Throwable): String {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            var cause: Throwable? = error
            repeat(5) {
                val next = cause
                if (next is android.security.KeyStoreException) return "KEYSTORE_" + next.numericErrorCode
                cause = next?.cause
            }
        }
        return when (error) {
            is java.security.ProviderException -> "PROVIDER"
            is java.security.InvalidKeyException -> "INVALID_KEY"
            is java.security.InvalidAlgorithmParameterException -> "INVALID_PARAMETER"
            is SecurityException -> "SECURITY"
            is IllegalStateException -> "CHECK_FAILED"
            else -> "OTHER"
        }
    }

    private fun diagnostic(stage: Diagnostic, result: String) {
        android.util.Log.i("MikaKnowledgeEnroll", "stage=${stage.name} result=$result")
    }

    suspend fun prepare(activity: Activity, app: MikaApp, scope: String): String {
        if (!busy.compareAndSet(false, true)) return "正在登记。"
        var checkpoint = Diagnostic.PRECHECK
        var generated = false
        var completed = false
        val alias = "mika.knowledge.presence.v1." + scope
        val input = File(app.noBackupFilesDir, "knowledge.ticket")
        val output = File(app.noBackupFilesDir, "knowledge.proof")
        var outputCreated = false
        var stage = "请检查独立登记单、有效期与当前设备。"
        return try {
            check(app.packageName == "com.wangzan101.mika.dev" &&
                (app.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0)
            check(scope == app.cloud.consentScope && Regex("[0-9a-f]{64}").matches(scope))
            stage = "无法安全读取本机登记单，请核对私有文件。"
            val ticket = withContext(Dispatchers.IO) {
                // Resolve only the OS-owned parent alias; never follow a ticket symlink.
                val trusted = app.noBackupFilesDir.canonicalFile
                val leaf = File(trusted, input.name)
                check(leaf.canonicalFile == leaf && leaf.isFile)
                val flags = android.system.OsConstants.O_RDONLY or android.system.OsConstants.O_NOFOLLOW or
                    android.system.OsConstants.O_NONBLOCK
                val fd = android.system.Os.open(leaf.path, flags, 0)
                try {
                    val stat = android.system.Os.fstat(fd)
                    check(android.system.OsConstants.S_ISREG(stat.st_mode) &&
                        stat.st_uid == android.os.Process.myUid() && stat.st_size in 1L..300L)
                    val bytes = ByteArray(stat.st_size.toInt())
                    var offset = 0
                    while (offset < bytes.size) {
                        val count = android.system.Os.read(fd, bytes, offset, bytes.size - offset)
                        check(count > 0)
                        offset += count
                    }
                    check(android.system.Os.read(fd, ByteArray(1), 0, 1) == 0)
                    bytes.toString(Charsets.US_ASCII).trim()
                } finally {
                    android.system.Os.close(fd)
                }
            }
            stage = "登记单格式、设备绑定或有效期不符，请检查设备时间。"
            check(app.cloud.acceptsEnrollmentTicket(ticket))
            stage = "请在全屏前台打开 Mika 后重新登记。"
            fun current() = app.cloud.consentScope == scope && app.cloud.acceptsEnrollmentTicket(ticket) &&
                !activity.isFinishing && !activity.isDestroyed && !activity.isInMultiWindowMode && !activity.isInPictureInPictureMode
            check(current())
            val nonce = MessageDigest.getInstance("SHA-256").digest(ticket.toByteArray())
            stage = "请检查旧密钥或上次回执；不会覆盖已有密钥。"
            val store = withContext(Dispatchers.IO) { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }
            check(!output.exists() && !store.containsAlias(alias))
            stage = "无法生成硬件证明，请检查系统强生物识别与硬件证明服务。"
            checkpoint = Diagnostic.KEYSTORE_GENERATE
            diagnostic(checkpoint, "START")
            val op = withContext(Dispatchers.IO) {
                val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setAttestationChallenge(nonce)
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .setUserAuthenticationRequired(true)
                    .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
                    .setInvalidatedByBiometricEnrollment(true)
                    .build()
                val pair = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").run {
                    initialize(spec)
                    generateKeyPair()
                }
                generated = true
                diagnostic(checkpoint, "OK")
                checkpoint = Diagnostic.HARDWARE_PROPERTIES
                check(KnowledgePresence.open(activity, scope) { diagnostic(checkpoint, it) } != null)
                diagnostic(checkpoint, "OK")
                checkpoint = Diagnostic.SIGN_INIT
                Signature.getInstance("SHA256withECDSA").apply { initSign(pair.private) }
                    .also { diagnostic(checkpoint, "OK") }
            }
            stage = "未确认强生物识别，未登记。"
            checkpoint = Diagnostic.PROMPT
            diagnostic(checkpoint, "REQUEST")
            check(current() && authenticate(activity, op, resultCode = { diagnostic(Diagnostic.PROMPT, it) }) && current())
            checkpoint = Diagnostic.PROOF
            stage = "未生成完整证明，未登记。"
            withContext(Dispatchers.IO + NonCancellable) {
                check(current() && KnowledgePresence.open(activity, scope) != null)
                op.update(("mika/knowledge/enroll/v1:" + planHash(ticket.toByteArray())).toByteArray())
                val proof = op.sign()
                val certs = requireNotNull(store.getCertificateChain(alias))
                check(certs.size in 2..8)
                val body = JSONObject().put("Proof", Base64.encodeToString(proof, Base64.NO_WRAP))
                    .put("Chain", JSONArray(certs.map { Base64.encodeToString(it.encoded, Base64.NO_WRAP) }))
                    .toString().toByteArray()
                check(body.size < 60000 && current() && output.createNewFile())
                outputCreated = true
                FileOutputStream(output).use { it.write(body); it.fd.sync() }
                completed = true
                diagnostic(Diagnostic.COMPLETE, "OK")
                input.delete()
            }
            "证明已生成，等待独立登记核验。未授权学习。"
        } catch (e: CancellationException) {
            throw e
        } catch (error: Exception) {
            val code = failureCode(error)
            diagnostic(checkpoint, code)
            "$stage [${checkpoint.name}/$code]"
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                if (!completed && generated) runCatching {
                    KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
                }
                if (!completed && outputCreated) output.delete()
                busy.set(false)
            }
        }
    }

    internal suspend fun authenticate(activity: Activity, op: Signature,
        title: String = "登记本机学习验证密钥",
        description: String = "仅向独立登记工具提供应用和硬件密钥证明。每次学习或复用仍需单独授权。",
        resultCode: (String) -> Unit = {}) =
        suspendCancellableCoroutine<Boolean> { cont ->
            val signal = CancellationSignal()
            val done = AtomicBoolean()
            fun finish(ok: Boolean) {
                if (done.compareAndSet(false, true) && cont.isActive) cont.resume(ok)
            }
            cont.invokeOnCancellation { signal.cancel() }
            BiometricPrompt.Builder(activity).setTitle(title)
                .setDescription(description)
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                .setConfirmationRequired(true).setNegativeButton("取消", activity.mainExecutor) { _, _ -> finish(false) }
                .build().authenticate(BiometricPrompt.CryptoObject(op), signal, activity.mainExecutor,
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                            resultCode("BIOMETRIC_" + errorCode)
                            finish(false)
                        }
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) =
                            finish(result.authenticationType == BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC &&
                                result.cryptoObject?.signature === op)
                    })
        }
}
