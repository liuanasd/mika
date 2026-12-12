package com.wangzan101.mika.task

import android.content.pm.PackageManager
import com.wangzan101.mika.cloud.MikaCloudRuntime
import com.wangzan101.mika.cloud.CloudStopFence
import com.wangzan101.mika.cloud.isOwnSettingsRead
import com.wangzan101.mika.cap.phone.a11y.GuardedMainDisplay
import com.wangzan101.mika.core.cloud.GeneralExploreBoundary
import com.wangzan101.mika.core.agent.FailKind
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.cloud.CloudAssignment
import com.wangzan101.mika.core.cloud.CloudActionReceipt
import com.wangzan101.mika.core.cloud.CloudFeedback
import com.wangzan101.mika.core.cloud.CloudGuardEvent
import com.wangzan101.mika.core.cloud.CloudOutcome
import com.wangzan101.mika.core.cloud.CloudPauseChange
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
import java.util.concurrent.atomic.AtomicBoolean

internal class TaskRunCloud(
    private val app: com.wangzan101.mika.MikaApp,
    val assignment: CloudAssignment,
    private val runKey: String,
    private val stopPressed: () -> Boolean,
) {
    private val runtime: MikaCloudRuntime get() = app.cloud
    val workflow = assignment.workflow
    @Volatile private var frozen = false
    private val finishing = AtomicBoolean()
    private val sessionApi = runtime.executionApi(assignment).restrictedTo { isOpen() }
    val models = CloudStepModels(sessionApi, assignment.taskId, treeOnly = true, observedNavigation = workflow.observedV2)
    val verifier = WorkflowVerifier(workflow)
    private val sync = Mutex()
    private val pauseRevision = java.util.concurrent.atomic.AtomicLong()
    private class PauseIntent(val revision: Long, val paused: Boolean, val hold: CloudGuardEvent?)
    private class Transition(val intent: PauseIntent, val proof: CloudPauseChange?)
    private var requested = PauseIntent(0L, false, null) // guarded by pauseRevision
    private var lastHold: PauseIntent? = null
    @Volatile private var automatic: () -> Boolean = { false }
    private var relayEpoch = 1L
    private var awaiting: Transition? = null // guarded by sync
    private var confirmed: Transition? = null
    @Volatile private var appliedPauseRevision = 0L
    @Volatile private var cloudPaused = false
    @Volatile private var pausePending = false
    @Volatile private var displayEpoch: Long? = null
    @Volatile private var uncertainMovement = false
    private val dispatching = AtomicBoolean()
    @Volatile private var requireRunningStatus = false
    private var movementCount = 0
    private var scopedDisplayLease: AutoCloseable? = null
    private var reportVersion = "unknown"
    private var completionVersion: String? = null
    private var preflightError = ""
    private var counters = emptyMap<String, Double>()
    // Callback identity is scoped to this single accepted run. Only tool and disposition go on wire.
    private data class Call(val source: String, val step: Int, val id: String)
    private val actions = linkedMapOf<Call, CloudActionReceipt>()
    private var incompleteReceipts = false
    var guard: CloudRunGuard? = null
        private set

    private fun ownerCurrent() = !stopPressed() && runtime.isActiveClaimCurrent(assignment, runKey)

    fun isOpen(): Boolean = !frozen && !uncertainMovement && ownerCurrent() && !frozen

    private fun approvedLegacyProfile() = assignment.isOwnSettingsRead()

    fun nativeCurrent(): Boolean {
        val epoch = displayEpoch ?: return false
        return GuardedMainDisplay.guardedEpoch() == epoch && isOpen() && approvedLegacyProfile()
    }

    private fun transportReady() = !pausePending && !cloudPaused && appliedPauseRevision == pauseRevision.get()
    fun canMove() = nativeCurrent() && transportReady() && !runtime.pauseRequested(assignment, runKey) &&
        (!requireRunningStatus || runtime.movementFresh(assignment, runKey))

    // One physical dispatch at a time. Reserve on IO before the last main-thread frame
    // check. A lost Android callback, cancellation, or stale focus never earns OBSERVED.
    // The observation is about navigation only, never task completion or a v2 receipt.
    suspend fun movement(kind: CloudStopFence.Movement, dispatch: suspend () -> ActionResult): ActionResult {
        val unavailable = ActionResult.Failed("CLOUD_ACTION_UNAVAILABLE")
        if (!canMove() || !dispatching.compareAndSet(false, true)) return unavailable
        val nonce = java.util.UUID.randomUUID().toString()
        var reserved = false
        var observed = false
        var settled = false
        val result: ActionResult
        try {
            if (!canMove() || ++movementCount > workflow.scope.maxSteps) return unavailable
            // A model response is not a control heartbeat. Re-read the authenticated
            // running state after inference, before even reserving a native movement.
            if (!runtime.confirmMovement(assignment, runKey)) return unavailable
            requireRunningStatus = true
            if (!canMove()) return unavailable
            // Keep the token visible to finally even if cancellation races a successful commit.
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                if (canMove()) reserved = runtime.reserveMovement(assignment, runKey, kind, nonce)
            }
            if (!reserved) return unavailable
            currentCoroutineContext().ensureActive()
            if (!canMove()) return unavailable
            result = dispatch()
            currentCoroutineContext().ensureActive()
            observed = result is ActionResult.Ok && canMove()
            if (!observed) return ActionResult.Failed("NATIVE_OUTCOME_UNKNOWN")
        } finally {
            try {
                if (reserved) withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    settled = runtime.settleMovement(assignment, runKey, nonce, observed && canMove())
                }
            } finally {
                if (reserved && !settled) uncertainMovement = true
                requireRunningStatus = false
                dispatching.set(false)
            }
        }
        return if (settled && canMove()) result else unavailable
    }

    /** End action admission and result collection together. Not an OS cancellation acknowledgement. */
    fun freeze() = synchronized(actions) { frozen = true }

    private suspend fun requireOpen() {
        currentCoroutineContext().ensureActive()
        if (!isOpen()) throw CancellationException("CLOUD_RUN_CLOSED")
    }

    suspend fun prepare(pm: PackageManager, ph: RunPhone, gate: TaskGate): TaskState.Failed? {
        requireOpen()
        if (!approvedLegacyProfile()) {
            preflightError = "CLOUD_PROFILE_UNAVAILABLE"
            return TaskState.Failed(preflightError, FailKind.Guard)
        }
        scopedDisplayLease = GuardedMainDisplay.acquire()
        displayEpoch = GuardedMainDisplay.guardedEpoch()
        requireOpen()
        if (!withContext(Dispatchers.Main.immediate) {
                app.globalStatusOverlay.suppressOwnedForScopedRead(assignment.taskId)
            }) {
            preflightError = "OWNED_OVERLAY_NOT_DETACHED"
            return TaskState.Failed(preflightError, FailKind.Guard)
        }
        val localGuard = CloudRunGuard(verifier,
            observe = {
                requireOpen()
                if (!ph.phoneScreen.acquired) null else {
                    val observation = ph.privatePhone.peek()
                    requireOpen()
                    observation.takeIf { ph.phoneScreen.acquired }
                }
            },
            pause = { wait ->
                val general = GeneralExploreBoundary.applies(workflow)
                // Scoped v83 binds the authenticated PAUSED transition to a real held event.
                // The watcher sends it after the native guard records the pre-action target.
                if (general && !workflow.scopedV3) syncState(true)
                requireOpen()
                gate.pauseForUser(if (general) "任务已暂停，没有执行写操作。请核对当前页面；如非本意请停止。继续后只会重新读屏。"
                    else "请在当前应用处理需要手动完成的步骤，再点「继续任务」。", wait,
                    onHeld = { if (workflow.scopedV3) syncState(true) })
                // Held stays published until the guard re-reads the real page. The state watcher
                // clears PAUSED_FOR_HUMAN only after the next valid Running state, not on click.
                if (!general) syncState(false)
            },
            manualPause = { isOpen() && runtime.takePauseRequest(assignment, runKey) },
            switchModel = models::useFastForNextRequest,
            // The Settings adapter never attests a scoped or third-party control.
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
        requireOpen()
        if (workflow.preconditions.requiredResources.isEmpty() && workflow.preconditions.loginResources.isEmpty()) return null
        if (ph.privatePhone.openApp(target) !is ActionResult.Ok) return localGuard.halt("TARGET_COULD_NOT_OPEN").state
        requireOpen()
        if (!ph.phoneScreen.acquired || !ph.privatePhone.waitStable(1_500))
            return localGuard.halt("PRECONDITION_SCREEN_UNAVAILABLE").state
        requireOpen()
        val current = ph.privatePhone.peek()
        requireOpen()
        return verifier.preconditions(current)?.let { localGuard.halt(it).state }
    }

    fun watch(a: RunAssembly, state: kotlinx.coroutines.flow.StateFlow<TaskState>, manual: ManualControl) {
        automatic = { state.value is TaskState.Running && manual.state.value == ManualControl.State.Automatic }
        fun held(task: TaskState) = task is TaskState.WaitingTakeover || task is TaskState.WaitingConfirmation ||
            task is TaskState.WaitingInput || task is TaskState.Held && task.reason.needsYou
        a.side.launch {
            combine(state, manual.state) { task, control ->
                held(task) || control == ManualControl.State.Manual
            }.distinctUntilChanged().collect { paused -> syncState(paused) }
        }
        // The same authenticated owner GET may settle one previously sent
        // transition. It must never reissue that write, create an intent,
        // dispatch a task, run a model step or perform a native action.
        val reads = runtime.pauseReadbacks(assignment, runKey) ?: return
        a.side.launch {
            reads.collect { read ->
                if (read != null) sync.withLock {
                    val pending = awaiting
                    val prior = pending ?: confirmed?.takeIf {
                        appliedPauseRevision != pauseRevision.get()
                    } ?: return@withLock
                    val proof = prior.proof ?: return@withLock
                    val expectedEpoch = if (pending != null) relayEpoch + 1 else relayEpoch
                    if (reads.value !== read || !isOpen() || proof.epoch != expectedEpoch ||
                        !proof.matches(assignment, read)) return@withLock
                    settlePause(prior)
                    sendLatestLocked()
                }
            }
        }
    }

    private fun locallyReady() = isOpen() && automatic() && !runtime.pauseRequested(assignment, runKey)

    // sync owns the Relay watermark. A superseding intent does not erase
    // evidence of the preceding write, but only its own ACK may open motion.
    private fun settlePause(ack: Transition) {
        val intent = ack.intent
        if (awaiting === ack) {
            ack.proof?.let { relayEpoch = it.epoch }
            awaiting = null
            confirmed = ack
            cloudPaused = intent.paused
        }
        val ready = intent.paused || locallyReady()
        synchronized(pauseRevision) {
            if (!ready || intent.revision != pauseRevision.get()) {
                pausePending = true
                return
            }
            appliedPauseRevision = intent.revision
            pausePending = intent.paused
        }
    }

    // At most one real intervening hold plus the newest local intent. If
    // RESUME(n) committed while PAUSE(n+1) and RESUME(n+2) arrived, never
    // treat RUNNING(n) as RUNNING(n+2): the hold must cross the wire first.
    private suspend fun sendLatestLocked() {
        repeat(2) {
            if (!isOpen() || awaiting != null) return
            val last = confirmed?.intent
            val sent = last?.revision ?: 0L
            val target = synchronized(pauseRevision) {
                if (requested.revision <= sent) return
                val barrier = lastHold
                if (!requested.paused && !cloudPaused && barrier != null && barrier.revision > sent)
                    barrier else requested
            }
            if (target.paused == cloudPaused) {
                // Coalescing two identical holds cannot authorize a resume.
                if (target.paused && target.hold == last?.hold) {
                    pausePending = true
                    appliedPauseRevision = target.revision
                }
                return
            }
            if (!target.paused && !locallyReady()) return
            try {
                val proof = CloudPauseChange.prepare(assignment, target.paused, target.revision, relayEpoch)
                val transition = Transition(target, proof)
                synchronized(pauseRevision) {
                    if (requested !== target && (!target.paused || lastHold !== target)) return
                    awaiting = transition
                }
                val accepted = withTimeoutOrNull(3_500) {
                    sessionApi.setPaused(assignment.taskId, target.paused, target.hold, proof)
                    true
                }
                if (accepted != true || !isOpen()) return
                settlePause(transition)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // No bare RUNNING, credential switch or missing proof can
                // resolve an ambiguous write, including unversioned v1.
                return
            }
        }
    }

    suspend fun syncState(paused: Boolean) {
        val receipt = if (workflow.scopedV3 && paused) guard?.currentHold else null
        synchronized(pauseRevision) {
            // The guard and watcher may report the very same edge.
            if (requested.paused != paused || requested.hold != receipt) {
                pausePending = true
                requested = PauseIntent(pauseRevision.incrementAndGet(), paused, receipt)
                if (paused) lastHold = requested
            }
        }
        sync.withLock { sendLatestLocked() }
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
        if (event !is RunEvent.ToolResult || event.tool !in CloudRunGuard.tools || !isOpen()) return
        // Decode outside the lock. A late result cannot reopen a frozen run or replace prior evidence.
        val receipt = CloudActionReceipt(event.tool, disposition(event))
        synchronized(actions) {
            if (!isOpen()) return
            val id = event.callId
            if (id.isNullOrBlank() || id.length > 256 || event.source.isBlank() || event.source.length > 32 || event.step < 0) {
                incompleteReceipts = true
                return
            }
            val key = Call(event.source, event.step, id)
            val previous = actions[key]
            when {
                previous == receipt -> return
                previous != null -> {
                    // Conflicting delivery is not a second action and neither result is authoritative.
                    actions[key] = previous.copy(code = "UNKNOWN")
                    incompleteReceipts = true
                }
                actions.size >= 100 || actions.keys.any { it.source == key.source && it.step > key.step } ->
                    incompleteReceipts = true
                else -> actions[key] = receipt
            }
        }
    }

    // These are tool dispositions, not proof of a native effect. An expired dispatch could have
    // reached Android; malformed or clipped JSON cannot establish either a success or a failure.
    private fun disposition(event: RunEvent.ToolResult): String {
        val result = runCatching { CloudWorkflow.wire.parseToJsonElement(event.resultJson) as? JsonObject }
            .getOrNull() ?: return "UNKNOWN"
        val error = (result["error"] as? JsonPrimitive)?.content
        if (error == "action_dispatch_timeout" || error == "action_timeout") return "UNKNOWN"
        val executed = result["executed"]
        if (executed != null && executed != JsonPrimitive(true) && executed != JsonPrimitive(false)) return "UNKNOWN"
        return when (result["ok"]) {
            JsonPrimitive(true) -> if (executed == JsonPrimitive(false) || "error" in result) "UNKNOWN" else "OK"
            JsonPrimitive(false) -> if (event.changed == true) "UNKNOWN" else "FAILED"
            else -> "UNKNOWN"
        }
    }

    suspend fun finish(end: TaskState?) {
        if (!finishing.compareAndSet(false, true)) return
        freeze()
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
        val receipts = synchronized(actions) { actions.values.toList().also { actions.clear() } }
        val evidence = guard?.observedEvidence()
        val complete = !uncertainMovement && !dispatching.get() && transportReady() && !runtime.pauseRequested(assignment, runKey) &&
            !incompleteReceipts && receipts.none { it.code == "UNKNOWN" } &&
            completionVersion != null && (!workflow.observedV2 || evidence != null) && ownerCurrent()
        val status = verifier.terminal(end is TaskState.Succeeded && complete)
        val rss = DiagnosticsReader.processRssKb()?.toDouble()
        // A previous, recoverable FALSE_DONE must not mask the actual terminal watchdog boundary.
        // Guard and preflight stops do not carry modelWait and retain their original codes.
        val code = if (uncertainMovement || dispatching.get()) "NATIVE_OUTCOME_UNKNOWN"
        else (end as? TaskState.Failed)?.modelWait?.feedbackCode ?:
            guard?.errorCode?.takeIf(String::isNotBlank) ?: preflightError.takeIf(String::isNotBlank) ?: when (end) {
            is TaskState.Succeeded -> if (complete) "" else "COMPLETION_UNCONFIRMED"
            is TaskState.Failed -> end.kind.name.uppercase()
            TaskState.Cancelled -> "CANCELLED"
            else -> "INTERRUPTED"
        }
        val packageName = if (status == CloudOutcome.VERIFIED_DONE) workflow.completion.postconditions.packageName else workflow.preconditions.targetPackage
        val version = if (status == CloudOutcome.VERIFIED_DONE) checkNotNull(completionVersion) else reportVersion
        return CloudFeedback(assignment.taskId, status, packageName, version, code,
            guard?.evidenceNodes().orEmpty(), verifier.checkpoints,
            counters + (rss?.let { mapOf("rss_kb" to it) } ?: emptyMap()), receipts,
            guardViolations = guard?.takeIf { it.generalReadOnly }?.guardViolations,
            guardEvents = guard?.takeIf { it.generalReadOnly }?.sensitiveReceipts().orEmpty(),
            observedEvidence = evidence?.takeIf { status == CloudOutcome.VERIFIED_DONE })
    }

    companion object {
        private val VERSION = Regex("[a-zA-Z0-9][a-zA-Z0-9._+\\-]{0,39}")
    }
}
