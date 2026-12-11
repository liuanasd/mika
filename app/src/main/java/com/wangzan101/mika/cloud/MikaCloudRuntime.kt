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
import com.wangzan101.mika.core.cloud.CloudAssignment
import com.wangzan101.mika.core.cloud.CloudDevice
import com.wangzan101.mika.core.cloud.CloudFeedback
import com.wangzan101.mika.core.cloud.CloudHttpError
import com.wangzan101.mika.core.cloud.CloudTaskReceipt
import com.wangzan101.mika.core.cloud.CloudOta
import com.wangzan101.mika.core.cloud.CloudOutcome
import com.wangzan101.mika.core.cloud.CloudWorkflow
import com.wangzan101.mika.core.net.NetProxy
import com.wangzan101.mika.record.RunUploader
import com.wangzan101.mika.core.run.ExecutionMode
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.KeystoreKeyCipher
import com.wangzan101.mika.settings.MikaPause
import com.wangzan101.mika.task.TaskService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

private const val MAX_CLOUD_INPUT = 1200

internal data class BetaState(
    val device: CloudDevice? = null,
    val ota: CloudOta? = null,
    val debugDirect: Boolean = false,
    val workflows: List<CloudWorkflow> = emptyList(),
    val error: String? = null,
    val accountVerifiedAtMs: Long? = null,
    val accountReachable: Boolean? = null,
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
    private val checkingHistory = AtomicBoolean()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val pending = ConcurrentHashMap<String, CloudAssignment>()
    private val takeoverRequested = AtomicBoolean()
    @Volatile private var activeTaskId: String? = null
    private var claimRequestId: String? = null
    private var claimAmbiguousAt = 0L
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
            deviceToken = restoreToken()
            if (deviceToken != null) history.restoreCached(prefs.getString("receipt_scope", null))
            refresh()
            RunUploader.shared(app).flush(api) { deviceToken != null }
            while (isActive) {
                if (canClaim()) takeNext()
                withTimeoutOrNull(5_000) { wake.receive() }
                RunUploader.shared(app).flush(api) { deviceToken != null }
            }
        }
    }

    suspend fun activate(invite: String) = withContext(Dispatchers.IO) {
        try {
            if (deviceToken != null) {
                val topped = api.topUp(invite)
                mutable.update { it.copy(device = topped, error = null) }
                refresh()
                wake.trySend(Unit)
                return@withContext
            }
            val result = api.redeem(invite)
            val encrypted = cipher.encrypt(result.token.toByteArray())
            check(prefs.edit().putString("device", Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .putString("receipt_scope", CloudReceiptHistory.scopeKey(result.id)).commit())
            deviceToken = result.token
            history.bind(result.id)
            mutable.update { it.copy(device = result.device(), error = null) }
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
        val identity = deviceToken ?: return
        try {
            val account = api.device()
            if (deviceToken != identity) return
            history.bind(account.id)
            val scope = CloudReceiptHistory.scopeKey(account.id)
            if (prefs.getString("receipt_scope", null) != scope) prefs.edit().putString("receipt_scope", scope).apply()
            // List metadata carries only IDs and numerical boundaries to the UI. Claim fetches a fresh version.
            val workflows = api.workflows().map { it.copy(systemPrompt = "", appIntents = emptyList(), rules = emptyList()) }
            if (deviceToken != identity) return
            mutable.update { it.copy(device = account, workflows = workflows, error = null,
                accountVerifiedAtMs = System.currentTimeMillis(), accountReachable = true) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: CloudHttpError) {
            if (deviceToken != identity) return
            if (e.status == 401) {
                deviceToken = null
                prefs.edit().remove("device").remove("receipt_scope").apply()
                history.bind(null)
                mutable.update { it.copy(device = null, workflows = emptyList(), error = e.code,
                    accountVerifiedAtMs = null, accountReachable = false) }
            } else mutable.update { it.copy(error = e.code, accountReachable = false) }
        } catch (e: Exception) {
            if (deviceToken == identity) mutable.update { it.copy(error = code(e), accountReachable = false) }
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

    private suspend fun refreshReceipt(owner: String?, id: String) {
        if (owner == null || state.value.device?.id != owner) return
        val attemptedAt = System.currentTimeMillis()
        try {
            history.record(owner, api.taskStatus(id), attemptedAt)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            history.unavailable(owner, id, attemptedAt)
        }
    }

    /** Returns the dispatch outcome, not the result of a subsequent account/catalog refresh. */
    suspend fun submit(workflow: String, input: String): String? {
        val block = when {
            app.teachReady && app.teach.blocksTasks() -> "TEACHING_IN_PROGRESS"
            MikaPause.get(app).paused() -> "MIKA_PAUSED"
            app.taskState.busy.value -> "DEVICE_BUSY"
            !canClaim() -> "DEVICE_NOT_READY"
            workflow.isBlank() || state.value.workflows.none { it.id == workflow } -> "NO_CLOUD_WORKFLOW"
            else -> null
        }
        if (block != null) {
            mutable.update { it.copy(error = block) }
            return block
        }
        return try {
            val owner = state.value.device?.id
            val identity = deviceToken
            api.dispatchReceipt(workflow, input)?.let { if (identity == deviceToken) history.record(owner, it) }
            wake.trySend(Unit)
            // The POST was accepted. Account/catalog readback must not turn it into a failed submission.
            app.appScope.launch(Dispatchers.IO) { refresh() }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val error = code(e)
            mutable.update { it.copy(error = error) }
            error
        }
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
    suspend fun handOffToCloud(goal: String): String? = withContext(Dispatchers.IO) {
        if (deviceToken == null) return@withContext "DEVICE_NOT_ACTIVATED"
        try {
            var workflow = state.value.workflows.firstOrNull()?.id
            if (workflow == null) {
                workflow = api.workflows().firstOrNull()?.id
            }
            if (workflow == null) return@withContext "NO_CLOUD_WORKFLOW"
            api.dispatch(workflow, goal.take(MAX_CLOUD_INPUT))
            wake.trySend(Unit)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            code(e)
        }
    }

    fun hasAssignment(ticket: String?): Boolean = ticket != null && pending.containsKey(ticket)

    fun accept(ticket: String?): CloudAssignment? = ticket?.let(pending::remove)?.also {
        takeoverRequested.set(false)
        activeTaskId = it.taskId
    }

    fun requestTakeover() {
        if (activeTaskId != null) takeoverRequested.set(true)
    }

    fun takePauseRequest(taskId: String) = activeTaskId == taskId && takeoverRequested.getAndSet(false)

    fun finishActive(taskId: String) {
        if (activeTaskId == taskId) activeTaskId = null
    }

    fun report(feedback: CloudFeedback) {
        app.appScope.launch(Dispatchers.IO) {
            repeat(4) { attempt ->
                try {
                    val owner = state.value.device?.id
                    api.feedback(feedback)
                    // The server may store a human hold instead of the feedback's reported terminal.
                    // Observe the status endpoint; never derive VERIFIED_DONE or FAILED from local outcome.
                    refreshReceipt(owner, feedback.taskId)
                    refresh()
                    return@launch
                } catch (e: CancellationException) {
                    throw e
                } catch (e: CloudHttpError) {
                    if (e.status in 400..499 && e.status != 429) return@launch
                } catch (_: Exception) { }
                delay(1_000L shl attempt)
            }
        }
    }

    private fun canClaim(): Boolean {
        if (state.value.debugDirect || deviceToken == null || state.value.ota?.minVersionCode?.let { it > BuildConfig.VERSION_CODE } == true) return false
        if (ScreenAccessibility.instance.value == null || FeatureFlags.get(app).quitRequested() || MikaPause.get(app).paused()) return false
        return app.getSystemService(PowerManager::class.java).isInteractive && !app.getSystemService(KeyguardManager::class.java).isDeviceLocked
    }

    private suspend fun takeNext() {
        val ticket = TaskService.reserveStart() ?: return
        var assignment: CloudAssignment? = null
        var handed = false
        try {
            val now = android.os.SystemClock.elapsedRealtime()
            val request = claimRequestId?.takeIf { now - claimAmbiguousAt < 18_000 } ?: CloudApi.newRequestId().also {
                claimRequestId = it
                claimAmbiguousAt = now
            }
            // Keep the same request identity across a lost response while promptly releasing the local reservation.
            val owner = state.value.device?.id
            val identity = deviceToken
            val response = withTimeoutOrNull(2_500) { listOf(api.claim(request)) } ?: return
            claimRequestId = null
            val claimed = response.single() ?: return
            assignment = claimed
            claimed.workflow.validate(BuildConfig.VERSION_CODE)
            if (identity == deviceToken) history.record(owner, CloudTaskReceipt(claimed.taskId, claimed.workflow.id,
                claimed.workflow.version, claimed.status))
            check(canClaim())
            pending[ticket] = claimed
            val conversation = ConversationStore.shared(app).newConversation()
            val goal = claimed.input.ifBlank { claimed.workflow.id }
            withContext(Dispatchers.Main.immediate) {
                TaskService.startReserved(app, ticket, goal, conversation, ExecutionMode.MainScreen)
            }
            handed = true
            app.appScope.launch {
                delay(18_000)
                val unclaimed = pending.remove(ticket) ?: return@launch
                TaskService.releaseStartReservation(ticket)
                report(failed(unclaimed, "LOCAL_ADMISSION_TIMEOUT"))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            assignment?.let { report(failed(it, "LOCAL_ADMISSION_FAILED")) }
        } finally {
            if (!handed) {
                pending.remove(ticket)
                TaskService.releaseStartReservation(ticket)
            }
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
