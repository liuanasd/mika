package com.wangzan101.mika.task

import android.content.pm.PackageManager
import com.wangzan101.mika.cloud.MikaCloudRuntime
import com.wangzan101.mika.core.agent.FailKind
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.cloud.CloudAssignment
import com.wangzan101.mika.core.cloud.CloudActionReceipt
import com.wangzan101.mika.core.cloud.CloudFeedback
import com.wangzan101.mika.core.cloud.CloudOutcome
import com.wangzan101.mika.core.cloud.CloudRunGuard
import com.wangzan101.mika.core.cloud.CloudStepModels
import com.wangzan101.mika.core.cloud.CloudWorkflow
import com.wangzan101.mika.core.cloud.WorkflowVerifier
import com.wangzan101.mika.core.run.ManualControl
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.screen.uistate.ActionResult
import com.wangzan101.mika.core.supervise.DiagnosticsReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

internal class TaskRunCloud(private val app: com.wangzan101.mika.MikaApp, val assignment: CloudAssignment) {
    private val runtime: MikaCloudRuntime get() = app.cloud
    val workflow = assignment.workflow
    private val sessionApi = runtime.executionApi(assignment)
    val models = CloudStepModels(sessionApi, assignment.taskId, com.wangzan101.mika.core.cloud.GeneralExploreBoundary.applies(workflow), workflow.observedV2 || workflow.scopedV3)
    val verifier = WorkflowVerifier(workflow)
    private val sync = Mutex()
    private var cloudPaused = false
    private var deliveredHold: com.wangzan101.mika.core.cloud.CloudGuardEvent? = null
    private var scopedDisplayLease: AutoCloseable? = null
    private var reportVersion = "unknown"
    private var completionVersion: String? = null
    private var preflightError = ""
    private var counters = emptyMap<String, Double>()
    private val actions = mutableListOf<CloudActionReceipt>()
    var guard: CloudRunGuard? = null
        private set

    suspend fun prepare(pm: PackageManager, ph: RunPhone, gate: TaskGate): TaskState.Failed? {
        currentCoroutineContext().ensureActive()
        if (workflow.scopedV3) {
            scopedDisplayLease = com.wangzan101.mika.cap.phone.a11y.GuardedMainDisplay.acquire()
            if (!withContext(Dispatchers.Main.immediate) {
                    app.globalStatusOverlay.suppressOwnedForScopedRead(assignment.taskId)
                }) {
                preflightError = "OWNED_OVERLAY_NOT_DETACHED"
                return TaskState.Failed(preflightError, FailKind.Guard)
            }
        }
        val localGuard = CloudRunGuard(verifier,
            observe = {
                currentCoroutineContext().ensureActive()
                if (!ph.phoneScreen.acquired) null else {
                    val observation = ph.privatePhone.peek()
                    currentCoroutineContext().ensureActive()
                    observation.takeIf { ph.phoneScreen.acquired }
                }
            },
            pause = { wait ->
                val general = com.wangzan101.mika.core.cloud.GeneralExploreBoundary.applies(workflow)
                // Scoped v83 binds the authenticated PAUSED transition to a real held event.
                // The watcher sends it after the native guard records the pre-action target.
                if (general && !workflow.scopedV3) syncState(true)
                gate.pauseForUser(if (general) "任务已暂停，没有执行写操作。请核对当前页面；如非本意请停止。继续后只会重新读屏。"
                    else "请在当前应用处理需要手动完成的步骤，再点「继续任务」。", wait,
                    onHeld = { if (workflow.scopedV3) syncState(true) })
                // Held stays published until the guard re-reads the real page. The state watcher
                // clears PAUSED_FOR_HUMAN only after the next valid Running state, not on click.
                if (!general) syncState(false)
            },
            manualPause = { runtime.takePauseRequest(assignment.taskId) },
            switchModel = models::useFastForNextRequest,
            nativeTarget = { ref -> ph.cloudPort?.attestScoped(ref) },
        ).also { guard = it }
        val target = workflow.preconditions.targetPackage
        val info = withContext(Dispatchers.IO) {
            try { pm.getPackageInfo(target, 0) } catch (_: PackageManager.NameNotFoundException) { null }
        }
        if (info == null) return localGuard.halt("TARGET_NOT_INSTALLED").state
        reportVersion = info.versionName?.takeIf { VERSION.matches(it) } ?: info.longVersionCode.toString()
        models.targetVersion(reportVersion)
        val closeout = workflow.completion.postconditions.packageName
        completionVersion = if (closeout == target) reportVersion else withContext(Dispatchers.IO) {
            try {
                val pkg = pm.getPackageInfo(closeout, 0)
                pkg.versionName?.takeIf { VERSION.matches(it) } ?: pkg.longVersionCode.toString()
            } catch (_: PackageManager.NameNotFoundException) { null }
        }
        if (workflow.preconditions.requiredResources.isEmpty() && workflow.preconditions.loginResources.isEmpty()) return null
        currentCoroutineContext().ensureActive()
        if (ph.privatePhone.openApp(target) !is ActionResult.Ok) return localGuard.halt("TARGET_COULD_NOT_OPEN").state
        currentCoroutineContext().ensureActive()
        if (!ph.phoneScreen.acquired || !ph.privatePhone.waitStable(1_500))
            return localGuard.halt("PRECONDITION_SCREEN_UNAVAILABLE").state
        currentCoroutineContext().ensureActive()
        val current = ph.privatePhone.peek()
        currentCoroutineContext().ensureActive()
        return verifier.preconditions(current)?.let { localGuard.halt(it).state }
    }

