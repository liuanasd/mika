package com.wangzan101.mika.cloud

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.GuardedMainDisplay
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.core.cloud.CloudApi
import com.wangzan101.mika.task.TaskService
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
    val renewal = MutableStateFlow<V2ConsentRenewal?>(null)
    @Volatile var reviewForeground = false
    private class Session(val scope: String, val goal: String) {
        val id = "task_" + newPlanId()
        val started = System.currentTimeMillis()
        val stopped = AtomicBoolean()
        @Volatile var paused = false
        @Volatile var nextNote: String? = null
        @Volatile var engine: V2PlanEngine? = null
        var note = ""
        var transcript = goal
        var resuming = false
        @Volatile var retired = false
        @Volatile var job: Job? = null
        var attempted = false
        fun project(state: PlanStatus) = state.copy(goal = CloudDisplay.text(transcript, ""), startedAt = started)
    }
    private val active = AtomicReference<Session?>()
    val busy get() = active.get() != null

    private fun show(run: Session, state: PlanStatus) = synchronized(run) {
        if (active.get() === run && !run.stopped.get() && !run.paused && !run.retired)
            mutable.value = run.project(state)
    }

    /** One device lease, one task and one engine across all revisions. The user's
     * steering gesture fences the old call before the editor receives input. */
    suspend fun start(goal: String, scope: String, source: ScreenAccessibility, api: CloudApi,
                      reviewRequested: Boolean, ticket: String, bindingCurrent: () -> Boolean): String? {
        val run = Session(scope, goal)
        if (!active.compareAndSet(null, run)) return "DEVICE_BUSY"
        app.appScope.launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            var lease: AutoCloseable? = null
            try {
                show(run, PlanStatus(run.id, scope, 0, "RUNNING", "正在确认本次目标应用", stageLabel = "理解目标"))
                V2PlanService.attach(app, run.id)
                lease = GuardedMainDisplay.acquire()
                do {
                    val next = executeOne(run, source, api, reviewRequested && !run.resuming, bindingCurrent)
                } while (next && !run.stopped.get())
            } catch (_: CancellationException) {
                run.stopped.set(true)
            } catch (_: Exception) {
                show(run, PlanStatus(run.id, scope, 0, "FAILED", "手机执行环境已变化，请稍后重试。", stageLabel = "未能完成"))
            } finally {
                V2PlanService.release(run.id)
                runCatching { lease?.close() }
                active.compareAndSet(run, null)
                TaskService.releaseStartReservation(ticket)
                app.appScope.launch(Dispatchers.IO) { runCatching { app.cloud.refresh() } }
            }
        }
        return null
    }

    private suspend fun executeOne(run: Session, source: ScreenAccessibility, api: CloudApi,
                                   reviewRequested: Boolean, bindingCurrent: () -> Boolean): Boolean = supervisorScope {
        fun bound() = active.get() === run && !run.stopped.get() && !run.retired && bindingCurrent()
        fun valid() = !run.paused && bound()
        val work = async(start = CoroutineStart.LAZY) {
            planRequire(valid(), "TASK_CHANGED", "设备或任务已变化。")
            run.engine?.let { existing ->
                val note = run.note
                run.note = ""
                return@async existing.execute(note, resuming = true)
            }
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
            val runner = V2PlanEngine(app, source, run.scope, run.id, run.goal, apps, api,
                journal, decision, ::valid) { show(run, it) }
            run.engine = runner
            val note = run.note
            run.note = ""
            runner.execute(note, resuming = run.resuming)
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
            run.attempted = run.engine?.attempted == true
            settle(run, api, outcome, ::bound)
        }
    }

    private suspend fun settle(run: Session, api: CloudApi, outcome: PlanStatus?, bound: () -> Boolean): Boolean {
        val pending = run.engine?.unresolved == true
        val terminal = outcome != null && !outcome.held
        if (!terminal && !run.stopped.get() && (run.paused || outcome?.held == true)) {
            V2PlanService.release(run.id)
            synchronized(run) {
                if (outcome != null && !run.paused && !run.retired && !run.stopped.get()) {
                    mutable.value = run.project(outcome.copy(unresolved = pending))
                } else if (run.paused && pending) {
                    mutable.value = mutable.value?.copy(unresolved = true,
                        message = "之前的操作结果待核实，未重复执行。")
                }
            }
            // Screen sleep is expected during takeover. Keep the checkpoint and the STOP
            // fence; re-check identity, screen lock, scope and device permissions on resume.
            withTimeoutOrNull(8 * 60 * 60_000L) {
                while (!run.retired && !run.stopped.get() && run.nextNote == null &&
                    run.scope == app.cloud.consentScope) delay(350)
            }
            if (!pending && run.nextNote != null && outcome?.resumeAllowed != false && bound()) {
                synchronized(run) {
                    val next = run.nextNote
                    if (next != null && !run.retired && !run.stopped.get() && active.get() === run) {
                        run.paused = false
                        run.note = next
                        run.nextNote = null
                        run.resuming = true
                        if (next.isNotEmpty()) run.transcript += "；补充要求：" + next
                        val info = if (next.isEmpty()) "正在核对上次进度和当前页面。" else "已收到补充，保留刚才的发现并调整目标。"
                        mutable.value = mutable.value?.copy(state = "RUNNING", message = info,
                            goal = run.transcript, stageLabel = "核对进度", thoughtSummary = info, modelSummaryStep = 0)
                        return true
                    }
                }
            }
        }
        V2PlanService.release(run.id)
        val uncertain = pending || runCatching { journal.unresolved(run.scope, run.id) }.getOrDefault(true)
        val cancel = run.stopped.get() || !terminal || outcome?.state in setOf("UNKNOWN", "FAILED")
        val remote = if (cancel && run.attempted) withTimeoutOrNull(6_000) {
            runCatching { planState(api.cancelPlanV2(run.id), run.id) }.getOrNull()
        } else null
        val result = if (outcome != null && terminal && !run.stopped.get()) {
            run.project(outcome.copy(unresolved = uncertain))
        } else {
            val released = !run.attempted || remote == "CANCELLED"
            val message = when {
                uncertain -> "已有操作的结果需要核实，未重复执行。"
                !released -> "已停止后续操作，尚未确认云端取消。"
                !run.attempted -> "已停止，未向云端提交。"
                else -> "本机已停止后续操作，云端已确认取消。"
            }
            val base = mutable.value?.takeIf { it.taskId == run.id }
                ?: PlanStatus(run.id, run.scope, 0, "CANCELLED", message)
            run.project(base.copy(state = if (uncertain || !released) "UNKNOWN" else "CANCELLED", message = message,
                unresolved = uncertain, stageLabel = "任务停止", thoughtSummary = message))
        }
        synchronized(run) {
            if (run.scope == app.cloud.consentScope && !run.retired) mutable.value = result
        }
        archive.record(result) { !run.retired && run.scope == app.cloud.consentScope }
        return false
    }

    /** Close the handoff fence before the UI opens its correction keyboard.
     * OS calls already issued cannot be recalled or assumed to have failed. */
    fun pause(id: String) {
        val run = active.get()?.takeIf { it.id == id } ?: return
        synchronized(run) {
            val state = mutable.value?.takeIf { it.taskId == id && it.running } ?: return
            if (run.stopped.get() || run.paused || run.retired || active.get() !== run) return
            run.paused = true
            run.job?.cancel()
            mutable.value = state.copy(state = "PAUSED", message = "已暂停，由你接管。继续时会重新查看当前画面。",
                stageLabel = "等待接管", thoughtSummary = "已暂停，保留目标和上次进度。")
            V2PlanService.release(id)
        }
    }

    fun resume(id: String) { request(id, null) }

    fun amend(id: String, text: String): Boolean =
        text.isNotBlank() && request(id, text.trim())

    private fun request(id: String, addition: String?): Boolean {
        val run = active.get()?.takeIf { it.id == id } ?: return false
        synchronized(run) {
            val state = mutable.value?.takeIf { it.taskId == id } ?: return false
            if (run.stopped.get() || run.retired || run.nextNote != null || active.get() !== run ||
                run.scope != app.cloud.consentScope || state.unresolved) return false
            if (!state.held && (!state.running || addition == null)) return false
            if (!state.resumeAllowed) return false
            if (addition != null && (run.engine?.acceptingRevision == false ||
                    !PlanPrivacy.validGoal(addition) || addition.codePointCount(0, addition.length) > 512 ||
                    run.transcript.codePointCount(0, run.transcript.length) + addition.codePointCount(0, addition.length) > 3072))
                return false
            if (state.running) pause(id)
            run.nextNote = addition.orEmpty()
            return true
        }
    }

    fun stop(id: String) {
        val run = active.get()?.takeIf { it.id == id } ?: return
        synchronized(run) {
            if (active.get() !== run || !run.stopped.compareAndSet(false, true)) return
            run.nextNote = null
            V2PlanService.release(id)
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

}
