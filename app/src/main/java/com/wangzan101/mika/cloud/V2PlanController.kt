package com.wangzan101.mika.cloud

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.cap.phone.a11y.GuardedMainDisplay
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.core.cloud.CloudApi
import com.wangzan101.mika.task.TaskService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** A private, immutable PendingIntent, addressed to a specific task; no user content in extras. */
class V2StopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? MikaApp ?: return
        if (intent.action == ACTION) intent.data?.lastPathSegment?.let(app.cloud.plans::stop)
    }
    companion object { const val ACTION = "com.wangzan101.mika.STOP_PLAN_V2" }
}

internal class PlanChoice(val id: String, val options: List<Pair<String, String>>) {
    val selected = CompletableDeferred<Pair<String, String>?>()
    fun choose(value: Pair<String, String>?) {
        if (value == null || value in options) selected.complete(value)
    }
}

internal class V2PlanController(private val app: MikaApp, private val book: KnowledgeConsentBook) {
    private val journal = PlanJournal(app)
    private val mutable = MutableStateFlow<PlanStatus?>(null)
    val progress = mutable.asStateFlow()
    private val recent = MutableStateFlow<List<PlanStatus>>(emptyList())
    val history = recent.asStateFlow()
    private val selector = MutableStateFlow<PlanChoice?>(null)
    val choice = selector.asStateFlow()
    private val consent = MutableStateFlow<V2KnowledgeReview?>(null)
    val review = consent.asStateFlow()
    private class Session(val scope: String, val api: CloudApi, val id: String = "task_" + newPlanId()) {
        val stopped = AtomicBoolean()
        @Volatile var job: Job? = null
        @Volatile var attempted = false
    }
    private val active = AtomicReference<Session?>()
    val busy get() = active.get() != null

    private fun show(run: Session, state: PlanStatus) {
        if (active.get() === run && !run.stopped.get()) mutable.value = state
    }

    private fun displayStop(run: Session) {
        if (Build.VERSION.SDK_INT >= 33 && app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) return
        runCatching {
            TaskService.ensureChannels(app)
            val receiver = Intent(app, V2StopReceiver::class.java).setAction(V2StopReceiver.ACTION)
                .setData(Uri.parse("mika://plan/stop/" + run.id))
            val stop = PendingIntent.getBroadcast(app, 0, receiver, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
            val alert = Notification.Builder(app, TaskService.CHANNEL_PROGRESS)
                .setSmallIcon(R.drawable.ic_notification).setOngoing(true).setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE).setContentTitle("Mika 正在执行任务")
                .setContentText("随时可停止；已经交给系统的操作需另行核对。")
                .addAction(Notification.Action.Builder(R.drawable.ic_notification, "停止", stop).build()).build()
            app.getSystemService(NotificationManager::class.java).notify(run.id, NOTICE_ID, alert)
        }
    }