    fun watch(a: RunAssembly, state: kotlinx.coroutines.flow.StateFlow<TaskState>, manual: ManualControl) {
        a.side.launch {
            combine(state, manual.state) { task, control ->
                task is TaskState.WaitingTakeover || task is TaskState.WaitingConfirmation || task is TaskState.WaitingInput ||
                    task is TaskState.Held && task.reason.needsYou || control == ManualControl.State.Manual
            }.distinctUntilChanged().collect { paused -> syncState(paused) }
        }
    }

    suspend fun syncState(paused: Boolean) {
        sync.withLock {
            val receipt = if (workflow.scopedV3 && paused) guard?.currentHold else null
            if (paused == cloudPaused && (receipt == null || receipt == deliveredHold)) return@withLock
            try {
                val accepted = withTimeoutOrNull(3_500) { sessionApi.setPaused(assignment.taskId, paused, receipt); true }
                if (accepted == true) { cloudPaused = paused; deliveredHold = receipt }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { }
        }
    }

    fun diagnostics(summaryLine: String) {
        val names = setOf("total_steps", "llm_steps", "replay_steps", "total_prompt_tokens", "image_steps_ratio")
        counters = runCatching {
            (CloudWorkflow.wire.parseToJsonElement(summaryLine.substringAfter(' ')) as JsonObject).mapNotNull { (name, value) ->
                if (name !in names) return@mapNotNull null
                (value as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() && it >= 0 }?.let { name to it }
            }.toMap()
        }.getOrDefault(emptyMap())
    }

    fun deadline(): TaskState.Failed {
        preflightError = "DURATION_LIMIT"
        return TaskState.Failed("已达到任务运行时限。", FailKind.TimeLimit)
    }

    fun recordAction(event: RunEvent) {
        if (event !is RunEvent.ToolResult || event.tool !in CloudRunGuard.tools || actions.size >= 100) return
        val ok = runCatching { (CloudWorkflow.wire.parseToJsonElement(event.resultJson) as JsonObject)["ok"] == JsonPrimitive(true) }
            .getOrDefault(false)
        actions += CloudActionReceipt(event.tool, if (ok) "OK" else "FAILED")
    }

    suspend fun finish(end: TaskState?) {
        var feedback: CloudFeedback? = null
        try {
            if (scopedDisplayLease != null) {
                try {
                    withContext(Dispatchers.Main.immediate + kotlinx.coroutines.NonCancellable) {
                        app.globalStatusOverlay.restoreOwnedAfterScopedRead(assignment.taskId)
                    }
                } finally { scopedDisplayLease?.close(); scopedDisplayLease = null }
            }
            feedback = terminalFeedback(end)
        } finally {
            // Always retire this exact claim, even when cleanup or evidence construction fails.
            runtime.finishActive(assignment, feedback)
        }
    }

    private fun terminalFeedback(end: TaskState?): CloudFeedback {
        val result = verifier.terminal(end is TaskState.Succeeded)
        val status = if (result == CloudOutcome.VERIFIED_DONE && completionVersion == null) CloudOutcome.PARTIAL_DONE else result
        val rss = DiagnosticsReader.processRssKb()?.toDouble()
        // A previous, recoverable FALSE_DONE must not mask the actual terminal watchdog boundary.
        // Guard and preflight stops do not carry modelWait and retain their original codes.
        val code = (end as? TaskState.Failed)?.modelWait?.feedbackCode ?:
            guard?.errorCode?.takeIf(String::isNotBlank) ?: preflightError.takeIf(String::isNotBlank) ?: when (end) {
            is TaskState.Succeeded -> ""
            is TaskState.Failed -> end.kind.name.uppercase()
            TaskState.Cancelled -> "CANCELLED"
            else -> "INTERRUPTED"
        }
        val packageName = if (status == CloudOutcome.VERIFIED_DONE) workflow.completion.postconditions.packageName else workflow.preconditions.targetPackage
        val version = if (status == CloudOutcome.VERIFIED_DONE) checkNotNull(completionVersion) else reportVersion
        return CloudFeedback(assignment.taskId, status, packageName, version, code,
            guard?.evidenceNodes().orEmpty(), verifier.checkpoints,
            counters + (rss?.let { mapOf("rss_kb" to it) } ?: emptyMap()), actions.toList(),
            guardViolations = guard?.takeIf { it.generalReadOnly }?.guardViolations,
            guardEvents = guard?.takeIf { it.generalReadOnly }?.sensitiveReceipts().orEmpty(),
            observedEvidence = guard?.takeIf { status == CloudOutcome.VERIFIED_DONE }?.observedEvidence())
    }

    companion object {
        private val VERSION = Regex("[a-zA-Z0-9][a-zA-Z0-9._+\\-]{0,39}")
    }
}
