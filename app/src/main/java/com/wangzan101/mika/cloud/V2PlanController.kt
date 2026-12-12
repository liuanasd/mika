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

internal class V2PlanController(private val app: MikaApp, private val book: KnowledgeConsentBook) {
    private val journal = PlanJournal(app)
    private val mutable = MutableStateFlow<PlanStatus?>(null)
    val progress = mutable.asStateFlow()
    private val recent = MutableStateFlow<List<PlanStatus>>(emptyList())
    val history = recent.asStateFlow()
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
                    val apps = PlanApplications.resolve(app, goal)
                    planRequire(apps.isNotEmpty(), "APP_UNAVAILABLE", "没有找到可核验的应用入口。")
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
                        val cancel = run.stopped.get() || current == null || current.state in setOf("UNKNOWN", "FAILED")
                        val remote = if (cancel && run.attempted) withTimeoutOrNull(6_000) {
                            runCatching { planState(api.cancelPlanV2(run.id), run.id) }.getOrNull()
                        } else null
                        val uncertain = runCatching { journal.unresolved(scope, run.id) }.getOrDefault(true)
                        val result = if (run.stopped.get() || current == null) {
                            val stopped = if (!run.attempted) "已停止，未向云端提交。"
                                else if (remote == "CANCELLED") "本机已停止后续操作，云端已确认取消。"
                                else "已停止后续操作，尚未确认云端取消。"
                            PlanStatus(run.id, scope, mutable.value?.step ?: 0,
                                if (uncertain && remote != "CANCELLED") "UNKNOWN" else "CANCELLED", stopped, uncertain)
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
        mutable.value = PlanStatus(id, run.scope, mutable.value?.step ?: 0, "RUNNING", "本机已停止后续操作，正在核对回执。")
        run.job?.cancel()
    }

    fun retire() {
        active.get()?.let { stop(it.id) }
        mutable.value = null
        recent.value = emptyList()
    }

    private companion object { const val NOTICE_ID = 7042 }
}