    /** Called only by the dashboard's trusted submission path while holding device admission. */
    suspend fun start(goal: String, scope: String, source: ScreenAccessibility, api: CloudApi,
              reviewRequested: Boolean, ticket: String, bindingCurrent: () -> Boolean): String? {
        val pending = runCatching { journal.pending(scope) }.getOrElse { return "E_STORAGE_UNAVAILABLE" }
        if (pending != null && !journal.reconcileLaunch(scope, pending, api) {
                !busy && app.cloud.consentScope == scope && bindingCurrent()
            }) {
            mutable.value = PlanStatus(pending, scope, 0, "UNKNOWN", "上次操作没有完整回执，请先核对手机实际结果。", true)
            return "TASK_FENCED"
        }
        val run = Session(scope, api)
        if (!active.compareAndSet(null, run)) return "DEVICE_BUSY"
        fun valid() = active.get() === run && !run.stopped.get() && bindingCurrent()
        show(run, PlanStatus(run.id, scope, 0, "RUNNING", "正在确认本次目标应用"))
        run.job = app.appScope.launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            var engine: V2PlanEngine? = null
            var outcome: PlanStatus? = null
            var lease: AutoCloseable? = null
            try {
                // Always enter the cleanup block before publication to a cancel button can race dispatch.
                delay(1)
                lease = GuardedMainDisplay.acquire()
                kotlin.run {
                    planRequire(valid(), "TASK_CHANGED", "设备或任务已变化。")
                    val (bound, options) = PlanApplications.resolve(app, goal)
                    val apps = bound.ifEmpty {
                        planRequire(options.isNotEmpty(), "APP_UNAVAILABLE", "没有可用的目标应用。")
                        val prompt = PlanChoice(run.id, options)
                        selector.value = prompt
                        val selected = try { withTimeoutOrNull(90_000L) { prompt.selected.await() } }
                            finally { selector.compareAndSet(prompt, null) }
                        if (selected == null) throw CancellationException("APP_NOT_SELECTED")
                        planRequire(!PlanPrivacy.prohibits(goal, selected.second), "USER_PROHIBITION", "该应用已被明确禁止。")
                        listOf(PlanApplications.bind(app, selected.first, selected.second))
                    }
                    planRequire(valid(), "TASK_CHANGED", "设备或任务已变化。")
                    val decision = if (reviewRequested && apps.size == 1 && Build.VERSION.SDK_INT >= 31) {
                        val item = apps.single()
                        val panel = V2KnowledgeReview(run.id, scope, item.pkg, item.version, item.signer,
                            planHash(goal.toByteArray()), book, api, ::valid)
                        val protect = app.appAccess.protectUi()
                        try {
                            consent.value = panel
                            panel.awaitConsent()
                        } finally {
                            panel.close()
                            consent.compareAndSet(panel, null)
                            protect.close()
                        }
                    } else V2Consent()
                    if (decision.cancelled) throw CancellationException("USER_STOP")
                    repeat(20) { if (app.appAccess.sensitiveUi) delay(50) }
                    planRequire(valid() && !app.appAccess.sensitiveUi, "TASK_CHANGED", "任务权限或设备状态有变化。")
                    displayStop(run)
                    val runner = V2PlanEngine(app, source, scope, run.id, goal, apps, api, journal, decision, ::valid) {
                        show(run, it)
                    }
                    engine = runner
                    outcome = runner.execute()
                }
            } catch (e: CancellationException) {
                run.stopped.set(true)
            } catch (e: Exception) {
                outcome = PlanStatus(run.id, scope, 0, "FAILED",
                    (e as? PlanHalt)?.userMessage ?: "未能核验目标应用、设备授权或本机记录，已停止。")
            } finally {
                withContext(NonCancellable) {
                    try {
                        run.attempted = engine?.attempted == true
                        val current = outcome
                        if (current != null && current.held && !run.stopped.get()) {
                            show(run, current)
                            // Local human-only handoff. There is no model-facing resume capability.
                            withTimeoutOrNull(120_000L) {
                                while (valid() && !run.stopped.get()) delay(200)
                            }
                            run.stopped.set(true)
                        }
                        val cancel = run.stopped.get() || current == null || current.state == "UNKNOWN"
                        val remote = if (cancel && run.attempted) withTimeoutOrNull(6_000) {
                            runCatching { planState(api.cancelPlanV2(run.id), run.id) }.getOrNull()
                        } else null
                        if (remote == "UNKNOWN" && current?.step == 1 && valid()) {
                            runCatching { journal.reconcileLaunch(scope, run.id, api, ::valid) }
                        }
                        val uncertain = runCatching { journal.pending(scope) == run.id }.getOrDefault(true)
                        val result = if (run.stopped.get() || current == null) {
                            val stopped = if (!run.attempted) "已停止，未向云端提交。"
                                else if (remote == "CANCELLED") "本机已停止后续操作，云端已确认取消。"
                                else "已停止后续操作，尚未确认云端取消。"
                            PlanStatus(run.id, scope, mutable.value?.step ?: 0,
                                if (!run.attempted || remote == "CANCELLED") "CANCELLED" else "UNKNOWN", stopped, uncertain)
                        } else PlanStatus(run.id, scope, current.step, current.state, current.message, uncertain)
                        if (scope == app.cloud.consentScope) {
                            mutable.value = result
                            recent.value = (listOf(result) + recent.value.filter { it.scope == scope }).take(20)
                        }
                    } finally {
                        runCatching { app.getSystemService(NotificationManager::class.java).cancel(run.id, NOTICE_ID) }
                        runCatching { lease?.close() }
                        active.compareAndSet(run, null)
                        TaskService.releaseStartReservation(ticket)
                        app.appScope.launch(Dispatchers.IO) { runCatching { app.cloud.refresh() } }
                    }
                }
            }
        }
        return null
    }

    fun stop(id: String) {
        val run = active.get()?.takeIf { it.id == id } ?: return
        run.stopped.set(true)
        consent.value?.takeIf { it.taskId == id }?.stop()
        selector.value?.takeIf { it.id == id }?.choose(null)
        mutable.value = PlanStatus(id, run.scope, mutable.value?.step ?: 0, "RUNNING", "本机已停止后续操作，正在核对回执。")
        run.job?.cancel()
    }

    fun retire() {
        active.get()?.let { stop(it.id) }
        mutable.value = null
        recent.value = emptyList()
    }

    /** Only after the user has independently checked a prior unknown outcome. Never re-run it. */
    suspend fun acknowledge(id: String, scope: String) = withContext(Dispatchers.IO) {
        val old = mutable.value?.takeIf { it.unresolved && it.taskId == id && it.scope == scope } ?: return@withContext
        if (busy || app.cloud.consentScope != scope) return@withContext
        runCatching {
            journal.settle(scope, id)
            mutable.compareAndSet(old, PlanStatus(id, scope, old.step, old.state, "已记录人工核对，不会重放上次操作。"))
        }
    }

    private companion object { const val NOTICE_ID = 7042 }
}
