package com.wangzan101.mika.cloud

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.wangzan101.mika.cloud.KnowledgeConsentBook.Row
import com.wangzan101.mika.cloud.KnowledgeConsentBook.State
import com.wangzan101.mika.core.cloud.CloudApi
import com.wangzan101.mika.core.cloud.KnowledgeChallenge
import com.wangzan101.mika.core.cloud.KnowledgeChoice
import com.wangzan101.mika.core.cloud.KnowledgePlanBinding
import com.wangzan101.mika.core.cloud.KnowledgePurpose
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Only the first frame may carry these optional requests. They are NOT permissions
 * to upload learning records. Replace this object with accepted(reply) before the
 * next frame. No data class, serialization, queue, diagnostic rendering or retries.
 */
internal class V2Consent(
    private val grants: List<Grant> = emptyList(),
    private val book: KnowledgeConsentBook? = null,
    headers: Map<KnowledgePurpose, String>? = null,
    val cancelled: Boolean = false,
) {
    internal class Grant(val challenge: KnowledgeChallenge, val row: Row)

    private val requested = headers != null
    private val proofs = AtomicReference(headers)
    val distillHeader: String? get() = proofs.get()?.get(KnowledgePurpose.DISTILL)
    val reuseHeader: String? get() = proofs.get()?.get(KnowledgePurpose.PRIVATE_REUSE)
    val learn = grants.any { it.challenge.purpose == KnowledgePurpose.DISTILL }
    val reuse = grants.any { it.challenge.purpose == KnowledgePurpose.PRIVATE_REUSE }
    val epoch = grants.firstOrNull()?.challenge?.plan?.learningEpoch ?: 0L

    /** No ACK on an HTTP error, lost response, duplicate/mismatched receipt or bare
     * server flag. A subsequent response may narrow the set but cannot revive it. */
    suspend fun accepted(response: JsonObject): V2Consent {
        val first = grants.firstOrNull() ?: return this
        val ledger = book ?: return V2Consent()
        if (requested && proofs.getAndSet(null) == null) return V2Consent()
        return try {
            if (response["task_id"] != JsonPrimitive(first.row.task)) return V2Consent()
            val acknowledged = if (requested) {
                check(response["step"] == JsonPrimitive(1))
                val receipts = response["knowledge_receipts"] as? JsonArray ?: return V2Consent()
                check(receipts.size in 1..grants.size)
                receipts.map { item ->
                    val ack = item as JsonObject
                    val grant = grants.single { ack["decision_id"] == JsonPrimitive(it.row.decision) }
                    grant.challenge.planReceipt(ack) // exact purpose, id, accepted, epoch and expiry
                    grant
                }.also { check(it.distinctBy { grant -> grant.row.purpose }.size == it.size) }
            } else grants
            val live = acknowledged.filter { grant ->
                val flag = if (grant.challenge.purpose == KnowledgePurpose.DISTILL) "learning_allowed" else "reuse_allowed"
                response[flag] == JsonPrimitive(true) && grant.row.expiresAt > System.currentTimeMillis() / 1000
            }
            if (requested) {
                for (grant in live) {
                    // The book only permits the exact UNCONFIRMED -> ACCEPTED transition.
                    ledger.write(grant.row.copy(state = State.ACCEPTED))
                }
            }
            val local = ledger.readFor(first.row.scope, first.row.task) ?: return V2Consent()
            V2Consent(live.filter { it.row.copy(state = State.ACCEPTED) in local }, ledger)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Leave a lost or unverifiable receipt withdrawable. Do not stop the normal task.
            V2Consent()
        }
    }
}

/** Optional, user-opened foreground review before the FIRST request for a fresh task.
 * There is no general yes/no learning switch: each purpose needs its own challenge
 * and the device's previously enrolled, per-use hardware key. */
