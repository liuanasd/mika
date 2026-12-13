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
import com.wangzan101.mika.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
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
    private val archive = V2PlanHistory(app)
    val history = archive.entries
    fun restoreHistory(scope: String) = archive.bind(scope) { scope == app.cloud.consentScope }
    private val consent = MutableStateFlow<V2KnowledgeReview?>(null)
    val review = consent.asStateFlow()
    private class Session(val scope: String, val goal: String) {
        val id = "task_" + newPlanId()
        val started = System.currentTimeMillis()
        val stopped = AtomicBoolean()
        @Volatile var paused = false
        @Volatile var nextGoal: String? = null
        @Volatile var retired = false
        @Volatile var job: Job? = null
        var attempted = false
        fun project(state: PlanStatus) = state.copy(goal = CloudDisplay.text(goal, ""), startedAt = started)
    }
    private val active = AtomicReference<Session?>()
    val busy get() = active.get() != null

    private fun show(run: Session, state: PlanStatus) = synchronized(run) {
        if (active.get() === run && !run.stopped.get() && !run.paused && !run.retired)
            mutable.value = run.project(state)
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

    /** The dashboard admits a single device session. Replanning never releases
     * that reservation between IDs or carries a previous data-use grant forward. */
    suspend fun start(goal: String, scope: String, source: ScreenAccessibility, api: CloudApi,
                      reviewRequested: Boolean, ticket: String, bindingCurrent: () -> Boolean): String? {
        val first = Session(scope, goal)
        if (!active.compareAndSet(null, first)) return "DEVICE_BUSY"
        app.appScope.launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            var run = first
            var lease: AutoCloseable? = null
            try {
                show(run, PlanStatus(run.id, scope, 0, "RUNNING", "正在确认本次目标应用", stageLabel = "理解目标"))
                delay(1)
                lease = GuardedMainDisplay.acquire()
                while (true) {
                    val next = try {
                        executeOne(run, source, api, reviewRequested && run === first, bindingCurrent)
                    } finally {
                        runCatching { app.getSystemService(NotificationManager::class.java).cancel(run.id, NOTICE_ID) }
                    } ?: break
                    run = next
                    show(run, PlanStatus(run.id, scope, 0, "RUNNING", "已按你的要求重新发起任务。", stageLabel = "重新规划"))
                }
            } catch (_: CancellationException) {
                run.stopped.set(true)
            } catch (_: Exception) {
                show(run, PlanStatus(run.id, scope, 0, "FAILED", "手机执行环境已变化，请稍后重试。", stageLabel = "未能完成"))
            } finally {
                runCatching { lease?.close() }
                active.compareAndSet(run, null)
                TaskService.releaseStartReservation(ticket)
                app.appScope.launch(Dispatchers.IO) { runCatching { app.cloud.refresh() } }
            }
        }
        return null
    }

    private suspend fun executeOne(run: Session, source: ScreenAccessibility, api: CloudApi,
                                   reviewRequested: Boolean, bindingCurrent: () -> Boolean): Session? = supervisorScope {
        fun bound() = active.get() === run && !run.stopped.get() && !run.retired && bindingCurrent()
        fun valid() = !run.paused && bound()
        var engine: V2PlanEngine? = null
        val work = async(start = CoroutineStart.LAZY) {
            planRequire(valid(), "TASK_CHANGED", "设备或任务已变化。")
            val apps = PlanApplications.resolve(app, run.goal)
            planRequire(apps.isNotEmpty(), "APP_UNAVAILABLE", "没有找到可核验的应用入口。")
            planRequire(valid(), "TASK_CHANGED", "设备或任务已变化。")
            val decision = if (reviewRequested && apps.size == 1 && Build.VERSION.SDK_INT >= 31) {
                val item = apps.single()
                val panel = V2KnowledgeReview(run.id, run.scope, item.pkg, item.version, item.signer,
                    planHash(run.goal.toByteArray()), book, api, ::valid)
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
            val runner = V2PlanEngine(app, source, run.scope, run.id, run.goal, apps, api,
                journal, decision, ::valid) { show(run, it) }
            engine = runner
            runner.execute()
        }
        run.job = work
        if (run.stopped.get() || run.paused) work.cancel()
        val outcome = try {
            work.await()
        } catch (_: CancellationException) {
            if (!run.paused) run.stopped.set(true)
            null
        } catch (e: Exception) {
            PlanStatus(run.id, run.scope, 0, "FAILED",
                (e as? PlanHalt)?.userMessage ?: "未能核验目标应用、设备授权或本机记录，已停止。", stageLabel = "未能完成")
        }
        withContext(NonCancellable) {
            // Never replace the session until the old coroutine has left the
            // Android handoff and all its single-use reservations are settled.
            work.join()
            run.attempted = engine?.attempted == true
            settle(run, source, api, outcome, ::bound)
        }
    }

    private suspend fun settle(run: Session, source: ScreenAccessibility, api: CloudApi,
                               outcome: PlanStatus?, bound: () -> Boolean): Session? {
        val uncertain = runCatching { journal.unresolved(run.scope, run.id) }.getOrDefault(true)
        suspend fun awaitControl() {
            withTimeoutOrNull(120_000L) {
                while (bound() && run.nextGoal == null) delay(125)
            }
        }
        if (outcome != null && outcome.held && !run.paused && bound()) {
            show(run, outcome.copy(unresolved = uncertain))
            // Human-only hold. No native call, new observation or model request
            // is issued while the user is on a protected surface.
            awaitControl()
        }
        val cancel = run.stopped.get() || run.paused || outcome == null || outcome.held ||
            outcome.state in setOf("UNKNOWN", "FAILED")
        val remote = if (cancel && run.attempted) withTimeoutOrNull(6_000) {
            runCatching { planState(api.cancelPlanV2(run.id), run.id) }.getOrNull()
        } else null
        val released = !run.attempted || remote == "CANCELLED"
        if (run.paused && released && !uncertain && bound()) awaitControl()

        // V2 binds (task_id, original goal, app set) immutably. A continuation
        // is a new explicit user request, never reuse of a stale pending action.
        // Re-enter the trusted dashboard; don't fabricate a dashboard observation.
        val requested = run.nextGoal
        val next = if (requested != null && released && !uncertain && bound() &&
            bringHome(source, bound) && bound()) Session(run.scope, requested) else null
        val result = if (outcome != null && !outcome.held && !run.stopped.get() && !run.paused) {
            run.project(outcome.copy(unresolved = uncertain))
        } else {
            val message = when {
                uncertain -> "已有操作的结果需要核实，未重复执行。"
                !released -> "已停止后续操作，尚未确认云端取消。"
                next != null -> "已结束原计划，按你的指令重新发起任务。"
                requested != null && !run.stopped.get() -> "无法返回首页，请在 Mika 中重新开始。"
                !run.attempted -> "已停止，未向云端提交。"
                else -> "本机已停止后续操作，云端已确认取消。"
            }
            val base = mutable.value?.takeIf { it.taskId == run.id }
                ?: PlanStatus(run.id, run.scope, 0, "CANCELLED", message)
            run.project(base.copy(state = if (uncertain || !released) "UNKNOWN" else "CANCELLED", message = message,
                unresolved = uncertain, stageLabel = "任务停止", thoughtSummary = message))
        }
        archive.record(result) { !run.retired && run.scope == app.cloud.consentScope }
        return synchronized(run) {
            if (run.scope == app.cloud.consentScope && !run.retired) mutable.value = result
            if (next != null && !run.stopped.get() && !run.retired && active.compareAndSet(run, next)) next else null
        }
    }

    private suspend fun bringHome(source: ScreenAccessibility, bound: () -> Boolean): Boolean = runCatching {
        withContext(Dispatchers.Main.immediate) {
            if (!MainActivity.foreground && bound()) source.startActivity(TaskService.openAppIntent(app))
        }
        withTimeoutOrNull(3_500) {
            while (!MainActivity.foreground && bound()) delay(100)
            MainActivity.foreground
        } == true
    }.getOrDefault(false)

    /** Close the handoff fence before the UI opens its correction keyboard.
     * OS calls already issued cannot be recalled or assumed to have failed. */
    fun pause(id: String) {
        val run = active.get()?.takeIf { it.id == id } ?: return
        synchronized(run) {
            val state = mutable.value?.takeIf { it.taskId == id && it.running } ?: return
            if (run.stopped.get() || run.paused || run.retired || active.get() !== run) return
            run.paused = true
            mutable.value = state.copy(state = "PAUSED", message = "已暂停，由你接管。继续或补充将重新发起任务。",
                stageLabel = "等待接管", thoughtSummary = "已暂停，继续或补充将重新发起任务。")
            run.job?.cancel()
        }
    }

    fun resume(id: String) { request(id, null) }

    fun amend(id: String, text: String): Boolean =
        text.isNotBlank() && request(id, text.trim())

    private fun request(id: String, addition: String?): Boolean {
        val run = active.get()?.takeIf { it.id == id } ?: return false
        synchronized(run) {
            val state = mutable.value?.takeIf { it.taskId == id } ?: return false
            if (run.stopped.get() || run.retired || run.nextGoal != null || active.get() !== run ||
                run.scope != app.cloud.consentScope || state.unresolved) return false
            if (!state.held && (!state.running || addition == null)) return false
            val goal = if (addition == null) run.goal else run.goal + "；补充要求：" + addition
            if (!PlanPrivacy.validGoal(goal)) return false
            if (state.running) pause(id)
            run.nextGoal = goal
            return true
        }
    }

    fun stop(id: String) {
        val run = active.get()?.takeIf { it.id == id } ?: return
        synchronized(run) {
            if (active.get() !== run || !run.stopped.compareAndSet(false, true)) return
            run.nextGoal = null
            consent.value?.takeIf { it.taskId == id }?.stop()
            val state = mutable.value?.takeIf { it.taskId == id && (it.running || it.held) }
            if (state != null && !run.retired) mutable.value = state.copy(state = "STOPPING",
                stageLabel = "正在停止", message = "已停止后续操作，正在核对回执。", thoughtSummary = "")
            run.job?.cancel()
        }
    }

    fun retire() {
        active.get()?.let { it.retired = true; stop(it.id) }
        mutable.value = null
        archive.unbind()
    }

    private companion object { const val NOTICE_ID = 7042 }
}
