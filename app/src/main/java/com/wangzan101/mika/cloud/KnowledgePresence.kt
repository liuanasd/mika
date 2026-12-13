package com.wangzan101.mika.cloud

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import androidx.annotation.RequiresApi
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.wangzan101.mika.core.cloud.GeneralExploreBoundary
import com.wangzan101.mika.core.cloud.KnowledgeChallenge
import com.wangzan101.mika.core.cloud.KnowledgeChoice
import com.wangzan101.mika.core.cloud.KnowledgePlanBinding
import com.wangzan101.mika.core.cloud.KnowledgePurpose
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.device.access.AppCategory
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

internal val KnowledgePurpose.explanation: String get() = when (this) {
    KnowledgePurpose.DISTILL -> "将本次脱敏步骤交给云端模型归纳"
    KnowledgePurpose.PRIVATE_REUSE -> "允许本人的已审核经验辅助本次任务，并允许今后经审核复用本次经验"
    KnowledgePurpose.AUDIT_EXPORT -> "允许导出本次脱敏记录供内部审核"
}

internal fun knowledgeDate(seconds: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(seconds * 1000L))

/** Sign exactly one server challenge. No alias supplied by UI/server, no raw sign API,
 * no generation, export, enrollment, password fallback or time-window authentication.
 * Local KeyInfo is a rejection filter; it cannot substitute for trusted server enrollment.
 */
