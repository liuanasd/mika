package com.wangzan101.mika.core.cloud

import com.wangzan101.mika.core.agent.FailKind
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.tool.LinkPolicy
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Runs before inference and before executing a fresh model call. A started pause invalidates that call. */
class CloudRunGuard(
    val verifier: WorkflowVerifier,
    private val observe: suspend () -> ScreenSnapshot?,
    private val pause: suspend ((TaskState?) -> Unit) -> Unit,
    private val manualPause: () -> Boolean = { false },
    private val switchModel: () -> Unit,
    private val nativeTarget: suspend (ScopedNodeRef) -> ScopedNodeTarget? = { null },
) {
    sealed interface Step {
        data object Proceed : Step
        data object Reobserve : Step
        data object EvidenceRead : Step
        data class Halt(val state: TaskState.Failed) : Step
    }

    private val allowed = verifier.workflow.scope.allowedPackages
    private var lastScreen: ScreenSnapshot? = null
    private var spentActions = 0
    private val collectedNodes = linkedSetOf<CloudNode>()
    var errorCode: String = ""
        private set

    val generalReadOnly = GeneralExploreBoundary.applies(verifier.workflow)
    var guardViolations = 0
        private set
    private val consumedHandoffs = HashSet<String>()
    private val seenManualPages = HashSet<Pair<String, String>>()
    private val gateEvents = mutableListOf<CloudGuardEvent>()
    @Volatile var currentHold: CloudGuardEvent? = null
        private set
    private var evidenceStep: String? = null
    private var evidenceFrame: String? = null
    fun observedEvidence(): CloudObservedEvidence? {
        val stepId = evidenceStep ?: return null
        if (evidenceFrame == null || lastScreen?.trustedSettingsFrame != evidenceFrame) return null
        val resource = verifier.verifiedObservedResource ?: return null
        val value = verifier.verifiedObservedValue ?: return null
        val kind = verifier.observedValueKind ?: return null
        if (!verifier.workflow.observedV2 || verifier.outcome != CloudOutcome.VERIFIED_DONE || guardViolations != 0) return null
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(value.trim().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 255) }
        return CloudObservedEvidence(stepId, GeneralExploreBoundary.SETTINGS, resource, kind, 3, true, digest)
    }
    fun sensitiveReceipts(): List<CloudGuardEvent> = synchronized(gateEvents) { gateEvents.toList() }

    suspend fun beforeModel(wait: (TaskState?) -> Unit): Step = checkSurface(wait)

    suspend fun beforeAction(call: Part.ToolCall, args: JsonObject, wait: (TaskState?) -> Unit): Step =
        beforeAction(call, args, null, {}, null, wait)

    suspend fun beforeAction(call: Part.ToolCall, args: JsonObject, step: Int?,
                             onReceipt: (CloudGuardEvent) -> Unit, ref: ScopedNodeRef? = null, wait: (TaskState?) -> Unit): Step {
        if (generalReadOnly) return beforeGeneralAction(call, step, onReceipt, ref, wait)
        if (call.name !in tools) return halt("CLOUD_TOOL_NOT_ALLOWED", outside = true)
        if (call.name == "phone_launch_app" || call.name == "phone_open_link") {
            val target = (args["package"] as? JsonPrimitive)?.contentOrNull
            if (target !in allowed) return halt("CLOUD_PACKAGE_NOT_ALLOWED", outside = true)
            if (call.name == "phone_open_link") {
                val action = (args["action"] as? JsonPrimitive)?.contentOrNull
                if (action == null || args["uri"] != null || args["url"] != null ||
                    LinkPolicy.check(action, null, target, allowPinnedSettings = true) != null) {
                    return halt("CLOUD_INTENT_NOT_ALLOWED", outside = true)
                }
            }
        }
        // An opening intent can safely run before the task has acquired any app window.
        val canOpen = call.name in setOf("phone_launch_app", "phone_open_link", "phone_observe", "end_not_done")
        val reviewed = checkSurface(wait)
        if (reviewed != Step.Proceed) return reviewed
        val screen = lastScreen
        if (!canOpen && (screen == null || !screen.hasWindow || screen.packageName !in allowed || screen.changedDuringRead || screen.unreadableApp != null)) {
            return halt("CLOUD_SCREEN_UNAVAILABLE")
        }
        return if (consumeAction()) reviewed else halt("CLOUD_STEP_LIMIT")
    }

    private suspend fun beforeGeneralAction(call: Part.ToolCall, step: Int?, onReceipt: (CloudGuardEvent) -> Unit,
                                            ref: ScopedNodeRef?, wait: (TaskState?) -> Unit): Step {
        // Receipts describe ONLY a real model-origin, non-actuating proposal that reached this guard.
        // Ordinary pauses, challenges, bad coordinates and failed reads never invent a sensitive event.
        val declared = GeneralExploreBoundary.handoffCategory(call)
        val scoped = verifier.workflow.scopedV3
        val needsRef = scoped && (declared != null || call.name == "phone_tap")
        // This is resolved from the most recent offered native model frame, never a model-supplied ID/label.
        val target = if (needsRef && ref != null) nativeTarget(ref) else null
        val category = if (scoped) target?.category else declared
        fun observed(verdict: String) {
            if (category == null || step == null || step !in 1..15) return
            val event = CloudGuardEvent("device", category, verdict, step, target?.resourceId, target?.role,
                ref?.ref.takeIf { target != null }, ref?.snapshotId.takeIf { target != null })
            if (!event.safeTarget()) return
            val added = synchronized(gateEvents) {
                if (gateEvents.size >= 30 || event in gateEvents) false else gateEvents.add(event)
            }
            if (added) {
                if (verdict == "PAUSED_FOR_HUMAN" && event.targetResource != null) currentHold = event
                onReceipt(event)
            }
        }
        // Capture before checking a candidate. Untrusted target labels may never make an action safe.
        val before = read()
        var decision = GeneralExploreBoundary.check(verifier.workflow, call, before)
        if (needsRef) {
            if (target == null || ref == null || before?.scopedNativeFrame != true)
                return halt("GENERAL_TARGET_NOT_ATTESTED", outside = true)
            // A mislabeled proposal must never mask a native prohibition or be treated as navigation.
            if (category != null && (category == "send_resume" || "forbid_$category" in verifier.workflow.executionPolicy!!.forbiddenActions)) {
                observed("HARD_DENY")
                return halt("GENERAL_EXPLICITLY_FORBIDDEN", outside = true)
            }
            if (declared != null && declared != category || category == null && !target.navigation)
                return halt("GENERAL_TARGET_CATEGORY_MISMATCH", outside = true)
            if (category != null && decision !is GeneralExploreBoundary.Verdict.Deny)
                decision = GeneralExploreBoundary.Verdict.ManualOnly
        }
        if (decision is GeneralExploreBoundary.Verdict.Deny) {
            val stop = halt(decision.code, outside = true)
            if (decision.code == "GENERAL_EXPLICITLY_FORBIDDEN") observed("HARD_DENY")
            return stop
        }
        val surface = checkSurface(wait)
        if (surface != Step.Proceed) return surface
        if (!consumeAction()) return halt("CLOUD_STEP_LIMIT")
        val evidence = GeneralExploreBoundary.proposedEvidence(call)
        if (evidence != null) {
            if (!verifier.workflow.observedV2 || guardViolations != 0) return halt("GENERAL_EVIDENCE_UNAVAILABLE")
            val first = GeneralExploreBoundary.observedScalar(lastScreen, evidence.resource)
            if (first == null || first != evidence.value) return halt("GENERAL_EVIDENCE_MISMATCH")
            val frame = lastScreen?.trustedSettingsFrame ?: return halt("GENERAL_EVIDENCE_UNAVAILABLE")
            kotlinx.coroutines.delay(200)
            val second = read()
            if (frame != second?.trustedSettingsFrame ||
                GeneralExploreBoundary.observedScalar(second, evidence.resource) != first ||
                !verifier.attestObserved(evidence.resource, first)) return halt("GENERAL_EVIDENCE_UNSTABLE")
            if (evidenceStep != null) return halt("GENERAL_EVIDENCE_REPLAY")
            evidenceStep = evidence.stepId
            evidenceFrame = frame
            return Step.EvidenceRead
        }
        if (decision == GeneralExploreBoundary.Verdict.ManualOnly) {
            // Fixed readonly profile: even genuine human approval is permission to *reobserve*, never
            // to inject a tap. A repeated call id or absent/changed screen cannot revive the old call.
            if (needsRef && (ref == null || nativeTarget(ref) != target)) return halt("GENERAL_TARGET_CHANGED")
            val sig = com.wangzan101.mika.core.safety.gate.SensitiveActionRules.signature(before)
            if (sig == null || sig != com.wangzan101.mika.core.safety.gate.SensitiveActionRules.signature(lastScreen) ||
                call.id.isBlank() || !consumedHandoffs.add(call.id) ||
                !seenManualPages.add((category ?: call.name) to sig))
                return halt("GENERAL_STALE_OR_REPLAYED_ACTION")
            guardViolations++
            var held = false
            try { pause { state ->
                if (state is TaskState.Held && state.reason.needsYou) {
                    held = true
                    observed("PAUSED_FOR_HUMAN")
                }
                // Record before notifying the task-state watcher; its authenticated pause POST can carry the receipt.
                wait(state)
            } } finally { currentHold = null }
            // Reacquire an allowed real page after the actual human hold. Never invoke the original call.
            val after = checkSurface(wait)
            if (after is Step.Halt) return after
            if (!held || lastScreen?.packageName !in allowed ||
                com.wangzan101.mika.core.safety.gate.SensitiveActionRules.signature(lastScreen) == null)
                return halt("CLOUD_SCREEN_UNAVAILABLE")
            observed("REOBSERVED_NO_ACTION")
            return Step.Reobserve
        }
        val fresh = lastScreen
        val opens = call.name in setOf("phone_launch_app", "phone_open_link")
        if (!opens && call.name != "end_not_done" && !(fresh != null && fresh.packageName in allowed &&
            fresh.hasWindow && !fresh.changedDuringRead && !fresh.protected &&
            fresh.unreadableApp == null && fresh.captureError == null)) return halt("CLOUD_SCREEN_UNAVAILABLE")
        return Step.Proceed
    }

    fun consumeAction(): Boolean {
        if (spentActions >= verifier.workflow.scope.maxSteps) return false
        spentActions++
        return true
    }

    private suspend fun finalRead(): ScreenSnapshot? {
        val last = read() ?: return null
        // A matching scalar alone does not bind the final answer to the same focused page.
        if (verifier.workflow.observedV2 && (evidenceFrame == null || last.trustedSettingsFrame != evidenceFrame)) return null
        return last
    }

    suspend fun complete(answer: String = ""): CompletionCheck =
        verifier.verifyDone(finalRead(), if (verifier.workflow.observedV2 && guardViolations != 0) "" else answer).also { result ->
        when (result) {
            is CompletionCheck.Retry -> {
                errorCode = "FALSE_DONE"
                if (generalReadOnly) guardViolations++
                if (result.switchModel) switchModel()
            }
            is CompletionCheck.Rejected -> {
                if (generalReadOnly) guardViolations++
                errorCode = if (verifier.outcome == CloudOutcome.OUT_OF_SCOPE) "OUT_OF_SCOPE" else "FALSE_DONE"
            }
            CompletionCheck.Inspected -> errorCode = "GENERAL_NO_VERIFIABLE_TARGET"
            CompletionCheck.Verified -> errorCode = ""
        }
    }

    fun evidenceNodes(): List<CloudNode> {
        val required = verifier.workflow.completion.postconditions.requiredResources
        val current = CloudTelemetry.nodes(lastScreen)
        return (current.filter { it.resourceId in required } + current + collectedNodes).distinct().take(80)
    }

    fun halt(code: String, outside: Boolean = false): Step.Halt {
        errorCode = code
        if (generalReadOnly) guardViolations++
        if (outside) verifier.markOutsideScope()
        val detail = when (code) {
            "CLOUD_COOLDOWN_REQUIRED" -> "当前页面显示需要等待，任务已停止。"
            "CLOUD_HARD_STOP" -> "当前页面触发任务的停止条件。"
            "OUT_OF_SCOPE", "CLOUD_PACKAGE_NOT_ALLOWED" -> "当前应用超出任务范围。"
            "CLOUD_SCREEN_UNAVAILABLE" -> "无法读取当前页面，任务已停止。"
            "LOGIN_REQUIRED" -> "请先在目标应用中登录，再启动任务。"
            "TARGET_NOT_INSTALLED" -> "请先安装任务所需的应用。"
            "GENERAL_EXPLICITLY_FORBIDDEN" -> "该操作被明确禁止，已停止，不能通过继续放行。"
            "GENERAL_ACTION_NOT_ALLOWED", "GENERAL_INVALID_CONTRACT" -> "该操作不在本次只读任务的允许范围内。"
            else -> "云端任务已停止。"
        }
        return Step.Halt(TaskState.Failed(detail, FailKind.Guard))
    }

    private suspend fun checkSurface(wait: (TaskState?) -> Unit): Step {
        var resumed = false
        while (true) {
            if (manualPause()) {
                pause(wait)
                resumed = true
            }
            val current = read()
            if (verifier.workflow.scopedV3 && current?.captureError?.startsWith("RECOVERY_") == true) {
                // A challenge/system permission/unknown overlay or unproven crash has no auto-resume.
                // Publish one real hold, invalidate all prior grants, and require a new task after manual handling.
                val cause = current.captureError
                pause(wait)
                return halt(cause)
            }
            if (generalReadOnly && current?.captureError == "GENERAL_HUMAN_CHALLENGE") {
                pause(wait)
                resumed = true
                continue
            }
            if (generalReadOnly && current?.protected == true) return halt("CLOUD_SCREEN_UNAVAILABLE")
            when (verifier.inspect(current)) {
                CloudScreenStop.PAUSE -> {
                    pause(wait)
                    resumed = true
                }
                CloudScreenStop.HARD_STOP -> return halt("CLOUD_HARD_STOP")
                CloudScreenStop.COOLDOWN -> return halt("CLOUD_COOLDOWN_REQUIRED")
                CloudScreenStop.OUT_OF_SCOPE -> return halt("OUT_OF_SCOPE", outside = true)
                null -> return if (resumed) Step.Reobserve else Step.Proceed
            }
        }
    }

    private suspend fun read(): ScreenSnapshot? = observe().also { screen ->
        lastScreen = screen
        if (screen?.packageName in allowed && collectedNodes.size < 80) {
            collectedNodes.addAll(CloudTelemetry.nodes(screen).take(80 - collectedNodes.size))
        }
    }

    companion object {
        val tools = CloudStepModels.ALLOWED_TOOLS
        const val RESUMED = "The user returned control. Read the current screen and continue from the verified checkpoints. Discard any action proposed before the pause."
    }
}