internal class V2KnowledgeReview(
    val taskId: String,
    val scope: String,
    val packageName: String,
    val versionCode: String,
    private val signingDigest: String,
    private val goalDigest: String,
    private val book: KnowledgeConsentBook,
    private val api: CloudApi,
    private val valid: () -> Boolean,
) {
    private enum class Decision { SKIP, STOP, SUBMIT }
    private class Staged(val app: Context, val challenge: KnowledgeChallenge, val proof: ByteArray)
    private val staged = mutableMapOf<KnowledgePurpose, Staged>()
    private val selected = MutableStateFlow<Set<KnowledgePurpose>>(emptySet())
    val choices = selected.asStateFlow()
    private val busy = AtomicBoolean()
    private val awaiting = AtomicBoolean()
    private val decision = CompletableDeferred<Decision>()
    private val started = SystemClock.elapsedRealtime()
    private val learningEpoch = System.currentTimeMillis()

    private fun current() = SystemClock.elapsedRealtime() - started in 0L until 90_000L && valid()
    private fun active() = !decision.isCompleted && current()
    fun close() { decision.complete(Decision.SKIP) }
    fun stop() { decision.complete(Decision.STOP) }
    fun submit() {
        if (!busy.get() && active()) decision.complete(Decision.SUBMIT)
    }

    @Synchronized fun discard(purpose: KnowledgePurpose) {
        if (!active() || busy.get()) return
        staged.remove(purpose)?.proof?.fill(0)
        selected.value = staged.keys.toSet()
    }

    suspend fun authorize(activity: Activity, purpose: KnowledgePurpose): String {
        if (!busy.compareAndSet(false, true)) return "请先完成当前核对。"
        return try {
            if (Build.VERSION.SDK_INT < 31 || !active() || purpose == KnowledgePurpose.AUDIT_EXPORT ||
                purpose in selected.value) return "未授权，不影响本次执行。"
            val binding = KnowledgePlanBinding(packageName, signingDigest, goalDigest, learningEpoch)
            val client = api.restrictedTo(::active)
            if (book.readFor(scope, taskId)?.isEmpty() != true)
                return "无法确认本次记录，未签发新授权。"
            val signer = withContext(Dispatchers.IO) {
                if (!KnowledgePresence.targetMatches(activity, binding, versionCode)) null
                else KnowledgePresence.open(activity, scope)
            } ?: return "无法核验应用、已登记密钥或强生物识别，本项未授权。"
            val id = UUID.randomUUID().toString().replace("-", "")
            val challenge = withContext(Dispatchers.IO) {
                client.knowledgeChallenge(taskId, purpose, KnowledgeChoice.GRANT, signer.keyId, id,
                    versionCode, binding)
            }
            check(challenge.plan === binding && challenge.keyId == signer.keyId &&
                challenge.appPackage == packageName && challenge.appVersion == versionCode &&
                challenge.purpose == purpose && challenge.taskId == taskId && challenge.decisionId == id)
            fun fresh() = active() && challenge.challengeExpiresAt - System.currentTimeMillis() / 1000 in 1L..90L
            val proof = signer.sign(activity, challenge, ::fresh) ?: return "本项未授权。"
            try {
                currentCoroutineContext().ensureActive()
                synchronized(this) {
                    check(fresh() && purpose !in staged)
                    staged[purpose] = Staged(activity.applicationContext, challenge, proof.copyOf())
                    selected.value = staged.keys.toSet()
                }
                "本项已签字，随本次任务提交后再核对云端回执。"
            } finally { proof.fill(0) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            "未能核验本项授权，不影响普通执行。"
        } finally { busy.set(false) }
    }

    @Synchronized private fun clearProofs() {
        staged.values.forEach { it.proof.fill(0) }
        staged.clear()
        selected.value = emptySet()
    }

    suspend fun awaitConsent(): V2Consent {
        check(awaiting.compareAndSet(false, true))
        return try {
            val remaining = 90_000L - (SystemClock.elapsedRealtime() - started)
            when (withTimeoutOrNull(remaining) { decision.await() }) {
                Decision.STOP -> V2Consent(cancelled = true)
                Decision.SUBMIT -> withContext(Dispatchers.IO) { prepare() }
                else -> V2Consent()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            V2Consent()
        } finally {
            close()
            clearProofs()
        }
    }

    private suspend fun prepare(): V2Consent {
        if (Build.VERSION.SDK_INT < 31 || !current()) return V2Consent()
        val prepared = synchronized(this) { staged.values.toList() }
        val grants = mutableListOf<V2Consent.Grant>()
        val proofs = mutableMapOf<KnowledgePurpose, String>()
        for (item in prepared) {
            currentCoroutineContext().ensureActive()
            val challenge = item.challenge
            val binding = requireNotNull(challenge.plan)
            if (!current() || !KnowledgePresence.targetMatches(item.app, binding, versionCode))
                return V2Consent()
            val header = api.restrictedTo(::current).planKnowledgeHeader(challenge, item.proof)
            val row = Row(scope, taskId, challenge.purpose.name, challenge.decisionId, State.UNCONFIRMED,
                challenge.priorEpoch + 1, challenge.expiresAt, packageName, versionCode)
            book.write(row) // withdrawal locator must be durable BEFORE handing off any proof
            grants.add(V2Consent.Grant(challenge, row))
            proofs[challenge.purpose] = header
        }
        currentCoroutineContext().ensureActive()
        return if (current() && grants.isNotEmpty() && grants.all {
                it.challenge.challengeExpiresAt > System.currentTimeMillis() / 1000
            }) V2Consent(grants, book, proofs) else V2Consent()
    }
}
