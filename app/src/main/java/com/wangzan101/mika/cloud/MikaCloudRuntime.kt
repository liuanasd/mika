package com.wangzan101.mika.cloud

import android.app.KeyguardManager
import android.content.Context
import android.os.SystemClock
import android.os.PowerManager
import android.provider.Settings
import android.util.Base64
import com.wangzan101.mika.BuildConfig
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.core.cloud.CloudApi
import com.wangzan101.mika.core.cloud.cancelResidual
import com.wangzan101.mika.core.cloud.CloudConversationReply
import com.wangzan101.mika.core.cloud.CloudConversationTurn
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.cloud.CloudAssignment
import com.wangzan101.mika.core.cloud.CloudActiveTask
import com.wangzan101.mika.core.cloud.CloudDevice
import com.wangzan101.mika.core.cloud.CloudFeedback
import com.wangzan101.mika.core.cloud.CloudHttpError
import com.wangzan101.mika.core.cloud.CloudTaskReceipt
import com.wangzan101.mika.core.cloud.CloudStatusRead
import com.wangzan101.mika.core.cloud.CloudOta
import com.wangzan101.mika.core.cloud.CloudOutcome
import com.wangzan101.mika.core.cloud.CloudUserRating
import com.wangzan101.mika.core.net.NetProxy
import com.wangzan101.mika.record.RunUploader
import com.wangzan101.mika.core.run.ExecutionMode
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.KeystoreKeyCipher
import com.wangzan101.mika.settings.MikaPause
import com.wangzan101.mika.task.TaskService
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Neither a local request nor a v1 cloud receipt acknowledges the outcome of an Android action. */
internal enum class StopReceipt { CLOUD_CANCELLED, REQUESTED, NO_MATCH }

internal data class BetaState(
    val device: CloudDevice? = null,
    val ota: CloudOta? = null,
    val debugDirect: Boolean = false,
    val error: String? = null,
    val accountVerifiedAtMs: Long? = null,
    val accountReachable: Boolean? = null,
    val stopStorageUnavailable: Boolean = false,
    val fencedTaskId: String? = null,
    val stopIdentityUnavailable: Boolean = false,
    // The cloud still names an active task for this device while no run is live here:
    // a residual lock left by a killed process. Drives the one-tap unlock conflict UI.
    val residualTask: CloudActiveTask? = null,
)

/** Credentials remain encrypted. Separate per-device history stores only bounded server receipt metadata. */
internal class MikaCloudRuntime(private val app: MikaApp) {
    private val prefs = app.getSharedPreferences("public-beta", Context.MODE_PRIVATE)
    private val cipher = KeystoreKeyCipher("mika-public-beta-device")
    // 本地模型不再受支持：忽略已保存的 debug_direct，始终走云端。
    private val mutable = MutableStateFlow(BetaState(debugDirect = false))
    val state = mutable.asStateFlow()
    private val receiptPrefs = app.getSharedPreferences("cloud-task-receipts-v1", Context.MODE_PRIVATE)
    private val history = CloudReceiptHistory({ receiptPrefs.getString(it, null) },
        { owner, value -> receiptPrefs.edit().putString(owner, value).apply() })
    val receipts = history.entries
    // Serializes legacy withdrawal and submissions with claims; never blocks STOP.
    private val reviewLane = Mutex()
    // Serialize account publications so an earlier read cannot erase a newly observed holder.
    private val accountLane = Mutex()
    internal val consentBook = KnowledgeConsentBook(app)
    internal val inputCoordinator = SharedInputCoordinator()
    internal val plans = V2PlanController(app, inputCoordinator)

    init {
        // Restore the persisted mode into the shared coordinator (single source of truth).
        app.getSharedPreferences("mika_input", Context.MODE_PRIVATE).getString("mode", null)?.let { name ->
            InputMode.entries.firstOrNull { it.name == name }?.let {
                if (inputCoordinator.selection.value.mode != it) inputCoordinator.selectMode(it)
            }
        }
    }
    private val experience = DeviceExperience(app.getSharedPreferences("device-experience-v1", Context.MODE_PRIVATE))
    val experienceSetting = experience.state
    fun setExperience(scope: String, enabled: Boolean) = experience.choose(scope, enabled)
    internal val devicePlanner: Boolean = true
    private val review = MutableStateFlow<KnowledgeTaskReview?>(null)
    val knowledgeReview = review.asStateFlow()
    private val checkingHistory = AtomicBoolean()
    private val askingScreen = AtomicBoolean()
    private val askingConversation = AtomicBoolean()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private class ExecutionLink(
        val owner: String, val epoch: Any, val service: ScreenAccessibility, val connection: Any,
        val signer: AdmissionFenceSigner?,
    )
    private class PendingClaim(
        val link: ExecutionLink, val started: Long, val expiresAtMs: Long, val assignment: CloudAssignment,
    ) {
        val owner get() = link.owner
        val epoch get() = link.epoch
    }
    private class ClaimIdentity(val owner: String, val epoch: Any, val credential: String)
    private var claimLink: ExecutionLink? = null
    // Same-process proof only. Never reconstruct a claim session from a historical status.
    private val proofLinks = linkedMapOf<String, ExecutionLink>()
    @Volatile private var queueEpoch = Any()
    private var queueConnection: Any? = null
    private val pending = ConcurrentHashMap<String, PendingClaim>()
    private val takeoverRequested = AtomicBoolean()
    // Identity, not equality of a reused task ID or an equal data-class copy, binds this acceptance.
    private class Active(claim: PendingClaim, val runKey: String, val accessRevision: Long) {
        val assignment = claim.assignment
        val link = claim.link
        val owner get() = link.owner
        val epoch get() = link.epoch
        val deadline = claim.started + assignment.workflow.scope.maxDurationSec * 1_000L
        val statusLane = Mutex()
        val pauseRead = MutableStateFlow<CloudStatusRead?>(null)
        // Local expiry is not a v2 lease. The request's monotonic start, not a
        // late reply, bounds how long a legacy claim remains usable offline.
        @Volatile var liveSince = claim.started
        @Volatile var lastRunningRead = -1L
        fun fresh(now: Long) = now < deadline && now - liveSince in 0L until CONTROL_WINDOW_MS
        val taskId get() = assignment.taskId
        val general get() = assignment.workflow.id == "general_explore"
        // A live stop must not wait for a history/prefs lock or expire with the bounded admission cache.
        @Volatile var stopRequested = false
    }
    private data class Hold(val runKey: String, val state: TaskState.Held, val token: Int, var used: Boolean = false)
    private var held: Hold? = null
    private var nextHoldToken = 0
    @Volatile private var active: Active? = null
    // A cancellation can race with claim, service startup, or the last local action. Never stop an unrelated run.
    private val locallyStopped = linkedSetOf<String>()
    private val stopFence = CloudStopFence(app, app.appScope, ::stopStorageFailed)
    val localStopRevision = stopFence.revision
    suspend fun localStopReadback(taskId: String, expectedScope: String): CloudStopFence.Readback? =
        withContext(Dispatchers.IO) {
            fun visible() = expectedScope == consentScope && receipts.value.any { it.taskId == taskId }
            if (!visible()) return@withContext null
            stopFence.readback(taskId)?.takeIf { visible() }
        }
    private val submitting = AtomicBoolean()
    private data class IntentAttempt(val device: String, val digest: String, val id: String)
    @Volatile private var ambiguousSubmit: IntentAttempt? = null
    private var claimRequestId: String? = null
    private var claimAmbiguousAt = 0L
    private var claimRequestEpoch: Any? = null
    private var identityEpoch = Any()
    private val fingerprints = Regex("[a-f0-9]{64}")
    private val registration = RegistrationLane()
    private var restorePending = true
    @Volatile private var session: DeviceSession? = null
    private val deviceToken: String? get() = session?.credential?.token
    private inner class DeviceSession(val credential: InstallCredential) {
        // Never combine a prior API's fingerprint with a newly adopted token.
        val api = cloudApi(credential.fingerprint) { if (session === this) credential.token else null }
    }
    private fun cloudApi(fingerprint: String, token: () -> String? = { null }) =
        CloudApi(fingerprint, BuildConfig.VERSION_CODE, token,
            http = V33DevPerception.withImageOutageProbe(app, NetProxy.shared.client()),
            experienceEnabled = { experienceSetting.value?.active == true },
            safetyOverride = { com.wangzan101.mika.settings.SafetyPreferences.current().overrideHeaderValue() })

