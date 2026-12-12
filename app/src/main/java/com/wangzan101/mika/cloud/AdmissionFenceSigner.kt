package com.wangzan101.mika.cloud

import android.os.Build
import android.os.SystemClock
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import androidx.annotation.RequiresApi
import com.wangzan101.mika.core.cloud.CloudApi
import com.wangzan101.mika.core.cloud.CloudAssignment
import com.wangzan101.mika.core.cloud.CloudFenceSession
import com.wangzan101.mika.core.cloud.GeneralExploreBoundary
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** One narrow predicate at claim publication, continuous execution and proof scope. */
internal fun CloudAssignment.isOwnSettingsRead(): Boolean {
    val pkg = GeneralExploreBoundary.SETTINGS
    return status == "RUNNING" && !workflow.scopedV3 && workflow.systemPrompt == "CLOUD_MANAGED" &&
        workflow.rules.isEmpty() && workflow.scope.allowedPackages == setOf(pkg) &&
        workflow.preconditions.targetPackage == pkg && workflow.completion.postconditions.packageName == pkg &&
        (workflow.executionPolicy == null && workflow.id == "system_device_info" ||
            workflow.id == GeneralExploreBoundary.ID && workflow.executionPolicy?.profile == GeneralExploreBoundary.PROFILE)
}

/**
 * Optional, non-interactive proof of ONE fact: a live Settings claim has its
 * own committed local re-admission block. No enrollment, arbitrary signing,
 * knowledge authority, proof of user intent or proof of native quiescence.
 *
 * All key and disk accesses run on IO outside MikaCloudRuntime's monitor.
 */
internal class AdmissionFenceSigner private constructor(
    private val ownerScope: String, val session: CloudFenceSession,
    private val privateKey: PrivateKey, private val publicKey: ECPublicKey,
) {
    fun binding(taskId: String) = session.localBinding(taskId, ownerScope)

    suspend fun acknowledge(
        client: CloudApi,
        taskId: String,
        ledger: CloudStopFence,
        sameClaim: () -> Boolean,
    ) {
        val binding = binding(taskId)
        fun durable() = sameClaim() && ledger.canProve(taskId, binding) && sameClaim()
        // Even if STOP races a disk write, don't delay the RAM latch, task cancel
        // request or UI. A lost or slow commit can only lose the optional proof.
        withTimeoutOrNull(4_000L) {
            ledger.revision.first { !sameClaim() || durable() }
        } ?: return
        if (!durable()) return
        val start = SystemClock.elapsedRealtime()
        val challenge = client.stopChallenge(taskId, session)
        fun valid() = sameClaim() && challenge.session === session && challenge.taskId == taskId &&
            challenge.fresh() && SystemClock.elapsedRealtime() - start in 0L until 30_000L
        if (!valid() || !durable()) return
        currentCoroutineContext().ensureActive()
        val body = challenge.signingBytes()
        try {
            val engine = Signature.getInstance("SHA256withECDSA")
            engine.initSign(privateKey)
            engine.update(body)
            if (!valid() || !durable()) return
            val signature = engine.sign()
            try {
                currentCoroutineContext().ensureActive()
                val verified = Signature.getInstance("SHA256withECDSA").run {
                    initVerify(publicKey)
                    update(body)
                    verify(signature)
                }
                if (!verified || !valid() || !durable()) return
                val ack = client.restrictedTo(::valid).sendAdmissionProof(challenge, signature)
                if (ack.taskId == taskId && valid() && durable()) ledger.recordProof(ack, binding)
            } finally { signature.fill(0) }
        } finally { body.fill(0) }
    }

    companion object {
        // Runtime incarnation only. Not a hardware serial, OS boot attestation
        // or replacement for a v2 service epoch. Never restored across a crash.
        private val boot by lazy { randomId() }
        private fun randomId() = UUID.randomUUID().toString().replace("-", "")
        private const val STORE = "AndroidKeyStore"
        private const val PREFIX = "mika.stop.fence.v1."

        fun open(owner: String): AdmissionFenceSigner? {
            if (Build.VERSION.SDK_INT < 31) return null
            val scope = CloudReceiptHistory.scopeKey(owner) ?: return null
            return runCatching { load(scope) }.getOrNull()
        }

        @RequiresApi(31)
        private fun load(scope: String): AdmissionFenceSigner {
            val alias = PREFIX + scope
            val keys = KeyStore.getInstance(STORE).apply { load(null) }
            val privateKey = keys.getKey(alias, null) as PrivateKey
            val publicKey = requireNotNull(keys.getCertificate(alias)).publicKey as ECPublicKey
            val knowledgeKey = keys.getCertificate("mika.knowledge.presence.v1." + scope)?.publicKey
            check(knowledgeKey == null || !MessageDigest.isEqual(knowledgeKey.encoded, publicKey.encoded))
            check(privateKey.algorithm == KeyProperties.KEY_ALGORITHM_EC)
            val info = KeyFactory.getInstance(privateKey.algorithm, STORE).getKeySpec(privateKey, KeyInfo::class.java)
            check(info.keystoreAlias == alias && info.origin == KeyProperties.ORIGIN_GENERATED &&
                info.keySize == 256 && info.purposes == KeyProperties.PURPOSE_SIGN &&
                info.digests.singleOrNull() == KeyProperties.DIGEST_SHA256 &&
                info.securityLevel in setOf(KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT, KeyProperties.SECURITY_LEVEL_STRONGBOX) &&
                !info.isUserAuthenticationRequired && !info.isUserConfirmationRequired && !info.isTrustedUserPresenceRequired)
            val expected = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
                .getParameterSpec(ECParameterSpec::class.java)
            val actual = publicKey.params
            check(actual.curve == expected.curve && actual.generator == expected.generator &&
                actual.order == expected.order && actual.cofactor == expected.cofactor)
            val keyId = MessageDigest.getInstance("SHA-256").digest(publicKey.encoded)
                .joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 255) }
            return AdmissionFenceSigner(scope, CloudFenceSession(boot, randomId(), keyId), privateKey, publicKey)
        }
    }
}
