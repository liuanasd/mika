package com.wangzan101.mika.cloud

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import android.provider.Settings
import android.util.Base64
import com.wangzan101.mika.BuildConfig
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.core.cloud.CloudApi
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.cloud.CloudAssignment
import com.wangzan101.mika.core.cloud.CloudDevice
import com.wangzan101.mika.core.cloud.CloudFeedback
import com.wangzan101.mika.core.cloud.CloudHttpError
import com.wangzan101.mika.core.cloud.CloudTaskReceipt
import com.wangzan101.mika.core.cloud.CloudOta
import com.wangzan101.mika.core.cloud.CloudOutcome
import com.wangzan101.mika.core.cloud.CloudUserRating
import com.wangzan101.mika.core.cloud.GeneralExploreBoundary
import com.wangzan101.mika.core.net.NetProxy
import com.wangzan101.mika.record.RunUploader
import com.wangzan101.mika.core.run.ExecutionMode
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.KeystoreKeyCipher
import com.wangzan101.mika.settings.MikaPause
import com.wangzan101.mika.task.TaskService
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
    // Excludes the claimant only during an explicitly requested data-use review. Neither
    // emergency stop nor receipt/status refresh takes this lock. No authorization is
    // inferred from the dashboard submit button, device registration or historical data.
    private val reviewLane = Mutex()
    internal val consentBook = KnowledgeConsentBook(app)
    private val review = MutableStateFlow<KnowledgeTaskReview?>(null)
    val knowledgeReview = review.asStateFlow()
    private val checkingHistory = AtomicBoolean()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private data class PendingClaim(val owner: String, val epoch: Any, val expiresAtMs: Long, val assignment: CloudAssignment)
    private class ClaimIdentity(val owner: String, val epoch: Any, val credential: String)
    private val pending = ConcurrentHashMap<String, PendingClaim>()
    private val takeoverRequested = AtomicBoolean()
    // Identity, not equality of a reused task ID or an equal data-class copy, binds this acceptance.
    private class Active(val assignment: CloudAssignment, val runKey: String, val owner: String, val epoch: Any,
                         val accessRevision: Long, val service: ScreenAccessibility) {
        val deadline = android.os.SystemClock.elapsedRealtime() + assignment.workflow.scope.maxDurationSec * 1_000L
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
    private val fingerprint by lazy {
        val scopedId = Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID)
        require(!scopedId.isNullOrBlank())
        MessageDigest.getInstance("SHA-256").digest("mika-beta-device:$scopedId".toByteArray()).joinToString("") { "%02x".format(it) }
            .also { check(fingerprints.matches(it)) }
    }
    @Volatile private var deviceToken: String? = null
    internal val api by lazy { CloudApi(fingerprint, BuildConfig.VERSION_CODE, { deviceToken }, http = NetProxy.shared.client()) }

    init {
        app.appScope.launch(Dispatchers.IO) {
            val restored = restoreToken()
            synchronized(this@MikaCloudRuntime) {
                if (deviceToken == null && restored != null) setClaimCredential(restored)
            }
            if (deviceToken != null) history.restoreCached(prefs.getString("receipt_scope", null))
            // No admission until local stop state and any legacy receipt IDs have been reconciled.
            stopFence.restore(receipts.value)
            refresh()
            RunUploader.shared(app).flush(api) { deviceToken != null }
            var accountRetryMs = 10_000L
            var nextAccountRead = android.os.SystemClock.elapsedRealtime() + accountRetryMs
            while (isActive) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (deviceToken != null && state.value.device == null && now >= nextAccountRead) {
                    refreshAccount()
                    accountRetryMs = (accountRetryMs * 2).coerceAtMost(60_000L)
                    nextAccountRead = android.os.SystemClock.elapsedRealtime() + accountRetryMs
                } else if (state.value.device != null) {
                    accountRetryMs = 10_000L
                    nextAccountRead = now + accountRetryMs
                }
                if (canClaim() && reviewLane.tryLock()) {
                    try { if (canClaim() && !app.appAccess.sensitiveUi) takeNext() }
                    finally { reviewLane.unlock() }
                }
                withTimeoutOrNull(5_000) { wake.receive() }
                RunUploader.shared(app).flush(api) { deviceToken != null }
            }
        }
    }

    suspend fun activate(invite: String) = withContext(Dispatchers.IO) {
        try {
            val (startingEpoch, credential) = synchronized(this@MikaCloudRuntime) { identityEpoch to deviceToken }
            if (credential != null) {
                val topped = api.topUp(invite, credential)
                synchronized(this@MikaCloudRuntime) {
                    if (startingEpoch !== identityEpoch) return@withContext
                    setClaimOwner(topped.id)
                    mutable.update { it.copy(device = topped, error = null) }
                }
                refresh()
                wake.trySend(Unit)
                return@withContext
            }
            val result = api.redeem(invite)
            val encrypted = cipher.encrypt(result.token.toByteArray())
            synchronized(this@MikaCloudRuntime) {
                if (startingEpoch !== identityEpoch) return@withContext
                check(prefs.edit().putString("device", Base64.encodeToString(encrypted, Base64.NO_WRAP))
                    .putString("receipt_scope", CloudReceiptHistory.scopeKey(result.id)).commit())
                setClaimCredential(result.token)
                setClaimOwner(result.id)
                history.bind(result.id)
                mutable.update { it.copy(device = result.device(), error = null) }
            }
            refresh()
            wake.trySend(Unit)
            Unit
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            mutable.update { it.copy(error = code(e)) }
        }
    }

    suspend fun refresh() {
        val ota = attempt { api.latest() }
        if (ota != null) mutable.update { it.copy(ota = ota) }
        refreshAccount()
    }

    private suspend fun refreshAccount(expected: ClaimIdentity? = null) {
        val (epoch, credential) = synchronized(this) {
            if (expected != null && !matchesIdentity(expected)) return
            identityEpoch to (deviceToken ?: return)
        }
        try {
            val account = api.device(credential)
            synchronized(this) {
                if (identityEpoch !== epoch) return
                setClaimOwner(account.id)
                history.bind(account.id)
                val scope = CloudReceiptHistory.scopeKey(account.id)
                if (prefs.getString("receipt_scope", null) != scope) prefs.edit().putString("receipt_scope", scope).apply()
                // The handset needs an authenticated account, not a catalog, to submit a natural-language goal.
                mutable.update { it.copy(device = account, error = null,
                    accountVerifiedAtMs = System.currentTimeMillis(), accountReachable = true) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: CloudHttpError) {
            synchronized(this) {
                if (identityEpoch !== epoch) return
                if (e.status == 401) {
                    setClaimCredential(null)
                    setClaimOwner(null)
                    prefs.edit().remove("device").remove("receipt_scope").apply()
                    history.bind(null)
                    mutable.update { it.copy(device = null, error = e.code,
                        accountVerifiedAtMs = null, accountReachable = false) }
                } else mutable.update { it.copy(error = e.code, accountReachable = false) }
            }
        } catch (e: Exception) {
            synchronized(this) {
                if (identityEpoch === epoch) mutable.update { it.copy(error = code(e), accountReachable = false) }
            }
        }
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
        val origin = synchronized(this) {
            if (owner == null || state.value.device?.id != owner) return
            val binding = expected ?: ClaimIdentity(owner, identityEpoch, deviceToken ?: return)
            if (binding.owner != owner || !matchesIdentity(binding)) return
            binding
        }
        val attemptedAt = System.currentTimeMillis()
        try {
            val receipt = identityApi(origin).taskStatus(id)
            val drain = synchronized(this) {
                if (!matchesIdentity(origin)) return
                history.record(origin.owner, receipt, attemptedAt)
                // A remote cancellation is a reason to close local admission, not evidence that
                // a native action was stopped. Ignore mismatched or superseded history rows.
                if (receipt.status != "CANCELLED" || receipts.value.none {
                        it.taskId == id && it.status == receipt.status &&
                            it.workflowId == receipt.workflowId && it.workflowVersion == receipt.workflowVersion
                    }) return@synchronized null
                latchLocalStop(id)
                active?.takeIf { it.taskId == id && it.owner == origin.owner && it.epoch === origin.epoch }
                    ?.also { it.stopRequested = true }?.runKey
            }
            if (drain != null) runCatching { TaskService.cancel(app, drain) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            synchronized(this) {
                if (matchesIdentity(origin)) history.unavailable(origin.owner, id, attemptedAt)
            }
        }
    }

    val consentScope: String? get() = if (deviceToken == null) null else
        CloudReceiptHistory.scopeKey(state.value.device?.id)
            ?: prefs.getString("receipt_scope", null)?.takeIf(fingerprints::matches)

    suspend fun submitIntent(input: String, dashboardEntry: Boolean = false): String? =
        dispatchIntent(input, dashboardEntry, false)

    suspend fun submitWithDataReview(input: String): String? {
        // Wait for any in-flight poll, then re-check admission before dispatch.
        return try { reviewLane.withLock { dispatchIntent(input, true, true) } }
        finally { wake.trySend(Unit) }
    }

    /** Independent of the rolling dashboard history: an old task remains withdrawable. */
    suspend fun manageKnowledge(taskId: String, expectedScope: String): Boolean = withContext(Dispatchers.IO) {
        if (!CloudTaskReceipt.ID.matches(taskId) || expectedScope != consentScope) return@withContext false
        if (consentBook.readFor(expectedScope, taskId)?.any { it.state != KnowledgeConsentBook.State.REVOKED } != true)
            return@withContext false
        try {
            reviewLane.withLock {
                if (expectedScope != consentScope || submitting.get()) return@withLock false
                val origin = synchronized(this@MikaCloudRuntime) {
                    state.value.device?.id?.let { owner ->
                        deviceToken?.let { ClaimIdentity(owner, identityEpoch, it) }
                    }
                }
                showKnowledgeReview(taskId, false, expectedScope, origin)
            }
        } finally { wake.trySend(Unit) }
    }

    private suspend fun showKnowledgeReview(
        taskId: String, newTask: Boolean, ownerScope: String, origin: ClaimIdentity?,
    ): Boolean {
        if (newTask && (origin == null || state.value.device?.knowledgeCapability != true ||
                android.os.Build.VERSION.SDK_INT < 31)) return false
        val epoch = synchronized(this) { identityEpoch }
        fun current() = synchronized(this@MikaCloudRuntime) {
            identityEpoch === epoch && (origin == null || matchesIdentity(origin)) && ownerScope == consentScope &&
                active == null && pending.isEmpty() && !app.taskState.busy.value &&
                !app.phone.smsLogin.privateLoginActive &&
                (!newTask || (taskId !in locallyStopped && !stopFence.blocks(taskId) &&
                    receipts.value.any { it.taskId == taskId && it.status == "QUEUED" && !it.refreshUnavailable }))
        }
        if (!current() || app.appAccess.sensitiveUi) return false
        val access = app.appAccess.current().revision
        fun eligible() = current() && origin != null && state.value.device?.knowledgeCapability == true &&
            state.value.accountReachable == true && (!newTask || canClaim() && app.appAccess.current().let {
                it.available && it.revision == access && it.denial(GeneralExploreBoundary.SETTINGS) == null
            })
        if (newTask && !eligible()) return false
        val draft = KnowledgeTaskReview(taskId, ownerScope, newTask, consentBook,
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
    private suspend fun dispatchIntent(input: String, dashboardEntry: Boolean, offerReview: Boolean): String? =
        withContext(Dispatchers.IO) {
        val origin = synchronized(this@MikaCloudRuntime) {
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
        if (!submitting.compareAndSet(false, true)) return@withContext "SUBMIT_IN_PROGRESS"
        try {
            val digest = MessageDigest.getInstance("SHA-256").digest(goal.toByteArray()).joinToString("") { "%02x".format(it) }
            val request = ambiguousSubmit?.takeIf { it.device == owner && it.digest == digest }
                ?: IntentAttempt(owner, digest, CloudApi.newRequestId()).also { ambiguousSubmit = it }
            val receipt = identityApi(origin).dispatchIntent(goal, request.id, dashboardEntry = dashboardEntry)
            if (receipt != null) {
                // An idempotent dispatch retry can see RUNNING while this session's first claim is in flight.
                val awaitingClaim = receipt.status == "QUEUED" || receipt.status == "RUNNING"
                val witnessed = stopFence.witness(receipt.taskId, origin.epoch, awaitingClaim)
                synchronized(this@MikaCloudRuntime) {
                    if (!matchesIdentity(origin)) return@withContext "DEVICE_NOT_ACTIVATED"
                    history.record(owner, receipt)
                    ambiguousSubmit = null
                }
                if (!witnessed) return@withContext if (stopFence.ready) "TASK_FENCED" else "E_STORAGE_UNAVAILABLE"
                if (offerReview && receipt.status == "QUEUED") {
                    // Already accepted. Permission UI is optional and can never turn this
                    // receipt into an ambiguous submission or cause a duplicate dispatch.
                    try {
                        CloudReceiptHistory.scopeKey(owner)?.let {
                            showKnowledgeReview(receipt.taskId, true, it, origin)
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* no implicit permission on failure */ }
                }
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
                identityApi(origin).cancelTask(taskId)
                synchronized(this@MikaCloudRuntime) {
                    if (!matchesIdentity(origin)) return@async StopReceipt.REQUESTED
                    // cancelTask requires the exact task ID and CANCELLED status, not just HTTP 2xx.
                    history.record(origin.owner, CloudTaskReceipt(taskId, target.workflowId, target.version, "CANCELLED"))
                }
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

    // Only called under the runtime monitor. A new epoch also fences logout/re-login of the same owner.
    private fun latchLocalStop(taskId: String): Boolean {
        review.value?.takeIf { it.newTask && it.taskId == taskId }?.close()
        val first = locallyStopped.add(taskId)
        if (first) stopFence.request(taskId)
        if (locallyStopped.size > 64) {
            // Do not resurrect a pending admission when trimming older task fences.
            locallyStopped.firstOrNull { id ->
                id != taskId && id != active?.taskId && pending.values.none { it.assignment.taskId == id }
            }?.let { locallyStopped.remove(it) }
        }
        return first
    }

    private fun retireClaimIdentity() {
        identityEpoch = Any()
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

    private fun setClaimCredential(credential: String?) {
        if (deviceToken != credential) retireClaimIdentity()
        deviceToken = credential
    }

    private fun setClaimOwner(owner: String?) {
        if (state.value.device?.id != owner) retireClaimIdentity()
    }

    private fun currentClaim(owner: String, epoch: Any): Boolean =
        identityEpoch === epoch && deviceToken != null && state.value.device?.id == owner

    // Must hold the runtime monitor. A token string alone cannot disambiguate a new session.
    private fun matchesIdentity(origin: ClaimIdentity): Boolean =
        currentClaim(origin.owner, origin.epoch) && deviceToken == origin.credential

    private fun identityApi(origin: ClaimIdentity): CloudApi =
        api.restrictedTo { synchronized(this) { matchesIdentity(origin) } }

    private fun admissible(claim: PendingClaim): Boolean =
        currentClaim(claim.owner, claim.epoch) && !stopFence.blocks(claim.assignment.taskId) &&
            claim.assignment.taskId !in locallyStopped &&
            android.os.SystemClock.elapsedRealtime() < claim.expiresAtMs

    @Synchronized fun hasAssignment(ticket: String?): Boolean =
        ticket?.let(pending::get)?.let(::admissible) == true

    @Synchronized fun accept(ticket: String?, runKey: String): CloudAssignment? {
        val claim = ticket?.let(pending::remove)?.takeIf(::admissible) ?: return null
        if (active != null || !canClaim()) return null
        val assignment = claim.assignment
        val service = ScreenAccessibility.instance.value ?: return null
        val access = app.appAccess.current().takeIf { it.available } ?: return null
        takeoverRequested.set(false)
        active = Active(assignment, runKey, claim.owner, claim.epoch, access.revision, service)
        held = null
        return assignment
    }

    @Synchronized fun isActiveClaimCurrent(taskId: String, runKey: String? = null): Boolean {
        val run = active ?: return false
        return run.taskId == taskId && (runKey == null || run.runKey == runKey) &&
            !run.stopRequested && !stopFence.blocks(taskId) && taskId !in locallyStopped && currentClaim(run.owner, run.epoch) &&
            android.os.SystemClock.elapsedRealtime() < run.deadline && ScreenAccessibility.instance.value === run.service &&
            app.appAccess.current().let { it.available && it.revision == run.accessRevision } &&
            !app.appAccess.sensitiveUi && !app.phone.smsLogin.privateLoginActive &&
            !FeatureFlags.get(app).quitRequested() && !MikaPause.get(app).paused() && !run.stopRequested
    }

    /** Local callbacks must belong to this exact acceptance, not merely an equal deserialized task. */
    @Synchronized internal fun isActiveClaimCurrent(assignment: CloudAssignment, runKey: String): Boolean =
        active?.assignment === assignment && isActiveClaimCurrent(assignment.taskId, runKey)

    @Synchronized internal fun pauseRequested(assignment: CloudAssignment, runKey: String): Boolean =
        takeoverRequested.get() || !isActiveClaimCurrent(assignment, runKey)

    /** IO only. Never hold the runtime or STOP monitor across a disk write. */
    internal fun reserveMovement(assignment: CloudAssignment, runKey: String,
                                 movement: CloudStopFence.Movement, nonce: String): Boolean {
        val owner = active ?: return false
        if (owner.assignment !== assignment || !isActiveClaimCurrent(assignment, runKey)) return false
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

    private fun canClaim(): Boolean {
        val current = state.value
        if (!stopFence.ready || current.debugDirect || deviceToken == null || current.device == null ||
            current.ota?.minVersionCode?.let { it > BuildConfig.VERSION_CODE } == true) return false
        if (ScreenAccessibility.instance.value == null || FeatureFlags.get(app).quitRequested() || MikaPause.get(app).paused()) return false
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
            val now = android.os.SystemClock.elapsedRealtime()
            val request = claimRequestId?.takeIf { claimRequestEpoch === origin.epoch && now - claimAmbiguousAt < 18_000 }
                ?: CloudApi.newRequestId().also {
                    claimRequestId = it
                    claimAmbiguousAt = now
                    claimRequestEpoch = origin.epoch
                }
            // Preserve idempotency only within the authenticating session.
            val response = withTimeoutOrNull(2_500) { listOf(api.claim(request, origin.credential)) } ?: return
            claimRequestId = null
            val claimed = response.single() ?: return
            assignment = claimed
            claimed.workflow.validate(BuildConfig.VERSION_CODE)
            val projected = PendingClaim(origin.owner, origin.epoch, expiresAt, claimed)
            val previouslyVisible = synchronized(this) {
                if (!admissible(projected)) return
                receipts.value.any { it.taskId == claimed.taskId }
            }
            // No runtime lock during flash I/O. Only the first sealed claim may publish a ticket;
            // stop, expiry and account changes during the commit are checked again below.
            if (!stopFence.sealClaim(claimed.taskId, origin.epoch, previouslyVisible)) {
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

    private fun restoreToken(): String? = runCatching {
        prefs.getString("device", null)?.let { cipher.decrypt(Base64.decode(it, Base64.NO_WRAP)).decodeToString() }
    }.getOrNull()

    private suspend inline fun <T> attempt(crossinline block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) { null }

    private fun code(error: Exception) = (error as? CloudHttpError)?.code ?: "CLOUD_CONNECTION_FAILED"
}
