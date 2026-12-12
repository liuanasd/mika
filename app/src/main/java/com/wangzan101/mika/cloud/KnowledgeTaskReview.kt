package com.wangzan101.mika.cloud

import android.app.Activity
import android.os.Build
import android.os.SystemClock
import com.wangzan101.mika.core.cloud.CloudApi
import com.wangzan101.mika.core.cloud.GeneralExploreBoundary
import com.wangzan101.mika.core.cloud.KnowledgeChoice
import com.wangzan101.mika.core.cloud.KnowledgePurpose
import com.wangzan101.mika.cloud.KnowledgeConsentBook.Row
import com.wangzan101.mika.cloud.KnowledgeConsentBook.State
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** One local, foreground review, either before a NEW queued claim or for withdrawal.
 * This object never accepts a server-supplied UI command or returns an execution permission.
 */
internal class KnowledgeTaskReview(
    val taskId: String,
    val scope: String,
    val newTask: Boolean,
    private val book: KnowledgeConsentBook,
    private val transport: CloudApi?,
    private val scopeCurrent: () -> Boolean,
    private val canRequest: () -> Boolean,
) {
    private val done = CompletableDeferred<Unit>()
    private val busy = AtomicBoolean()
    private val until = SystemClock.elapsedRealtime() + 90_000
    fun close() { done.complete(Unit) }
    suspend fun waitForClose() {
        withTimeoutOrNull(90_000L) { done.await() }
    }
    private fun valid() = !done.isCompleted && SystemClock.elapsedRealtime() < until && scopeCurrent()

    suspend fun decide(activity: Activity, purpose: KnowledgePurpose, choice: KnowledgeChoice): String {
        if (!busy.compareAndSet(false, true)) return "请先完成当前核对。"
        val grant = choice == KnowledgeChoice.GRANT
        var recorded = false
        return try {
            if (!valid()) return "任务或账户已变化，未提交。"
            val prior = book.readFor(scope, taskId) ?: return "本机记录不可读取，不签发授权。"
            val previous = prior.singleOrNull { it.purpose == purpose.name }
            if (grant && (!newTask || previous != null)) return "仅可为新任务单独授权一次。"
            val id = UUID.randomUUID().toString().replace("-", "")
            val pending = if (grant) null else {
                if (previous == null || previous.state == State.REVOKED) return "未找到本机可撤销记录。"
                // Local opt-out precedes any network, user-presence or device capability check.
                // It never asserts that an earlier request reached or was withdrawn at Relay.
                previous.copy(state = State.REVOKE_PENDING, decision = id).also {
                    withContext(NonCancellable) { book.write(it) }
                    recorded = true
                }
            }
            val pendingText = if (grant) "未授权，可直接执行任务。" else
                "撤销待云端确认。请联网后在「我的」重新验证，已外发内容无法收回。"
            if (Build.VERSION.SDK_INT < 31 || transport == null || !valid() || !canRequest()) return pendingText
            val client = transport.restrictedTo { valid() && canRequest() }
            val signer = withContext(Dispatchers.IO) { KnowledgePresence.open(activity, scope) }
                ?: return "缺少已登记的逐次验证密钥或强生物识别。$pendingText"
            val liveVersion = if (grant) withContext(Dispatchers.IO) { KnowledgePresence.settingsVersion(activity) }
                ?: return "无法核对系统设置版本。$pendingText" else null
            if (!valid()) return pendingText
            val started = SystemClock.elapsedRealtime()
            val challenge = withContext(Dispatchers.IO) {
                client.knowledgeChallenge(taskId, purpose, choice, signer.keyId, id, liveVersion)
            }
            val now = System.currentTimeMillis() / 1000
            require(challenge.keyId == signer.keyId && challenge.taskId == taskId && challenge.purpose == purpose &&
                challenge.decisionId == id && challenge.choice == choice && challenge.termsVersion == 1 &&
                challenge.appPackage == (pending?.appPackage ?: GeneralExploreBoundary.SETTINGS) &&
                challenge.priorEpoch == (if (grant) 0L else 1L) &&
                challenge.challengeExpiresAt - now in 1L..90L)
            if (grant) {
                require(challenge.appVersion == liveVersion && challenge.expiresAt == challenge.challengeExpiresAt + 604710L)
            } else {
                val withdrawal = requireNotNull(pending)
                require(challenge.expiresAt == 0L && challenge.priorEpoch >= withdrawal.epoch)
                withdrawal.targetVersion?.let { require(it == challenge.appVersion) }
            }
            fun fresh(): Boolean = valid() && canRequest() &&
                SystemClock.elapsedRealtime() - started in 0L until 90_000L &&
                challenge.challengeExpiresAt - System.currentTimeMillis() / 1000 in 1L..90L
            val signed = signer.sign(activity, challenge, ::fresh) ?: return pendingText
            try {
                currentCoroutineContext().ensureActive()
                if (!fresh()) return pendingText
                val record = pending ?: Row(scope, taskId, purpose.name, id, State.UNCONFIRMED,
                    challenge.priorEpoch + 1, challenge.expiresAt).also {
                    // A lost reply is neither "off" nor "on": persist a withdrawal locator FIRST.
                    book.write(it)
                    recorded = true
                }
                currentCoroutineContext().ensureActive()
                check(fresh())
                val ack = withContext(Dispatchers.IO) {
                    client.restrictedTo(::fresh).submitKnowledgeDecision(challenge, signed)
                }
                // M2 validates the authenticated receipt. Never enable anything on HTTP status alone.
                check(ack.purpose == purpose && ack.decisionId == id && ack.epoch == challenge.priorEpoch + 1 &&
                    ack.expiresAt == challenge.expiresAt && valid() && canRequest())
                book.write(record.copy(state = if (grant) State.ACCEPTED else State.REVOKED,
                    epoch = ack.epoch, expiresAt = ack.expiresAt))
                if (grant) "已收到该用途的授权回执。" else "云端已确认撤销；不能收回此前已外发内容。"
            } finally { signed.fill(0) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            when {
                recorded && grant -> "授权结果未确认，请在「我的」核对或撤销。"
                recorded -> "撤销待云端确认，请在「我的」重新验证。"
                !grant -> "未能记录撤销，请勿当作撤销成功。"
                else -> "未获得授权，不影响普通任务。"
            }
        } finally {
            busy.set(false)
        }
    }
}