    // Public OTA remains reachable even when AndroidKeyStore is unavailable.
    private val publicApi by lazy { cloudApi("") }
    internal val api: CloudApi get() = session?.api ?: publicApi

    init {
        app.appScope.launch(Dispatchers.IO) {
            experience.synchronize { choice ->
                val origin = synchronized(this@MikaCloudRuntime) {
                    val device = checkNotNull(state.value.device)
                    check(experienceSetting.value === choice && choice.scope == CloudReceiptHistory.scopeKey(device.id))
                    ClaimIdentity(device.id, identityEpoch, checkNotNull(deviceToken))
                }
                identityApi(origin).restrictedTo { experienceSetting.value === choice }
                    .setExperience(choice.postEnabled, origin.credential)
            }
        }
        app.appScope.launch(Dispatchers.IO) {
            ensureCredential()
            if (deviceToken != null) history.restoreCached(prefs.getString("receipt_scope", null))
            // No admission until local stop state and any legacy receipt IDs have been reconciled.
            stopFence.restore(receipts.value)
            refreshStatus()
            RunUploader.shared(app).flush(api) { deviceToken != null }
            var accountRetryMs = 10_000L
            var nextAccountRead = android.os.SystemClock.elapsedRealtime() + accountRetryMs
            while (isActive) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (!plans.busy && deviceToken == null && now >= nextAccountRead) {
                    // Seamless self-healing: silently re-register when idle if a token was rotated/expired.
                    ensureCredential()
                    if (deviceToken != null) refreshAccount()
                    accountRetryMs = (accountRetryMs * 2).coerceAtMost(60_000L)
                    nextAccountRead = android.os.SystemClock.elapsedRealtime() + accountRetryMs
                } else if (deviceToken != null && state.value.device == null && now >= nextAccountRead) {
                    refreshAccount()
                    accountRetryMs = (accountRetryMs * 2).coerceAtMost(60_000L)
                    nextAccountRead = android.os.SystemClock.elapsedRealtime() + accountRetryMs
                } else if (state.value.device != null) {
                    accountRetryMs = 10_000L
                    nextAccountRead = now + accountRetryMs
                }
                if (!devicePlanner && canClaim() && reviewLane.tryLock()) {
                    try { if (canClaim() && !app.appAccess.sensitiveUi) takeNext() }
                    finally { reviewLane.unlock() }
                }
                withTimeoutOrNull(5_000) { wake.receive() }
                RunUploader.shared(app).flush(api) { deviceToken != null }
            }
        }
    }

    suspend fun refresh() {
        // Keep active tasks completely seamless: never tear down or rotate credentials while a task runs.
        if (shouldDeferCredentialRefresh(plans.busy, deviceToken != null, state.value.device != null)) {
            val ota = attempt { api.latest() }
            if (ota != null) mutable.update { it.copy(ota = ota) }
            return
        }
        // v4.4 C02-2: a fresh install registers itself before any authenticated
        // read. "重新连接" therefore recovers a wiped or rotated credential too.
        ensureCredential()
        refreshStatus()
    }

    private suspend fun refreshStatus() {
        val ota = attempt { api.latest() }
        if (ota != null) mutable.update { it.copy(ota = ota) }
        refreshAccount()
    }

    private suspend fun refreshAccount(expected: ClaimIdentity? = null): CloudDevice? = accountLane.withLock {
        val (epoch, credential) = synchronized(this) {
            if (expected != null && !matchesIdentity(expected)) return null
            identityEpoch to (deviceToken ?: return null)
        }
        try {
            val beforeRead = experienceSetting.value
            val account = api.deviceWithLock(credential)
            synchronized(this) {
                if (identityEpoch !== epoch) return null
                if (state.value.device?.id == account.id && state.value.device?.stopCapability != account.stopCapability) {
                    if (!shouldPreserveActiveSessionOnAuthStatus(plans.busy)) retireClaimIdentity()
                } else setClaimOwner(account.id)
                history.bind(account.id)
                val scope = CloudReceiptHistory.scopeKey(account.id)
                experience.bind(scope, account.experienceEnabled, beforeRead)
                if (prefs.getString("receipt_scope", null) != scope) prefs.edit().putString("receipt_scope", scope).apply()
                // The handset needs an authenticated account, not a catalog, to submit a natural-language goal.
                // A residual is the cloud's own active task for this device while nothing runs here.
                val residual = if (active != null || pending.isNotEmpty() || plans.busy) null
                    else account.activeTask ?: state.value.residualTask?.takeIf { account.lockState != "FREE" }
                mutable.update { it.copy(device = account, error = null,
                    accountVerifiedAtMs = System.currentTimeMillis(), accountReachable = true, residualTask = residual) }
            }
            // Do not expose a previous account's wishes before this device's
            // identity is verified. Keystore IO runs outside the identity lock.
            if (devicePlanner) CloudReceiptHistory.scopeKey(account.id)?.let(plans::restoreHistory)
            account
        } catch (e: CancellationException) {
            throw e
        } catch (e: CloudHttpError) {
            synchronized(this) {
                if (identityEpoch !== epoch) return null
                if (e.status == 401) {
                    if (shouldPreserveActiveSessionOnAuthStatus(plans.busy)) {
                        // Never tear down active task credentials mid-run (e.g. during a Relay hotfix);
                        // defer silent re-registration until the running task finishes.
                        mutable.update { it.copy(accountReachable = false) }
                        return@synchronized
                    }
                    setClaimCredential(null)
                    setClaimOwner(null)
                    prefs.edit().remove("device").remove("receipt_scope").apply()
                    history.bind(null)
                    // v4.4 C03-2: a failed read is never evidence of a free lock.
                    // Keep the last known residual instead of fabricating an unlock.
                    mutable.update { it.copy(device = null, error = e.code,
                        accountVerifiedAtMs = null, accountReachable = false) }
                    wake.trySend(Unit)
                } else mutable.update { it.copy(error = e.code, accountReachable = false) }
            }
            null
        } catch (e: Exception) {
            synchronized(this) {
                if (identityEpoch === epoch) mutable.update { it.copy(error = code(e), accountReachable = false) }
            }
            null
        }
    }

    /** Use the actual response from this request, never a cached reachable flag. */
    private suspend fun refreshAccountStrict(origin: ClaimIdentity): CloudDevice {
        val result = refreshAccount(origin)
        return synchronized(this) {
            result?.takeIf { matchesIdentity(origin) && state.value.device == it &&
                it.id == origin.owner && it.lockState in setOf("BUSY", "FREE") }
        } ?: throw CloudHttpError(503, "LOCK_STATE_UNAVAILABLE")
    }

    /** Refresh only nonterminal IDs already witnessed by this device, never list unknown tasks. */
    suspend fun refreshReceipts() = withContext(Dispatchers.IO) {
        val owner = state.value.device?.id ?: return@withContext
        if (!checkingHistory.compareAndSet(false, true)) return@withContext
        try {
            val live = receipts.value.filter { it.inProgress }.take(5)
            live.forEachIndexed { index, entry ->
                if (index != 0) delay(300)
                if (state.value.device?.id == owner) refreshReceipt(owner, entry.taskId)
            }
        } finally { checkingHistory.set(false) }
    }

    /** Refresh explicitly opened receipt, even if terminal; no task discovery or other-device access. */
    suspend fun refreshKnownReceipt(id: String) = withContext(Dispatchers.IO) {
        val owner = state.value.device?.id ?: return@withContext
        if (receipts.value.any { it.taskId == id }) refreshReceipt(owner, id)
    }

    private suspend fun refreshReceipt(owner: String?, id: String, expected: ClaimIdentity? = null) {
        if (expected == null) {
            // Do not let a second dashboard poll race the live control reader.
            // A locally stopped task still needs explicit status reconciliation.
            active?.takeIf { it.taskId == id && it.owner == owner && !it.stopRequested }?.let {
                pollOwner(it)
                return
            }
        }
        val origin = synchronized(this) {
            if (owner == null || state.value.device?.id != owner) return
            val binding = expected ?: ClaimIdentity(owner, identityEpoch, deviceToken ?: return)
            if (binding.owner != owner || !matchesIdentity(binding)) return
            binding
        }
        val attemptedAt = System.currentTimeMillis()
        try {
            consumeStatus(origin, identityApi(origin).statusRead(id), attemptedAt)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            synchronized(this) {
                if (matchesIdentity(origin)) history.unavailable(origin.owner, id, attemptedAt)
            }
        }
    }

    // Verify one fixed registrar protocol; never expose an arbitrary signing oracle.
    internal fun acceptsEnrollmentTicket(ticket: String): Boolean {
        val credential = session?.credential ?: return false
        val parts = ticket.split(':')
        if (parts.size != 5 || parts[0] != "MKE1" || parts[1] != consentScope ||
            !fingerprints.matches(parts[3]) || !fingerprints.matches(parts[4]) ||
            (parts[2].toLongOrNull() ?: return false) - System.currentTimeMillis() / 1000 !in 1L..300L) return false
        val material = planHash(credential.token.toByteArray()) + ":" + planHash(credential.fingerprint.toByteArray())
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(material.toByteArray(), "HmacSHA256"))
        val expected = mac.doFinal(ticket.substringBeforeLast(':').toByteArray())
            .joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 255) }
        return MessageDigest.isEqual(expected.toByteArray(), parts[4].toByteArray())
    }

    val consentScope: String? get() = if (deviceToken == null) null else
        CloudReceiptHistory.scopeKey(state.value.device?.id)
            ?: prefs.getString("receipt_scope", null)?.takeIf(fingerprints::matches)

    private fun consumeStatus(origin: ClaimIdentity, read: CloudStatusRead, observedAt: Long) {
        val receipt = read.task
        val id = receipt.taskId
        val drain = synchronized(this) {
            if (!matchesIdentity(origin)) return
            val run = active?.takeIf { it.taskId == id && it.owner == origin.owner && it.epoch === origin.epoch }
            val row = receipts.value.firstOrNull { it.taskId == id }
            val expected = if (run != null) run.assignment.workflow.let {
                it.id == receipt.workflowId && it.version == receipt.workflowVersion
            } else row != null && row.workflowId == receipt.workflowId && row.workflowVersion == receipt.workflowVersion
            if (!expected) return
            val terminal = receipt.status !in setOf("QUEUED", "RUNNING", "PAUSED_FOR_HUMAN", "CONTROL_ONLY")
            val drainNow = terminal || read.controlOnly
            // Publish a RAM barrier before any history write or status projection.
            // Neither a late RUNNING read nor a backwards wall clock may undo it.
            if (receipt.status == "CANCELLED" || receipt.status == "CONTROL_ONLY" || (terminal && run != null)) {
                run?.stopRequested = true
                latchLocalStop(id)
            }
            history.record(origin.owner, receipt,
                if (drainNow) maxOf(observedAt, row?.checkedAtMs ?: 0L) else observedAt)
            if (terminal && receipt.status != "CANCELLED") proofLinks.remove(id)
            if (drainNow) run?.runKey else null
        }
        if (drain != null) runCatching { TaskService.cancel(app, drain) }
        if (read.relayCancellation) sendStopProof(origin, id)
    }

    /** The v1 cancellation endpoint itself never upgrades a cloud-only reply.
     * Proof is best effort, single-shot and only for the corresponding live
     * signed admission. Replaying past status/history cannot recreate the link.
     */
    private fun sendStopProof(origin: ClaimIdentity, id: String) {
        val link = synchronized(this) {
            if (!matchesIdentity(origin) || id !in locallyStopped) return
            proofLinks.remove(id)?.takeIf(::linkCurrent) ?: return
        }
        val signer = link.signer ?: return
        fun current() = synchronized(this@MikaCloudRuntime) {
            matchesIdentity(origin) && linkCurrent(link) && id in locallyStopped && stopFence.ready
        }
        app.appScope.launch(Dispatchers.IO) {
            attempt {
                signer.acknowledge(identityApi(origin).restrictedTo(::current), id, stopFence, ::current)
            }
        }
    }

    /** Text-only conversation does not ask for screen or microphone permissions. */
    internal suspend fun converseFromHome(question: String, history: List<CloudConversationTurn>, chatOnly: Boolean = false): CloudConversationReply? =
        withContext(Dispatchers.IO) {
            val text = question.trim()
            if (!devicePlanner || !PlanPrivacy.validGoal(text) || text.codePointCount(0, text.length) > 512 ||
                app.appAccess.sensitiveUi || app.phone.smsLogin.privateLoginActive ||
                !askingConversation.compareAndSet(false, true)) return@withContext null
            try {
                val origin = synchronized(this@MikaCloudRuntime) {
                    ClaimIdentity(state.value.device?.id ?: return@withContext null, identityEpoch,
                        deviceToken ?: return@withContext null)
                }
                val permitted = history.takeLast(6).filter {
                    it.role in setOf("user", "assistant") && PlanPrivacy.validGoal(it.text) &&
                        it.text.codePointCount(0, it.text.length) <= 512
                }
                val access = identityApi(origin).restrictedTo {
                    !app.appAccess.sensitiveUi && !app.phone.smsLogin.privateLoginActive
                }
                val reply = withTimeoutOrNull(45_000) { access.conversationV33(text, permitted, chatOnly) }
                    ?: return@withContext null
                if (reply.needsDevice) reply
                else CloudDisplay.text(reply.answer, "").takeIf(String::isNotBlank)?.let { CloudConversationReply(false, it) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            } finally { askingConversation.set(false) }
        }
    /** Diagnostic UI only. A previous process may have lost its live controller,
     * but an already-held receipt can still be stopped by the same paired phone. */
    internal suspend fun stopHeldPlanFromDiagnostics(taskId: String): String = withContext(Dispatchers.IO) {
        if (!devicePlanner || !Regex("task_[0-9a-f]{32}").matches(taskId) || plans.busy)
            return@withContext "无法核对这条停止请求。"
        val origin = synchronized(this@MikaCloudRuntime) {
            ClaimIdentity(state.value.device?.id ?: return@withContext "设备未连接。",
                identityEpoch, deviceToken ?: return@withContext "设备未连接。")
        }
        val bound = identityApi(origin).restrictedTo { !plans.busy && devicePlanner }
        try {
            val current = planState(bound.planStatusV2(taskId), taskId)
            if (current == "CANCELLED") return@withContext "该任务已经停止。"
            if (current != "PAUSED_FOR_HUMAN")
                return@withContext "该任务不处于等待接管，未发送停止。"
            val ended = planState(bound.cancelHeldPlanV33(taskId), taskId)
            if (ended == "CANCELLED") "云端已确认该任务停止。"
            else "未收到停止确认，请刷新后核对。"
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            "无法取得停止回执，未确认成功。"
        }
    }
    /** One-tap unlock from the DEVICE_BUSY conflict UI. Ends only this device's own residual
     * cloud task (never a run live in this process), reconciles the local receipt, then the
     * caller may retry. Null means the cloud confirms the device is free again. */
    internal suspend fun forceEndResidualTask(taskId: String, observed: CloudDevice?): String? = withContext(Dispatchers.IO) {
        if (!CloudTaskReceipt.ID.matches(taskId)) return@withContext "INVALID_GOAL"
        if (observed?.activeTask?.taskId != taskId) return@withContext "RESIDUAL_END_UNCONFIRMED"
        fun idle() = active == null && pending.isEmpty() && !plans.busy && !app.taskState.busy.value
        fun sameHolder() = state.value.device?.id == observed.id && state.value.residualTask == observed.activeTask &&
            state.value.device?.activeTask == observed.activeTask && state.value.device?.lockEpoch == observed.lockEpoch
        if (!reviewLane.tryLock()) return@withContext "TASK_LIVE_LOCALLY"
        try {
            val origin = synchronized(this@MikaCloudRuntime) {
                if (!idle()) return@withContext "TASK_LIVE_LOCALLY"
                if (!sameHolder()) return@withContext "RESIDUAL_END_UNCONFIRMED"
                ClaimIdentity(observed.id, identityEpoch, deviceToken ?: return@withContext "DEVICE_NOT_ACTIVATED")
            }
            val bound = identityApi(origin).restrictedTo {
                synchronized(this@MikaCloudRuntime) { idle() && sameHolder() }
            }
            val proof = bound.cancelResidual(observed) { refreshAccountStrict(origin) }
                ?: return@withContext "RESIDUAL_END_UNCONFIRMED"
            synchronized(this@MikaCloudRuntime) {
                if (!matchesIdentity(origin)) return@withContext "DEVICE_NOT_ACTIVATED"
                val current = state.value
                if (!idle() || current.device != proof.account || current.residualTask != null ||
                    current.accountReachable != true || current.error != null) return@withContext "RESIDUAL_END_UNCONFIRMED"
                latchLocalStop(taskId)
                proof.legacyReceipt?.let { receipt ->
                    if (receipts.value.any { it.taskId == taskId && it.inProgress }) history.record(origin.owner, receipt)
                }
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            code(e)
        } finally {
            reviewLane.unlock()
        }
    }
    /** Explicitly submitted, already redacted preview. No action, task or
     * training submission can originate from a screen question. */
    internal suspend fun askScreen(
        question: String,
        screen: V33Visual.Result,
        selection: InputSelection,
    ): String? = withContext(Dispatchers.IO) {
        val text = question.trim()
        if (!devicePlanner || text.codePointCount(0, text.length) > 320 || !PlanPrivacy.validGoal(text) ||
            !askingScreen.compareAndSet(false, true)) return@withContext null
        try {
            val origin = synchronized(this@MikaCloudRuntime) {
                ClaimIdentity(state.value.device?.id ?: return@withContext null, identityEpoch,
                    deviceToken ?: return@withContext null)
            }
            val appPackage = screen.appPackage ?: return@withContext null
            val version = screen.appVersion?.toString() ?: return@withContext null
            fun live(): Boolean = synchronized(this@MikaCloudRuntime) { matchesIdentity(origin) } &&
                devicePlanner && selection.canStart(plans.selection.value) &&
                !app.appAccess.sensitiveUi && !app.phone.smsLogin.privateLoginActive &&
                V33Visual.fresh(app, screen)
            if (!live()) return@withContext null
            val crop = screen.region ?: android.graphics.Rect(0, 0, screen.width, screen.height)
            if (crop.width() <= 0 || crop.height() <= 0) return@withContext null
            val lines = screen.lines.asSequence().take(80).mapNotNull { line ->
                val label = line.text.trim()
                if (label.isEmpty() || !PlanPrivacy.safeLabel(label, 120) || PlanPrivacy.protected(label))
                    return@mapNotNull null
                val b = android.graphics.Rect(line.bounds)
                if (!b.intersect(crop)) return@mapNotNull null
                val l = (b.left - crop.left) * 1000 / crop.width()
                val t = (b.top - crop.top) * 1000 / crop.height()
                val r = ((b.right - crop.left) * 1000 + crop.width() - 1) / crop.width()
                val d = ((b.bottom - crop.top) * 1000 + crop.height() - 1) / crop.height()
                if (l !in 0..999 || t !in 0..999 || r !in (l+1)..1000 || d !in (t+1)..1000)
                    return@mapNotNull null
                label to listOf(l, t, r, d)
            }.toList()
            val image = screen.image?.takeIf { state.value.device?.visionAvailable == true &&
                it.isNotEmpty() && it.size <= 120 * 1024 }
            if (lines.isEmpty() && image == null) return@withContext null
            val id = newPlanId()
            fun payload(includeImage: Boolean) = buildJsonObject {
                put("screen_question", text)
                put("frame_id", id)
                put("app_package", appPackage)
                put("app_version", version)
                put("perception_level", if (includeImage) "L2" else "L3")
                if (includeImage) put("image_base64", Base64.encodeToString(requireNotNull(image), Base64.NO_WRAP))
                put("controls", JsonArray(lines.mapIndexed { index, (label, box) ->
                    buildJsonObject {
                        put("ref", "e${index + 1}")
                        put("role", "OcrText")
                        put("resource_id", "")
                        put("text", label)
                        put("clickable", true)
                        put("scrollable", true)
                        put("bounds_1000", JsonArray(box.map(::JsonPrimitive)))
                    }
                }))
            }
            val bound = identityApi(origin).restrictedTo(::live)
            val answer = withTimeoutOrNull(45_000) {
                try {
                    bound.screenQuestionV33(payload(image != null))
                } catch (error: CloudHttpError) {
                    if (error.status == 409 && error.code == "OCR_NEEDED" && image != null && lines.isNotEmpty() && live())
                        bound.screenQuestionV33(payload(false))
                    else null
                }
            }
            answer?.takeIf { live() }?.let { CloudDisplay.text(it, "").takeIf(String::isNotBlank) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        } finally {
            askingScreen.set(false)
        }
    }
    /** Only a live tap on the trusted dashboard creates this device grant. A background poll,
     * a plugin, history recovery, or Relay cannot manufacture a replacement submission. */
    internal suspend fun submitDevicePlan(input: String, selected: InputSelection, folder: SafFolderTree? = null): String? = withContext(Dispatchers.IO) {
        if (!selected.canStart(plans.selection.value)) return@withContext "TASK_CHANGED"
        if (!devicePlanner) return@withContext "DEVICE_NOT_READY"
        // No fallback to arbitrary GUI control on picker cancellation, stale replay or old Relay.
        if ((folder != null) != picksFolder(input) || folder == null && isGroupedFolderWish(input))
            return@withContext "TASK_CHANGED"
        val goal = input.trim()
        if (!CloudApi.validIntent(goal)) return@withContext "INVALID_GOAL"
        if (!PlanPrivacy.validGoal(goal)) return@withContext "PLAN_LOCAL_PRIVACY"
        if (!submitting.compareAndSet(false, true)) return@withContext "SUBMIT_IN_PROGRESS"
        try {
            reviewLane.withLock {
                val origin = synchronized(this@MikaCloudRuntime) {
                    ClaimIdentity(state.value.device?.id ?: return@withLock "DEVICE_NOT_ACTIVATED", identityEpoch,
                        deviceToken ?: return@withLock "DEVICE_NOT_ACTIVATED")
                }
                val owner = CloudReceiptHistory.scopeKey(origin.owner) ?: return@withLock "DEVICE_NOT_ACTIVATED"
                if (plans.busy || active != null || pending.isNotEmpty() || app.taskState.busy.value ||
                    review.value != null || receipts.value.any { it.inProgress }) return@withLock "DEVICE_BUSY"
                if (state.value.accountReachable != true || !canClaim() || app.appAccess.sensitiveUi ||
                    app.phone.smsLogin.privateLoginActive) return@withLock "DEVICE_NOT_READY"
                if (state.value.stopStorageUnavailable) return@withLock "E_STORAGE_UNAVAILABLE"
                if (app.teachReady && app.teach.blocksTasks()) return@withLock "TEACHING_IN_PROGRESS"
                val link = executionLink(origin)
                val shellMode = link == null && folder == null && shellAlive()
                if (link == null && !shellMode) return@withLock "E_STOP_IDENTITY_UNAVAILABLE"
                if (folder != null && folder.ownerSession !== origin.epoch) return@withLock "TASK_CHANGED"
                val revision = app.appAccess.current().revision
                val ticket = TaskService.reserveStart() ?: return@withLock "DEVICE_BUSY"
                var transferred = false
                try {
                    val error = plans.start(goal, owner, link?.service, identityApi(origin), ticket, selected, folder) {
                        val boundOk = if (link != null) {
                            synchronized(this@MikaCloudRuntime) { matchesIdentity(origin) && linkCurrent(link) }
                        } else {
                            synchronized(this@MikaCloudRuntime) { matchesIdentity(origin) } && shellAlive()
                        }
                        boundOk &&
                            canClaim() && !app.phone.smsLogin.privateLoginActive &&
                            !(app.teachReady && app.teach.blocksTasks()) && !app.taskState.busy.value &&
                            app.appAccess.current().let { it.available && it.revision == revision }
                    }
                    transferred = error == null
                    error
                } finally {
                    if (!transferred) TaskService.releaseStartReservation(ticket)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            "DEVICE_NOT_READY"
        } finally { submitting.set(false) }
    }

    suspend fun submitIntent(input: String, dashboardEntry: Boolean = false): String? =
        if (devicePlanner) "PLAN_USE_HOME" else dispatchIntent(input, dashboardEntry)

    /** Independent of the rolling dashboard history: an old task remains withdrawable. */
    suspend fun manageKnowledge(taskId: String, expectedScope: String): Boolean = withContext(Dispatchers.IO) {
        if (!CloudTaskReceipt.ID.matches(taskId) || expectedScope != consentScope) return@withContext false
        if (consentBook.readFor(expectedScope, taskId)?.any { it.state != KnowledgeConsentBook.State.REVOKED } != true)
            return@withContext false
        try {
            reviewLane.withLock {
                if (expectedScope != consentScope || submitting.get() || plans.busy) return@withLock false
                val origin = synchronized(this@MikaCloudRuntime) {
                    state.value.device?.id?.let { owner ->
                        deviceToken?.let { ClaimIdentity(owner, identityEpoch, it) }
                    }
                }
                showKnowledgeWithdrawal(taskId, expectedScope, origin)
            }
        } finally { wake.trySend(Unit) }
    }

    private suspend fun showKnowledgeWithdrawal(
        taskId: String, ownerScope: String, origin: ClaimIdentity?,
    ): Boolean {
        val epoch = synchronized(this) { identityEpoch }
        fun current() = synchronized(this@MikaCloudRuntime) {
            identityEpoch === epoch && (origin == null || matchesIdentity(origin)) && ownerScope == consentScope &&
                !plans.busy && active == null && pending.isEmpty() && !app.taskState.busy.value &&
                !app.phone.smsLogin.privateLoginActive
        }
        if (!current() || app.appAccess.sensitiveUi) return false
        fun eligible() = current() && origin != null && state.value.device?.knowledgeCapability == true &&
            state.value.accountReachable == true
        val draft = KnowledgeTaskReview(taskId, ownerScope, false, consentBook,
            origin?.let { identityApi(it) }, ::current, ::eligible)
        val protection = app.appAccess.protectUi()
        try {
            synchronized(this) {
                if (!current() || !review.compareAndSet(null, draft)) return false
            }
            draft.waitForClose()
            return true
        } finally {
            draft.close()
            review.compareAndSet(draft, null)
            protection.close()
        }
    }

    /** No first-catalog fallback. On an ambiguous retry, reuse the exact idempotency key, never re-route on the phone. */
    private suspend fun dispatchIntent(input: String, dashboardEntry: Boolean,
                                       expectedEpoch: Any? = null): String? =
        withContext(Dispatchers.IO) {
        if (devicePlanner) return@withContext "PLAN_USE_HOME"
        val origin = synchronized(this@MikaCloudRuntime) {
            if (expectedEpoch != null && expectedEpoch !== queueIdentity()) return@withContext "FOLLOW_UP_FENCED"
            val owner = state.value.device?.id ?: return@withContext "DEVICE_NOT_ACTIVATED"
            ClaimIdentity(owner, identityEpoch, deviceToken ?: return@withContext "DEVICE_NOT_ACTIVATED")
        }
        val owner = origin.owner
        val goal = input.trim()
        val block = when {
            state.value.stopStorageUnavailable -> "E_STORAGE_UNAVAILABLE"
            review.value != null -> "DEVICE_BUSY"
            !CloudApi.validIntent(input) -> "INVALID_GOAL"
            app.teachReady && app.teach.blocksTasks() -> "TEACHING_IN_PROGRESS"
            MikaPause.get(app).paused() -> "MIKA_PAUSED"
            app.taskState.busy.value -> "DEVICE_BUSY"
            !canClaim() -> "DEVICE_NOT_READY"
            else -> null
        }
        if (block != null) return@withContext block
        if (state.value.device?.stopCapability == true && executionLink(origin) == null)
            return@withContext "E_STOP_IDENTITY_UNAVAILABLE"
        if (!submitting.compareAndSet(false, true)) return@withContext "SUBMIT_IN_PROGRESS"
        try {
            val digest = MessageDigest.getInstance("SHA-256").digest(goal.toByteArray()).joinToString("") { "%02x".format(it) }
            val request = ambiguousSubmit?.takeIf { it.device == owner && it.digest == digest }
                ?: IntentAttempt(owner, digest, CloudApi.newRequestId()).also { ambiguousSubmit = it }
            val client = identityApi(origin)
            val receipt = if (expectedEpoch == null) client.dispatchIntent(goal, request.id, dashboardEntry)
                else client.dispatchFollowUp(goal, request.id) { expectedEpoch === queueIdentity() }
            if (receipt != null) {
                // An idempotent dispatch retry can see RUNNING while this session's first claim is in flight.
                val awaitingClaim = receipt.status == "QUEUED" || receipt.status == "RUNNING"
                val witnessed = stopFence.witness(receipt.taskId, origin.epoch, awaitingClaim)
                synchronized(this@MikaCloudRuntime) {
                    if (!matchesIdentity(origin)) return@withContext "DEVICE_NOT_ACTIVATED"
                    history.record(owner, receipt)
                    ambiguousSubmit = null
                    if (expectedEpoch != null && expectedEpoch !== queueIdentity()) {
                        // The original POST may already have arrived. Preserve the
                        // receipt and close that exact ID before releasing claim.
                        latchLocalStop(receipt.taskId)
                        if (awaitingClaim) stopTask(receipt.taskId)
                        return@withContext "FOLLOW_UP_FENCED"
                    }
                }
                if (!witnessed) return@withContext if (stopFence.ready) "TASK_FENCED" else "E_STORAGE_UNAVAILABLE"
            }
            wake.trySend(Unit)
            app.appScope.launch(Dispatchers.IO) { refresh() }
            if (receipt == null) "RECEIPT_UNAVAILABLE" else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A 5xx, cancellation or network drop may occur after acceptance: keep idempotency key.
            if (e is CloudHttpError && e.status in 400..499 && e.status != 408) ambiguousSubmit = null
            code(e)
        } finally { submitting.set(false) }
    }

    /** Also called by the service for notification/overlay cancellation, without echoing a new intent. */
    fun fenceRun(runKey: String) {
        val run = active?.takeIf { it.runKey == runKey } ?: return
        run.stopRequested = true
        queueEpoch = Any()
        stopFence.request(run.taskId)
    }

    private fun stopStorageFailed() {
        // Permanently fail closed for this process. Still permit cloud cancellation and reconciliation.
        val run = active
        run?.stopRequested = true
        mutable.update { it.copy(stopStorageUnavailable = true) }
        if (run != null) app.appScope.launch(Dispatchers.Main) {
            if (active === run) runCatching { TaskService.cancel(app, run.runKey) }
        }
    }

    fun isRunStopRequested(runKey: String): Boolean =
        active?.takeIf { it.runKey == runKey }?.stopRequested == true

    private class StopTarget(val origin: ClaimIdentity, val workflowId: String, val version: Int)

    /**
     * Latch on the caller's stack. Network, view lifetime, lost credentials and history eviction must
     * not keep a live run eligible for more actions. No device or action ACK is inferred from disk.
     */
    fun stopTask(taskId: String, expectedRunKey: String? = null): Deferred<StopReceipt> {
        val observed = active?.takeIf { it.taskId == taskId }
        if (expectedRunKey != null && observed?.runKey != expectedRunKey) {
            return CompletableDeferred(StopReceipt.NO_MATCH)
        }
        observed?.stopRequested = true
        if (observed != null) stopFence.request(taskId)
        val runKey: String?
        val target = synchronized(this) {
            val run = active?.takeIf { it.taskId == taskId }
            // The addressed run finished or was replaced. Never retarget its stop to the successor.
            if (observed != null && observed !== run) return CompletableDeferred(StopReceipt.REQUESTED)
            val row = receipts.value.firstOrNull { it.taskId == taskId }
            if (run == null && row?.inProgress != true) return CompletableDeferred(StopReceipt.NO_MATCH)
            run?.stopRequested = true
            runKey = run?.runKey
            latchLocalStop(taskId)

            // An active assignment is sufficient even if its row fell out of the 50-entry history.
            val owner = state.value.device?.id ?: return@synchronized null
            val credential = deviceToken ?: return@synchronized null
            if (run != null && !currentClaim(run.owner, run.epoch)) return@synchronized null
            if (row != null && !row.inProgress) return@synchronized null
            val origin = ClaimIdentity(owner, identityEpoch, credential)
            val workflow = run?.assignment?.workflow
            when {
                workflow != null -> StopTarget(origin, workflow.id, workflow.version)
                row != null -> StopTarget(origin, row.workflowId, row.workflowVersion)
                else -> null
            }
        }
        // Best-effort wake/drain only; a failed service start cannot lift the fence or suppress cancellation.
        if (runKey != null) runCatching { TaskService.cancel(app, runKey) }
        if (target == null) return CompletableDeferred(StopReceipt.REQUESTED)
        return app.appScope.async(Dispatchers.IO) {
            val origin = target.origin
            try {
                val explicit = identityApi(origin).cancelAndInspect(taskId)
                synchronized(this@MikaCloudRuntime) {
                    if (!matchesIdentity(origin)) return@async StopReceipt.REQUESTED
                    // An exact task ID and CANCELLED status, not just HTTP 2xx.
                    history.record(origin.owner, CloudTaskReceipt(taskId, target.workflowId, target.version, "CANCELLED"))
                }
                if (explicit) sendStopProof(origin, taskId)
                StopReceipt.CLOUD_CANCELLED
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A missing reply is ambiguous. Reconcile by a bound read, never by reissuing the task.
                refreshReceipt(origin.owner, taskId, origin)
                synchronized(this@MikaCloudRuntime) {
                    if (matchesIdentity(origin) && receipts.value.any { it.taskId == taskId && it.status == "CANCELLED" })
                        StopReceipt.CLOUD_CANCELLED else StopReceipt.REQUESTED
                }
            }
        }
    }

    suspend fun rateTask(taskId: String, rating: CloudUserRating): String? = withContext(Dispatchers.IO) {
        val owner = state.value.device?.id ?: return@withContext "DEVICE_NOT_ACTIVATED"
        if (receipts.value.none { it.taskId == taskId && !it.inProgress }) return@withContext "TASK_NOT_TERMINAL"
        try {
            api.rateTask(taskId, rating)
            history.rated(owner, taskId, rating)
            null
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { code(e) }
    }

    fun setDebugDirect(value: Boolean) {
        // 本地模型直连已取消，开关不再生效，并清掉旧值。
        prefs.edit().remove("debug_direct").apply()
        mutable.update { it.copy(debugDirect = false, error = null) }
        wake.trySend(Unit)
    }

    /**
     * 没有云端派单的发起（界面、后续消息、定时、渠道、电脑连接）不在手机本地执行，改为交给云端派单。
     * 返回 null 表示已交给云端，否则返回错误码。
     */
    suspend fun handOffToCloud(goal: String): String? = submitIntent(goal)

    /** Follow-ups have no authority beyond the generation that queued them.
     * A later login, STOP or accessibility reconnect cannot reissue them.
     */
    @Synchronized
    internal fun queueIdentity(): Any? {
        val connection = ScreenAccessibility.instance.value?.cloudConnection ?: return null
        if (queueConnection !== connection) {
            queueConnection = connection
            queueEpoch = Any()
        }
        return queueEpoch.takeIf {
            deviceToken != null && state.value.device != null && stopFence.ready &&
                !state.value.stopStorageUnavailable && !state.value.stopIdentityUnavailable &&
                (active?.let { run -> !run.stopRequested && linkCurrent(run.link) } != false)
        }
    }

    internal suspend fun handOffQueued(goal: String, expectedEpoch: Any): String? {
        return try { reviewLane.withLock { dispatchIntent(goal, false, expectedEpoch) } }
        finally { wake.trySend(Unit) }
    }

    // Only called under the runtime monitor. A new epoch also fences logout/re-login of the same owner.
    private fun latchLocalStop(taskId: String): Boolean {
        review.value?.takeIf { it.newTask && it.taskId == taskId }?.close()
        val first = locallyStopped.add(taskId)
        if (first) {
            queueEpoch = Any()
            stopFence.request(taskId)
        }
        if (locallyStopped.size > 64) {
            // Do not resurrect a pending admission when trimming older task fences.
            locallyStopped.firstOrNull { id ->
                id != taskId && id != active?.taskId && pending.values.none { it.assignment.taskId == id }
            }?.let { locallyStopped.remove(it) }
        }
        return first
    }

    private fun retireClaimIdentity() {
        experience.unbind()
        plans.retire()
        identityEpoch = Any()
        app.conversations.pluginStops.retire()
        queueEpoch = Any()
        claimLink = null
        proofLinks.clear()
        mutable.update { it.copy(stopIdentityUnavailable = false, residualTask = null) }
        review.value?.close()
        val run = active ?: return
        run.stopRequested = true
        if (!latchLocalStop(run.taskId)) return
        // The synchronous local fence is authoritative. The service cancel only helps drain the run.
        app.appScope.launch(Dispatchers.Main) {
            val remains = synchronized(this@MikaCloudRuntime) { active?.runKey == run.runKey }
            if (remains) runCatching { TaskService.cancel(app, run.runKey) }
        }
    }

    private fun setClaimCredential(credential: InstallCredential?) {
        if (session?.credential !== credential) retireClaimIdentity()
        session = credential?.let { DeviceSession(it) }
    }

    private fun setClaimOwner(owner: String?) {
        if (state.value.device?.id != owner) retireClaimIdentity()
    }

    private fun currentClaim(owner: String, epoch: Any): Boolean =
        identityEpoch === epoch && deviceToken != null && state.value.device?.id == owner

    // Must hold the runtime monitor. A token string alone cannot disambiguate a new session.
    private fun matchesIdentity(origin: ClaimIdentity): Boolean =
        currentClaim(origin.owner, origin.epoch) && deviceToken == origin.credential

    // Native snapshot provenance only. Never exposed to models, logs or receipts.
    internal fun screenIdentity(): Any? = synchronized(this) {
        if (state.value.device != null && deviceToken != null) identityEpoch else null
    }
    private fun identityApi(origin: ClaimIdentity): CloudApi =
        api.restrictedTo { synchronized(this) { matchesIdentity(origin) } }

    // Runtime monitor held. No identity can be revived by equality of keys, tokens
    // or Android service instances after an intervening disconnect.
    private fun linkCurrent(link: ExecutionLink): Boolean = claimLink === link && currentClaim(link.owner, link.epoch) &&
        ScreenAccessibility.instance.value === link.service && link.service.cloudConnection === link.connection &&
        state.value.device?.stopCapability == (link.signer != null)

    /** IO only. A registered handset never falls back to an unsigned admission. */
    private fun executionLink(origin: ClaimIdentity): ExecutionLink? {
        val service = ScreenAccessibility.instance.value ?: return null
        val connection = service.cloudConnection ?: return null
        val requireSigner = synchronized(this) {
            if (!matchesIdentity(origin)) return null
            claimLink?.takeIf(::linkCurrent)?.let { return it }
            state.value.device?.stopCapability == true
        }
        val signer = if (requireSigner) AdmissionFenceSigner.open(origin.owner) else null
        return synchronized(this) {
            if (!matchesIdentity(origin) || service !== ScreenAccessibility.instance.value ||
                service.cloudConnection !== connection || state.value.device?.stopCapability != requireSigner) return null
            claimLink?.takeIf(::linkCurrent)?.let { return it }
            val unavailable = requireSigner && signer == null
            mutable.update { it.copy(stopIdentityUnavailable = unavailable) }
            if (unavailable) return null
            ExecutionLink(origin.owner, origin.epoch, service, connection, signer).also { claimLink = it }
        }
    }

    private fun admissible(claim: PendingClaim): Boolean =
        linkCurrent(claim.link) && !stopFence.blocks(claim.assignment.taskId) &&
            claim.assignment.taskId !in locallyStopped &&
            android.os.SystemClock.elapsedRealtime() < claim.expiresAtMs

    @Synchronized fun hasAssignment(ticket: String?): Boolean =
        ticket?.let(pending::get)?.let(::admissible) == true

    @Synchronized fun accept(ticket: String?, runKey: String): CloudAssignment? {
        val claim = ticket?.let(pending::remove)?.takeIf(::admissible) ?: return null
        if (active != null || !canClaim()) return null
        val assignment = claim.assignment
        val access = app.appAccess.current().takeIf { it.available } ?: return null
        takeoverRequested.set(false)
        val run = Active(claim, runKey, access.revision)
        if (!run.fresh(SystemClock.elapsedRealtime())) return null
        active = run
        held = null
        app.appScope.launch(Dispatchers.IO) { watchClaim(run) }
        return assignment
    }

    @Synchronized fun isActiveClaimCurrent(taskId: String, runKey: String? = null): Boolean {
        val run = active ?: return false
        return run.taskId == taskId && (runKey == null || run.runKey == runKey) &&
            !run.stopRequested && !stopFence.blocks(taskId) && taskId !in locallyStopped && currentClaim(run.owner, run.epoch) &&
            run.fresh(SystemClock.elapsedRealtime()) && linkCurrent(run.link) &&
            app.appAccess.current().let { it.available && it.revision == run.accessRevision } &&
            !app.appAccess.sensitiveUi && !app.phone.smsLogin.privateLoginActive &&
            !FeatureFlags.get(app).quitRequested() && !MikaPause.get(app).paused() && !run.stopRequested
    }

    /** Local callbacks must belong to this exact acceptance, not merely an equal deserialized task. */
    @Synchronized internal fun isActiveClaimCurrent(assignment: CloudAssignment, runKey: String): Boolean =
        active?.assignment === assignment && isActiveClaimCurrent(assignment.taskId, runKey)

    @Synchronized internal fun pauseRequested(assignment: CloudAssignment, runKey: String): Boolean =
        takeoverRequested.get() || !isActiveClaimCurrent(assignment, runKey)

    @Synchronized internal fun pauseReadbacks(assignment: CloudAssignment, runKey: String) =
        active?.takeIf { it.assignment === assignment && it.runKey == runKey }?.pauseRead?.asStateFlow()

    // This watcher belongs to the exact claim, not the Activity. Opening Settings
    // backgrounds the dashboard and must not turn off remote cancellation.
    private suspend fun watchClaim(run: Active) {
        while (active === run && !run.stopRequested) {
            if (!synchronized(this) { linkCurrent(run.link) && run.fresh(SystemClock.elapsedRealtime()) }) {
                retireUnverified(run)
                return
            }
            pollOwner(run)
            if (active !== run || run.stopRequested) return
            delay(1_500L)
        }
    }

    private fun retireUnverified(run: Active) {
        val drain = synchronized(this) {
            if (active !== run || run.stopRequested) return
            run.stopRequested = true
            latchLocalStop(run.taskId)
            run.runKey
        }
        // No synthetic CANCELLED, no proof from connectivity loss. A later exact
        // authenticated status may reconcile the task but never revive this run.
        runCatching { TaskService.cancel(app, drain) }
    }

    private suspend fun pollOwner(run: Active): Boolean = run.statusLane.withLock {
        val started = SystemClock.elapsedRealtime()
        val origin = synchronized(this@MikaCloudRuntime) {
            if (active !== run || run.stopRequested || !linkCurrent(run.link) || !run.fresh(started))
                return@withLock false
            if (run.lastRunningRead >= 0 && started - run.lastRunningRead in 0L..400L)
                return@withLock true
            ClaimIdentity(run.owner, run.epoch, deviceToken ?: return@withLock false)
        }
        val wall = System.currentTimeMillis()
        val read = try {
            identityApi(origin).statusRead(run.taskId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            run.lastRunningRead = -1
            if (!run.fresh(SystemClock.elapsedRealtime()) || e is CloudHttpError && e.status in setOf(401, 403, 404, 410))
                retireUnverified(run)
            return@withLock false
        }
        val task = read.task
        val profile = run.assignment.workflow
        if (task.taskId != run.taskId || task.workflowId != profile.id ||
            task.workflowVersion != profile.version || task.status == "QUEUED") {
            retireUnverified(run)
            return@withLock false
        }
        consumeStatus(origin, read, wall)
        if (read.controlOnly) {
            // OTA permits status and STOP only. Do not extend a local execution window.
            retireUnverified(run)
            return@withLock false
        }
        synchronized(this@MikaCloudRuntime) {
            // A reply to a previously current read must not re-open an already
            // expired session or another run, even if IDs and token strings match.
            if (active !== run || run.stopRequested || !matchesIdentity(origin) || !linkCurrent(run.link) ||
                !run.fresh(SystemClock.elapsedRealtime())) return@withLock false
            if (task.status !in setOf("RUNNING", "PAUSED_FOR_HUMAN")) return@withLock false
            run.liveSince = started
            run.lastRunningRead = if (task.status == "RUNNING") started else -1L
            run.pauseRead.value = read
            task.status == "RUNNING"
        }
    }

    internal suspend fun confirmMovement(assignment: CloudAssignment, runKey: String): Boolean =
        withContext(Dispatchers.IO) {
            val run = active ?: return@withContext false
            run.assignment === assignment && run.runKey == runKey && pollOwner(run) &&
                movementFresh(assignment, runKey)
        }

    @Synchronized internal fun movementFresh(assignment: CloudAssignment, runKey: String): Boolean {
        val run = active ?: return false
        val observed = run.lastRunningRead
        return run.assignment === assignment && run.runKey == runKey && observed >= 0L &&
            SystemClock.elapsedRealtime() - observed in 0L until 6_000L && isActiveClaimCurrent(assignment, runKey)
    }

    /** IO only. Never hold the runtime or STOP monitor across a disk write. */
    internal fun reserveMovement(assignment: CloudAssignment, runKey: String,
                                 movement: CloudStopFence.Movement, nonce: String): Boolean {
        val owner = active ?: return false
        if (owner.assignment !== assignment || !movementFresh(assignment, runKey)) return false
        return stopFence.reserveMovement(assignment.taskId, owner.epoch, movement, nonce)
    }

    internal fun settleMovement(assignment: CloudAssignment, runKey: String, nonce: String, observed: Boolean): Boolean =
        stopFence.settleMovement(assignment.taskId, nonce, observed && isActiveClaimCurrent(assignment, runKey))

    /** Every inference retry and pause transition belongs to one consumed acceptance, never its successor. */
    fun executionApi(assignment: CloudAssignment): CloudApi {
        val binding = synchronized(this) { active?.takeIf { it.assignment === assignment } }
        return api.restrictedTo {
            synchronized(this) {
                binding != null && active === binding && isActiveClaimCurrent(binding.taskId, binding.runKey)
            }
        }
    }

    fun taskIdForRun(runKey: String): String? = active?.takeIf { it.runKey == runKey }?.taskId

    /** Bind both notification and screen to the exact local wait shown when their controls were rendered. */
    @Synchronized fun heldToken(runKey: String, value: TaskState.Held): Int {
        if (active?.takeIf { it.runKey == runKey }?.general != true) return System.identityHashCode(value) and Int.MAX_VALUE
        return held?.takeIf { it.runKey == runKey && it.state === value }?.token ?: run {
            nextHoldToken = if (nextHoldToken == Int.MAX_VALUE) 1 else nextHoldToken + 1
            held = Hold(runKey, value, nextHoldToken)
            nextHoldToken
        }
    }

    @Synchronized fun allowResume(runKey: String, addressed: Boolean, value: TaskState?, token: Int?): Boolean {
        val activeRun = active?.takeIf { it.runKey == runKey }
        if (activeRun != null && !isActiveClaimCurrent(activeRun.taskId, runKey)) return false
        val run = activeRun?.takeIf { it.general }
        if (run == null) return token == null || value is TaskState.Held && (System.identityHashCode(value) and Int.MAX_VALUE) == token
        val wait = held ?: return false
        if (!addressed || run.taskId in locallyStopped || token == null || wait.used || wait.token != token ||
            wait.runKey != runKey || wait.state !== value || !wait.state.reason.resumable) return false
        wait.used = true
        return true
    }

    @Synchronized fun requestTakeover() {
        if (active != null) takeoverRequested.set(true)
    }

    @Synchronized fun takePauseRequest(assignment: CloudAssignment, runKey: String) =
        isActiveClaimCurrent(assignment, runKey) && takeoverRequested.getAndSet(false)

    /** Consume exactly once. STOP blocks actions, not a terminal receipt under the same authenticated identity. */
    fun finishActive(assignment: CloudAssignment, feedback: CloudFeedback?) {
        val (origin, terminal) = synchronized(this) {
            val run = active?.takeIf { it.assignment === assignment } ?: return
            val identity = deviceToken?.takeIf { currentClaim(run.owner, run.epoch) }
                ?.let { ClaimIdentity(run.owner, run.epoch, it) }
            val current = isActiveClaimCurrent(assignment, run.runKey)
            active = null
            held = null
            if (run.stopRequested) latchLocalStop(run.taskId)
            if (identity == null || feedback == null || feedback.taskId != run.taskId) return
            // STOP may arrive between verification and retirement. Do not lose a real guard event
            // or claim that native work was undone, but never publish a stale task success.
            val receipt = if (feedback.status == CloudOutcome.VERIFIED_DONE && (!current || run.stopRequested)) {
                feedback.copy(status = CloudOutcome.PARTIAL_DONE, errorCode = "COMPLETION_UNCONFIRMED", observedEvidence = null)
            } else feedback
            identity to receipt
        }
        report(terminal, origin)
    }

    private fun report(feedback: CloudFeedback, origin: ClaimIdentity) {
        app.appScope.launch(Dispatchers.IO) {
            val bound = identityApi(origin)
            repeat(4) { retry ->
                try {
                    bound.feedback(feedback, origin.credential)
                    // The server may store a human hold instead of the feedback's reported terminal.
                    // Observe the status endpoint; never derive VERIFIED_DONE or FAILED from local outcome.
                    refreshReceipt(origin.owner, feedback.taskId, origin)
                    val ota = attempt { bound.latest() }
                    synchronized(this@MikaCloudRuntime) {
                        if (!matchesIdentity(origin)) return@launch
                        if (ota != null) mutable.update { it.copy(ota = ota) }
                    }
                    refreshAccount(origin)
                    return@launch
                } catch (e: CancellationException) {
                    throw e
                } catch (e: CloudHttpError) {
                    if (e.status in 400..499 && e.status != 429) return@launch
                } catch (_: Exception) { }
                if (retry < 3) delay(1_000L shl retry)
            }
        }
    }

    private fun shellAlive(): Boolean = V33PlanGesture.isShellAlive(app.phone.hub.shell.value)

    private fun canClaim(): Boolean {
        val current = state.value
        if (!stopFence.ready || current.debugDirect || deviceToken == null || current.device == null ||
            current.ota?.minVersionCode?.let { it > BuildConfig.VERSION_CODE } == true) return false
        if ((ScreenAccessibility.instance.value == null && !shellAlive()) || FeatureFlags.get(app).quitRequested() || MikaPause.get(app).paused()) return false
        return app.getSystemService(PowerManager::class.java).isInteractive && !app.getSystemService(KeyguardManager::class.java).isDeviceLocked
    }

    private suspend fun takeNext() {
        val ticket = TaskService.reserveStart() ?: return
        val expiresAt = android.os.SystemClock.elapsedRealtime() + 18_000L
        var assignment: CloudAssignment? = null
        var handed = false
        var identity: ClaimIdentity? = null
        try {
            val origin = synchronized(this) {
                val owner = state.value.device?.id ?: return
                val credential = deviceToken ?: return
                ClaimIdentity(owner, identityEpoch, credential)
            }
            identity = origin
            val link = executionLink(origin) ?: return
            val now = SystemClock.elapsedRealtime()
            val request = claimRequestId?.takeIf { claimRequestEpoch === link && now - claimAmbiguousAt < 18_000 }
                ?: CloudApi.newRequestId().also {
                    claimRequestId = it
                    claimAmbiguousAt = now
                    claimRequestEpoch = link
                }
            val bound = identityApi(origin).restrictedTo { synchronized(this) { linkCurrent(link) } }
            val response = withTimeoutOrNull(2_500) {
                listOf(bound.claim(request, origin.credential, link.signer?.session))
            } ?: return
            claimRequestId = null
            val claimed = response.single() ?: return
            assignment = claimed
            claimed.workflow.validate(BuildConfig.VERSION_CODE)
            check(claimed.isOwnSettingsRead())
            val projected = PendingClaim(link, now, minOf(expiresAt, now + CONTROL_WINDOW_MS), claimed)
            val previouslyVisible = synchronized(this) {
                if (!admissible(projected)) return
                receipts.value.any { it.taskId == claimed.taskId }
            }
            // No runtime lock during flash I/O. Only the first sealed claim may publish a ticket;
            // stop, expiry and account changes during the commit are checked again below.
            if (!stopFence.sealClaim(claimed.taskId, origin.epoch, previouslyVisible,
                    link.signer?.binding(claimed.taskId))) {
                synchronized(this) {
                    if (matchesIdentity(origin) && stopFence.ready) {
                        mutable.update { it.copy(fencedTaskId = claimed.taskId) }
                    }
                }
                // Neither redispatch nor claim a terminal outcome. Relay's original lease can expire.
                return
            }
            synchronized(this) {
                if (!admissible(projected)) return
                check(canClaim())
                if (link.signer != null) {
                    proofLinks[claimed.taskId] = link
                    if (proofLinks.size > CloudReceiptHistory.LIMIT) proofLinks.remove(proofLinks.keys.first())
                }
                history.record(origin.owner, CloudTaskReceipt(claimed.taskId, claimed.workflow.id,
                    claimed.workflow.version, claimed.status))
                pending[ticket] = projected
            }
            val conversation = ConversationStore.shared(app).newConversation()
            val goal = claimed.input.takeUnless { it == claimed.workflow.id || it.isBlank() } ?: "执行已授权任务"
            handed = withContext(Dispatchers.Main.immediate) {
                if (!hasAssignment(ticket)) false else {
                    TaskService.startReserved(app, ticket, goal, conversation, ExecutionMode.MainScreen)
                    true
                }
            }
            if (!handed) return
            app.appScope.launch {
                delay((expiresAt - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L))
                val unclaimed = pending.remove(ticket) ?: return@launch
                TaskService.releaseStartReservation(ticket)
                reportAdmissionFailure(unclaimed.assignment, origin, "LOCAL_ADMISSION_TIMEOUT")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            val origin = identity
            if (origin != null) assignment?.let { reportAdmissionFailure(it, origin, "LOCAL_ADMISSION_FAILED") }
        } finally {
            if (!handed) {
                pending.remove(ticket)
                TaskService.releaseStartReservation(ticket)
            }
        }
    }

    private fun reportAdmissionFailure(item: CloudAssignment, origin: ClaimIdentity, reason: String) {
        app.appScope.launch(Dispatchers.IO) {
            if (!synchronized(this@MikaCloudRuntime) { currentClaim(origin.owner, origin.epoch) }) return@launch
            // Do not send an old claim's failure under a later credential. If unreachable, Relay expiry owns reconciliation.
            attempt { api.feedback(failed(item, reason), origin.credential) }
        }
    }

    private fun failed(item: CloudAssignment, code: String) =
        CloudFeedback(item.taskId, CloudOutcome.FAILED, item.workflow.preconditions.targetPackage, "unknown", code)

    private suspend fun ensureCredential() = registration.run {
        if (deviceToken != null) return@run
        withContext(Dispatchers.IO) {
            try {
                val restored = if (restorePending) restoreCredential() else null
                // A failed SharedPreferences.commit can still update its in-process map.
                // Never re-adopt that uncommitted token from memory on manual retry.
                restorePending = false
                val credential = restored ?: registerFreshInstall()
                synchronized(this@MikaCloudRuntime) {
                    setClaimCredential(credential)
                    mutable.update { it.copy(error = null) }
                }
            } catch (e: Exception) {
                val code = registrationError(e) // rethrows cancellation, never exposes raw messages
                mutable.update { it.copy(error = code, accountReachable = false) }
            }
        }
    }

    private fun restoreCredential(): InstallCredential? = registrationStep("REGISTER_STORAGE_FAILED") {
        prefs.getString("device", null)?.let {
            val plaintext = try {
                cipher.decrypt(Base64.decode(it, Base64.NO_WRAP))
            } catch (_: javax.crypto.AEADBadTagException) {
                // Restored preferences without the original AndroidKeyStore key.
                // A new proof, not the unauthenticated backup, must establish identity.
                return@registrationStep null
            }
            InstallCredential.decode(plaintext) {
                val id = Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID)
                require(!id.isNullOrBlank())
                planHash("mika-beta-device:$id".toByteArray())
            }
        }
    }

    private suspend fun registerFreshInstall(): InstallCredential {
        val identity = DeviceIdentity()
        val pub = registrationStep("REGISTER_KEYSTORE_FAILED") { identity.publicKey() }
        val fingerprint = installFingerprint(pub)
        val client = cloudApi(fingerprint)
        val challenge = client.deviceChallenge(pub)
        require(challenge.size == 32)
        val signature = registrationStep("REGISTER_KEYSTORE_FAILED") { identity.sign(challenge) }
        val (token, deviceID) = client.registerDevice(pub, challenge, signature)
        val credential = InstallCredential(token, fingerprint)
        registrationStep("REGISTER_STORAGE_FAILED") {
            val sealed = cipher.encrypt(credential.encode())
            check(prefs.edit().putString("device", Base64.encodeToString(sealed, Base64.NO_WRAP))
                .putString("receipt_scope", CloudReceiptHistory.scopeKey(deviceID)).commit())
        }
        return credential
    }

    private suspend inline fun <T> attempt(crossinline block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) { null }

    private fun code(error: Exception) = (error as? CloudHttpError)?.code ?: "CLOUD_CONNECTION_FAILED"

    private companion object {
        const val CONTROL_WINDOW_MS = 12_000L
    }
}

/** C02-1: both the release and the .dev variant run the same universal agent core. */
internal fun isUnifiedAgentCoreEnabled(packageName: String): Boolean =
    packageName == "com.wangzan101.mika" || packageName == "com.wangzan101.mika.dev"

/** Keep active tasks seamless across Relay hotfixes or UI foregrounding: never churn live credentials mid-run. */
internal fun shouldDeferCredentialRefresh(taskBusy: Boolean, hasToken: Boolean, hasDevice: Boolean): Boolean =
    taskBusy && hasToken && hasDevice

internal fun shouldPreserveActiveSessionOnAuthStatus(taskBusy: Boolean): Boolean = taskBusy
