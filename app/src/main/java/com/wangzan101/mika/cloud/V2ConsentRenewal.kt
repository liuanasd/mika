package com.wangzan101.mika.cloud

import android.app.Activity
import android.os.Build
import android.util.Base64
import androidx.annotation.RequiresApi
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.cloud.KnowledgePlanBinding
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** An ordinary steering command grants nothing. This optional, same-target
 * renewal is bound to the current server checkpoint, task and changed goal. */
internal class V2ConsentRenewal(
    private val app: MikaApp,
    private val scope: String,
    val task: String,
    val target: PlanApp,
    val revision: Int,
    private val checkpoint: String,
    private val original: String,
    val addition: String,
    val consent: V2Consent,
    private val valid: () -> Boolean,
) {
    private val expires = System.currentTimeMillis() / 1000 + 75
    private val result = CompletableDeferred<JsonObject?>()
    private val signatures = mutableMapOf<String, JsonPrimitive>()

    fun close() { result.complete(null) }

    suspend fun await(): JsonObject? = withTimeoutOrNull(60_000) { result.await() }

    fun submit() {
        if (fresh() && signatures.isNotEmpty())
            result.complete(JsonObject(signatures.toMap() + ("renew_until" to JsonPrimitive(expires))))
    }

    private fun fresh() = valid() && !result.isCompleted && app.cloud.consentScope == scope &&
        expires - System.currentTimeMillis() / 1000 in 1L..75L

    @RequiresApi(31)
    suspend fun approve(activity: Activity, learn: Boolean): Boolean {
        return try {
            check(fresh() && (if (learn) consent.learn else consent.reuse))
            val purpose = if (learn) "distill" else "private_reuse"
            val rom = V2RomFamily.current ?: return false
            val binding = KnowledgePlanBinding(target.pkg, target.signer, planHash(original.toByteArray()), consent.epoch)
            val (keyId, op) = withContext(Dispatchers.IO) {
                check(KnowledgePresence.targetMatches(activity, binding, target.version))
                val key = requireNotNull(KnowledgePresence.open(activity, scope))
                val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                val authority = store.getKey("mika.knowledge.presence.v1." + scope, null) as PrivateKey
                key.keyId to Signature.getInstance("SHA256withECDSA").apply { initSign(authority) }
            }
            check(fresh() && KnowledgeEnrollment.authenticate(activity, op,
                if (learn) "允许修订后的任务参与脱敏归纳" else "允许修订后的任务复用个人经验",
                "任务尾号 " + task.takeLast(8) + " · v" + revision + " · " + target.pkg))
            val proof = withContext(Dispatchers.IO) {
                check(fresh() && KnowledgePresence.open(activity, scope)?.keyId == keyId &&
                    KnowledgePresence.targetMatches(activity, binding, target.version))
                val message = listOf("mika/knowledge/revision/v1",task,checkpoint,revision.toString(),purpose,keyId,
                    target.pkg,target.version,target.signer,target.systemApp.toString(),rom,Build.VERSION.SDK_INT.toString(),
                    consent.epoch.toString(),planHash(original.toByteArray()),planHash(addition.toByteArray()),expires.toString())
                    .joinToString("\n")
                op.update(message.toByteArray())
                op.sign()
            }
            try {
                check(fresh())
                signatures[if (learn) "renew_distill" else "renew_reuse"] =
                    JsonPrimitive(Base64.encodeToString(proof, Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING))
                true
            } finally { proof.fill(0) }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { false }
    }
}