@RequiresApi(31)
internal class KnowledgePresence private constructor(
    val keyId: String, private val authority: PrivateKey, private val publicKey: ECPublicKey,
) {
    private val spent = AtomicBoolean()

    suspend fun sign(
        activity: Activity,
        challenge: KnowledgeChallenge,
        valid: () -> Boolean,
    ): ByteArray? {
        if (challenge.keyId != keyId || !spent.compareAndSet(false, true) || !valid()) return null
        val op = withContext(Dispatchers.IO) {
            Signature.getInstance("SHA256withECDSA").apply { initSign(authority) }
        }
        val grant = challenge.choice == KnowledgeChoice.GRANT
        val exp = if (grant) "至 " + knowledgeDate(challenge.expiresAt) else "仅撤销本项，不撤回已外发内容"
        val accepted = withContext(Dispatchers.Main.immediate) {
            if (!valid() || !ready(activity)) return@withContext false
            suspendCancellableCoroutine<Boolean> { continuation ->
                val signal = CancellationSignal()
                val completed = AtomicBoolean()
                fun finish(result: Boolean) {
                    if (completed.compareAndSet(false, true) && continuation.isActive) continuation.resume(result)
                }
                continuation.invokeOnCancellation {
                    completed.set(true)
                    signal.cancel()
                }
                try {
                    val prompt = BiometricPrompt.Builder(activity)
                        .setTitle(if (grant) "仅授权本项用途" else "撤销本项用途")
                        .setSubtitle("任务尾号 " + challenge.taskId.takeLast(8) + " · " + challenge.appPackage)
                        .setDescription(challenge.purpose.explanation + "\n条款 v1 · " + exp)
                        .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                        .setConfirmationRequired(true)
                        .setNegativeButton("取消", activity.mainExecutor) { _, _ -> finish(false) }
                        .build()
                    if (!valid() || !continuation.isActive) finish(false)
                    else prompt.authenticate(BiometricPrompt.CryptoObject(op), signal, activity.mainExecutor,
                        object : BiometricPrompt.AuthenticationCallback() {
                            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = finish(false)
                            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                                finish(valid() && ready(activity) && result.authenticationType ==
                                    BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC &&
                                    result.cryptoObject?.signature === op)
                            }
                        })
                } catch (_: Exception) { signal.cancel(); finish(false) }
            }
        }
        if (!accepted || !valid()) return null
        currentCoroutineContext().ensureActive()
        return withContext(Dispatchers.IO) {
            if (!valid() || !ready(activity)) return@withContext null
            if (grant) {
                val binding = challenge.plan
                if (binding == null) {
                    if (challenge.appPackage != GeneralExploreBoundary.SETTINGS ||
                        settingsVersion(activity) != challenge.appVersion) return@withContext null
                } else if (!targetMatches(activity, binding, challenge.appVersion)) return@withContext null
            }
            val message = challenge.signingBytes()
            try {
                currentCoroutineContext().ensureActive()
                if (!valid()) return@withContext null
                op.update(message)
                val signed = op.sign()
                val checked = runCatching {
                    Signature.getInstance("SHA256withECDSA").run {
                        initVerify(publicKey)
                        update(message)
                        verify(signed)
                    }
                }.getOrDefault(false)
                if (checked && valid()) signed else { signed.fill(0); null }
            } finally { message.fill(0) }
        }
    }

    companion object {
        private const val STORE = "AndroidKeyStore"
        private const val ALIAS_PREFIX = "mika.knowledge.presence.v1."
        private val packageNamePattern = Regex("[a-zA-Z0-9][a-zA-Z0-9._+\\-]{0,39}")

        private fun ready(activity: Activity): Boolean {
            if (activity.isFinishing || activity.isDestroyed || activity.isInMultiWindowMode ||
                activity.isInPictureInPictureMode) return false
            if ((activity as? LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) != true)
                return false
            val lock = activity.getSystemService(KeyguardManager::class.java) ?: return false
            val biometrics = activity.getSystemService(BiometricManager::class.java) ?: return false
            return lock.isDeviceSecure && !lock.isDeviceLocked && !lock.isKeyguardLocked &&
                biometrics.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS
        }

        /** Exactly the same target/version convention as TaskRunCloud. Never ask for a device inventory. */
        fun settingsVersion(context: Context): String? = runCatching {
            val pm = context.packageManager
            val name = GeneralExploreBoundary.SETTINGS
            val app = pm.getApplicationInfo(name, 0)
            check(app.enabled && app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0)
            check(pm.checkSignatures(name, "android") == PackageManager.SIGNATURE_MATCH)
            val pkg = pm.getPackageInfo(name, 0)
            val version = pkg.versionName?.takeIf(packageNamePattern::matches)
                ?: pkg.longVersionCode.takeIf { it > 0 }?.toString()
            version?.takeIf { it.any { c -> c in '1'..'9' } }
        }.getOrNull()

        /** V2 binds a single actual installed app, its exact version code and current signer.
         * Re-read before challenge, after authentication and before handing off a grant.
         * A withdrawal deliberately does not depend on the app remaining installed.
         */
        fun targetMatches(context: Context, binding: KnowledgePlanBinding, version: String): Boolean = runCatching {
            val pkg = binding.appPackage
            val app = context.applicationContext as MikaApp
            val access = app.appAccess.current()
            check(pkg != app.packageName && access.available && access.denial(pkg) == null &&
                access.classifications[pkg]?.category != AppCategory.Finance)
            val pm = app.packageManager
            val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
            check(info.packageName == pkg && info.applicationInfo?.enabled == true &&
                info.longVersionCode > 0L && info.longVersionCode.toString() == version)
            if (pkg == GeneralExploreBoundary.SETTINGS) check(settingsVersion(app) != null)
            val cert = requireNotNull(info.signingInfo?.apkContentsSigners?.singleOrNull())
            val digest = MessageDigest.getInstance("SHA-256").digest(cert.toByteArray())
                .joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 255) }
            digest == binding.signingDigest
        }.getOrDefault(false)

        fun open(activity: Activity, scope: String, diagnostic: ((String) -> Unit)? = null): KnowledgePresence? = runCatching {
            fun requireProperty(value: Boolean, name: String) {
                if (!value) diagnostic?.invoke(name)
                check(value)
            }
            requireProperty(Build.VERSION.SDK_INT >= 31, "ANDROID_API")
            requireProperty(ready(activity), "BIOMETRIC_OR_FOREGROUND")
            requireProperty(Regex("[0-9a-f]{64}").matches(scope), "SCOPE_FORMAT")
            val alias = ALIAS_PREFIX + scope
            val store = KeyStore.getInstance(STORE).apply { load(null) }
            val privateKey = store.getKey(alias, null) as? PrivateKey ?: run {
                diagnostic?.invoke("PRIVATE_KEY_UNAVAILABLE")
                return null
            }
            val publicKey = store.getCertificate(alias)?.publicKey as? ECPublicKey ?: run {
                diagnostic?.invoke("PUBLIC_KEY_UNAVAILABLE")
                return null
            }
            requireProperty(privateKey.algorithm == KeyProperties.KEY_ALGORITHM_EC, "ALGORITHM")
            val info = KeyFactory.getInstance(privateKey.algorithm, STORE).getKeySpec(privateKey, KeyInfo::class.java)
            requireProperty(info.keystoreAlias == alias, "ALIAS")
            requireProperty(info.origin == KeyProperties.ORIGIN_GENERATED, "ORIGIN")
            requireProperty(info.keySize == 256, "KEY_SIZE")
            requireProperty(info.purposes == KeyProperties.PURPOSE_SIGN, "PURPOSE")
            requireProperty(info.digests.singleOrNull() == KeyProperties.DIGEST_SHA256, "DIGEST")
            requireProperty(info.securityLevel in setOf(KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT,
                KeyProperties.SECURITY_LEVEL_STRONGBOX), "SECURITY_LEVEL")
            requireProperty(info.isUserAuthenticationRequired, "AUTH_REQUIRED")
            requireProperty(info.isUserAuthenticationRequirementEnforcedBySecureHardware, "HARDWARE_AUTH")
            requireProperty(info.isInvalidatedByBiometricEnrollment, "BIOMETRIC_INVALIDATION")
            // Keystore2 in Android 16 projects absent AUTH_TIMEOUT as 0; older
            // KeyInfo reports -1. Reject any positive authorization window.
            // The independent registrar still requires attestation without tag 505.
            val authWindow = info.userAuthenticationValidityDurationSeconds
            requireProperty(authWindow == -1 || authWindow == 0, "AUTH_DURATION")
            requireProperty(info.userAuthenticationType == KeyProperties.AUTH_BIOMETRIC_STRONG, "AUTH_TYPE")
            val expected = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
                .getParameterSpec(ECParameterSpec::class.java)
            val actual = publicKey.params
            requireProperty(actual.curve == expected.curve && actual.generator == expected.generator &&
                actual.order == expected.order && actual.cofactor == expected.cofactor, "CURVE")
            val id = MessageDigest.getInstance("SHA-256").digest(publicKey.encoded)
                .joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 255) }
            KnowledgePresence(id, privateKey, publicKey)
        }.getOrNull()
    }
}
