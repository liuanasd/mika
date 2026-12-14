package com.wangzan101.mika.core.action

import com.wangzan101.mika.core.tool.StepTimer
import com.wangzan101.mika.core.prompt.Feedback
import com.wangzan101.mika.core.tool.Outcome
import com.wangzan101.mika.core.tool.PHONE_ACTION_TIMEOUT
import com.wangzan101.mika.core.run.record.StepTiming
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.safety.gate.ConfirmationGate
import com.wangzan101.mika.core.safety.gate.ConfirmationRequest
import com.wangzan101.mika.core.safety.gate.GateResolution
import com.wangzan101.mika.core.safety.gate.HumanRelease
import com.wangzan101.mika.core.safety.gate.IrrevAction
import com.wangzan101.mika.core.safety.gate.IrreversibleDetector
import com.wangzan101.mika.core.safety.gate.SensitiveActionRules
import com.wangzan101.mika.core.safety.gate.Irreversible
import com.wangzan101.mika.core.safety.gate.TargetAppRestoreFailed
import com.wangzan101.mika.core.safety.guard.BranchStop
import com.wangzan101.mika.core.safety.guard.DIAGNOSTIC_VERBS
import com.wangzan101.mika.core.safety.guard.GuardVerdict
import com.wangzan101.mika.core.safety.guard.OperationGuards
import com.wangzan101.mika.core.safety.guard.PAGE_READ_VERBS
import com.wangzan101.mika.core.safety.guard.GuardScope
import com.wangzan101.mika.core.safety.guard.elementsHash
import com.wangzan101.mika.core.safety.guard.resultFingerprint
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.run.record.Redactor
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.learn.replay.Anchors
import com.wangzan101.mika.core.learn.replay.effectiveWrite
import com.wangzan101.mika.core.screen.uistate.ActionTarget
import com.wangzan101.mika.core.screen.uistate.UiElement
import com.wangzan101.mika.core.screen.uistate.BackAffordance
import com.wangzan101.mika.core.screen.uistate.Described
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.interfaces
import com.wangzan101.mika.core.screen.uistate.fuseSignature
import com.wangzan101.mika.core.tool.ActionPass
import com.wangzan101.mika.core.tool.ToolDispatcher
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.tool.parseArgs
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import com.wangzan101.mika.core.tool.SubActions
import com.wangzan101.mika.core.safety.guard.OffScreenGuard
import com.wangzan101.mika.core.run.RunProvenance
import com.wangzan101.mika.core.run.SKIPPED_FOR_NEW_MESSAGE
import com.wangzan101.mika.core.run.isSteerPending
import com.wangzan101.mika.core.run.waitOrSteer
import com.wangzan101.mika.core.tool.failCode
import com.wangzan101.mika.core.capability.Paced

internal const val PHONE_ACTION_CAP_MS = 50_000L
private const val PHONE_CHILD_ACTION_CAP_MS = 15_000L
private val ROLLBACK_ARGS = buildJsonObject { put("key", "KEYCODE_BACK") }

private val BOUNDED_PHONE_VERBS = setOf(
    Verb.Collect, Verb.PhoneFind, Verb.Scroll, Verb.Swipe, Verb.Tap, Verb.TypeText, Verb.Query, Verb.ListElements,
)

internal suspend fun <T : Any> boundedPhoneAction(capMs: Long = PHONE_ACTION_CAP_MS, run: suspend () -> T): T? =
    withTimeoutOrNull(capMs) { run() }

/**
 * 所有改变外部世界的动作唯一的执行入口:[ToolDispatcher.execute] 要一张 [ActionPass],只有这里有。
 * 每个来源都按同一顺序:操作守卫 → 锁屏/被拿走的关卡(写操作)→ 不可逆判定与同意核对(按过关卡之后此刻的屏幕)→
 * 执行 → 守卫核对(失败熔断、画面变化、重读)→ 运行记录。来源之间有意的不同只写在 [OriginPolicy] 里。
 */
class ActionExecutor(
    private val tools: ToolDispatcher,
    private val guards: OperationGuards,
    private val confirmations: ConfirmationGate?,
    private val gate: suspend () -> Unit,
    val recorder: ActionRecorder,
    /** 不动屏幕的工具的守卫;没有为 null。 */
    private val offScreen: OffScreenGuard? = null,
    approvals: ApprovalSettings = ApprovalSettings.ASK,
    provenance: RunProvenance = RunProvenance(),
    selfPackage: String? = null,
    autonomous: Boolean = false,
    /** 同一网站、App 里连着做对外动作(发送、提交)时两次之间的间隔(见 [OutwardPacing]);默认不等。 */
    private val pacing: OutwardPacing = OutwardPacing.Off,
    private val onScreenAction: ((Verb?, JsonObject, ToolExecution) -> Unit)? = null,
    private val enablePhoneUiFuse: Boolean = false,
    explorationStepLimit: Int? = null,
    private val reviewSensitiveAction: (suspend (ConfirmationRequest, Origin) -> ToolExecution?)? = null,
) {
    private val decision = ConfirmDecision(tools, confirmations, approvals, recorder = recorder, provenance = provenance, selfPackage = selfPackage, autonomous = autonomous)
    private val pass = ActionPass()
    private val exploration = explorationStepLimit?.let {
        com.wangzan101.mika.core.safety.guard.BranchExplorer(globalLimit = it, maxBranchSteps = 20)
    }
    internal val explorationStop get() = exploration?.stop
    internal fun resumeExploration() { exploration?.startAlternative() }
    /** Recover through guarded, exact Back key dispatch, not the phone_back coordinate fallback. */
    internal suspend fun returnToCheckpoint(step: Int): Boolean {
        val path = exploration ?: return false
        if (path.atCheckpoint) {
            path.startAlternative()
            return true
        }
        if (!path.canReturn) return false
        while (true) {
            val expected = path.currentSignature ?: return false
            if (!path.reserveBack(expected, reversible = true)) return false
            var diff: com.wangzan101.mika.core.screen.StateDiff? = null
            try {
                val outcome = withTimeoutOrNull(12_000L) {
                    run(Part.ToolCall("checkpoint-back-$step-${path.remainingSteps}", "phone_press_key",
                        ROLLBACK_ARGS.toString()), Origin.Rollback(step, expected))
                }
                diff = (outcome as? ActionOutcome.Ran)?.exec?.takeIf { it.content["ok"] == JsonPrimitive(true) }?.phoneStateDiff
            } finally {
                path.finishBack(diff)
            }
            if (path.stop == null) return true
            if (path.stop == BranchStop.CheckpointLost || path.stop == BranchStop.GlobalBudget || sensitiveCancelled) return false
        }
    }

    private suspend fun checkpointScreen(): ScreenSnapshot? =
        withTimeoutOrNull(2_000L) { tools.interfaces.peek() }?.takeIf {
            it.fuseSignature() != null && SensitiveActionRules.cloudCaptureAllowed(it) &&
                it.elements.none { e -> e.editable || e.secret }
        }

    /** An explicit readable tree navigation target is required. Coordinate/vision-only or generic taps are not evidence. */
    private suspend fun navigationStart(verb: Verb?, call: Part.ToolCall, args: JsonObject): ScreenSnapshot? {
        if (verb != Verb.Tap || args["ref"] == null ||
            (args["clicks"] as? JsonPrimitive)?.content.let { it != null && it != "1" }) return null
        val target = tools.interfaces.actionTarget(tools.declared(call.name), args)
        if (target.bySight) return null
        val live = checkpointScreen() ?: return null
        val saved = target.aimed ?: return null
        if (live.fuseSignature() != saved.fuseSignature()) return null
        val element = ClassifiedRisk.target(verb, target.args, saved) ?: return null
        return live.takeIf {
            element.clickable && !element.editable && element.role.lowercase() in setOf("link", "listitem", "menuitem") &&
                IrreversibleDetector.classify(tools.gateTarget(call.name), target.args, saved, live) == null &&
                SensitiveActionRules.classify(live, element, null, element.name) == null
        }
    }

    private val phoneUiFuse = com.wangzan101.mika.core.safety.guard.PhoneUiFuse()
    internal var sensitiveCancelled: Boolean = false
        private set
    internal val uiFuseTripped: Boolean get() = phoneUiFuse.tripped ||
        explorationStop == com.wangzan101.mika.core.safety.guard.BranchStop.NoChange
    internal fun resetUiFuse() = phoneUiFuse.reset()

    /** 配了确认关卡(付款能经用户同意后做)。 */
    val confirms: Boolean = confirmations != null

    /** 不动屏幕的工具的守卫叫停的结论;没叫停为 null。 */
    val offScreenStop: GuardVerdict? get() = offScreen?.stop

    suspend fun run(call: Part.ToolCall, origin: Origin, followUp: FollowUp = FollowUp.NONE): ActionOutcome =
        run(call, origin, followUp, reads = null)

    /** [reads]:页面脚本一次调用里的读单独计数的范围(来源要求隔离时);那里的动作仍按任务计。 */
    private suspend fun run(call: Part.ToolCall, origin: Origin, followUp: FollowUp, reads: GuardScope?): ActionOutcome {
        if (tools.restrictedSettings && (origin !is Origin.Model || !tools.admissibleLegacyCall(call))) {
            val content = buildJsonObject {
                put("ok", false); put("error", "CLOUD_ACTION_UNAVAILABLE"); put("executed", false)
            }
            return ActionOutcome.Refused("CLOUD_ACTION_UNAVAILABLE", content, emptyList())
        }
        val control = tools.manualControl ?: return runAutomatic(call, origin, followUp, reads)
        return try { control.plan(tools) { runAutomatic(call, origin, followUp, reads) } }
        catch (e: com.wangzan101.mika.core.run.ManualControl.Interrupted) {
            val content = buildJsonObject {
                put("ok", false); put("error", com.wangzan101.mika.core.run.ManualControl.CHANGED)
                put("message", e.message); put("executed", false)
            }
            if (origin.policy.recordsRefusal) followUp.refused(content)
            recorder.result(origin.step, call.name, tools.verb(call.name), content, content, null, null, 0, origin.policy.source, call.id)
            ActionOutcome.Refused(com.wangzan101.mika.core.run.ManualControl.CHANGED, content, emptyList())
        }
    }

    private suspend fun runAutomatic(call: Part.ToolCall, origin: Origin, followUp: FollowUp, reads: GuardScope?): ActionOutcome {
        if (sensitiveCancelled) return ActionOutcome.Cancelled(emptyList())
        if (origin is Origin.Rollback &&
            (call.name != "phone_press_key" || tools.verb(call.name) != Verb.PressKey ||
                tools.surfaceOf(call.name) != "phone" || parseArgs(call.argsJson) != ROLLBACK_ARGS)) {
            return ActionOutcome.Refused("checkpoint_command_invalid", failCode("checkpoint_command_invalid").content, emptyList())
        }
        if (uiFuseTripped && tools.writesScreen(call.name)) {
            val content = buildJsonObject {
                put("ok", false); put("error", "guard_stopped"); put("executed", false)
                put("reason", com.wangzan101.mika.core.safety.guard.PhoneUiFuse.CODE)
            }
            if (origin.policy.recordsRefusal) followUp.refused(content)
            recorder.result(origin.step, call.name, tools.verb(call.name), content, content, null, null, 0, origin.policy.source, call.id)
            return ActionOutcome.Refused("guard_stopped", content, emptyList())
        }
        val args = parseArgs(call.argsJson)
        // 不动屏幕的工具(沙箱一类):不进屏幕守卫,由各自的守卫另管
        val offScreen = tools.offScreen(call.name)
        val verb = tools.verb(call.name)
        // 用了另一块屏的编号的:不判不做、不记成在操作哪块屏,直接交给分发器说明该用哪个工具
        if (tools.misaimed(call.name, args) != null) {
            return ran(Step(call, args, origin, emptyList(), writing = false, offScreen, verb, null, followUp, reads))
        }
        // 之后的关卡、判定都按这次调用的那块屏(到这次调用结束)
        val branch = exploration?.takeIf {
            origin !is Origin.Rollback && !offScreen && tools.writesScreen(call.name) && !tools.composite(call.name) && tools.surfaceOf(call.name) == "phone"
        }
        if (branch != null && !branch.reserve()) {
            val content = buildJsonObject {
                put("ok", false)
                put("error", "exploration_stopped")
                put("executed", false)
                put("recoverable", branch.stop != BranchStop.GlobalBudget)
                branch.stop?.let {
                    put("reason", it.name)
                    put("message", "Exploration guard paused further phone actions (${it.name}). Re-observe the current screen with phone_observe before choosing the next step.")
                }
            }
            if (origin.policy.recordsRefusal) followUp.refused(content)
            recorder.result(origin.step, call.name, verb, content, content, null, null, 0, origin.policy.source, call.id)
            return ActionOutcome.Refused("exploration_stopped", content, emptyList())
        }
        if (origin !is Origin.Rollback && branch == null && !tools.composite(call.name) &&
            tools.declaredRisk(call.name).let { it == Risk.External || it == Risk.Write }) exploration?.invalidatePath()
        var diff: com.wangzan101.mika.core.screen.StateDiff? = null
        var navigation: ScreenSnapshot? = null
        var reversible = false
        tools.aim(call.name, args)
        try {
            return aimed(call, origin, followUp, reads, args, offScreen, verb,
                navigation = if (branch == null || verb != Verb.Tap) null else { before -> navigation = before }).also { result ->
                val execution = (result as? ActionOutcome.Ran)?.exec
                diff = execution?.takeIf { it.content["ok"] == JsonPrimitive(true) }?.phoneStateDiff
                val before = navigation
                val edge = diff
                if (before != null && edge != null && edge.stateChanged && edge.beforeSig == before.fuseSignature() &&
                    execution?.content?.get("softRelocated") != JsonPrimitive(true) &&
                    execution?.content?.get("relocated") != JsonPrimitive(true)) {
                    val after = checkpointScreen()
                    reversible = after != null && after.packageName == before.packageName && after.fuseSignature() == edge.afterSig &&
                        BackAffordance.explicit(after.elements)
                }
            }
        } catch (e: com.wangzan101.mika.core.device.access.AppAccessDenied) {
            val content = buildJsonObject {
                put("ok", false); put("error", e.code); put("message", e.message); put("retryable", false)
                e.packageName?.let { put("package", it) }
            }
            // 单步:作为这次工具调用的结果交给模型,让它换路线或向用户说明;批和脚本按 Refused 自己处理
            if (origin.policy.recordsRefusal) followUp.refused(content)
            recorder.result(origin.step, call.name, verb, content, content, null, null, 0, origin.policy.source, call.id)
            return ActionOutcome.Refused(e.code, content, emptyList())
        } finally {
            // 成功与否由分发器记;这里只结束这一层
            branch?.complete(diff, reversible)
            tools.release(false)
        }
    }

    /**
     * A job title link is not a transfer instruction; a pointer hover is not a delete command.
     * Discount only the literal label, never a classified action, a changed/unknown target or
     * the page checks. Both observations must independently identify the very same element.
     */
    private fun nonActivatingLabel(
        tool: String, verb: Verb?, aim: ActionTarget, fresh: ScreenSnapshot?, element: UiElement?,
    ): Boolean {
        val old = aim.aimed ?: return false
        if (fresh == null || element == null || aim.bySight || !element.clickable || element.editable ||
            element.secret || !element.placeholder.isNullOrBlank() || old.packageName != fresh.packageName ||
            old.web != fresh.web || aim.args["ref"] != JsonPrimitive(element.ref) ||
            aim.args["snapshotId"] != JsonPrimitive(old.snapshotId)) return false
        val jobLink = verb == Verb.Tap && element.role == "link" &&
            IrreversibleDetector.financialJobTitle(element.name) &&
            aim.args.keys.all { it in setOf("ref", "snapshotId", "reason") }
        val hover = verb == Verb.Interact && tools.surfaceOf(tool) == "web" && fresh.web != null &&
            aim.args["action"] == JsonPrimitive("hover") &&
            aim.args.keys.all { it in setOf("ref", "snapshotId", "reason", "action") } &&
            element.role == "button" && element.name.lowercase() in setOf("delete", "删除", "刪除")
        if (!jobLink && !hover) return false
        return listOf(old, fresh).all { page ->
            !page.protected && !page.changedDuringRead && page.hasWindow && page.captureError == null &&
                page.unreadableApp == null && (page.packageName != null || page.web != null) &&
                page.web?.dialog == null && page.web?.truncated != true &&
                page.elements.singleOrNull { it.ref == element.ref } == element &&
                SensitiveActionRules.classify(page, element, null) == null &&
                (!jobLink || !IrreversibleDetector.hasPayableAmount(page))
        }
    }

    private suspend fun aimed(
        given: Part.ToolCall, origin: Origin, followUp: FollowUp, reads: GuardScope?, givenArgs: JsonObject, offScreen: Boolean, verb: Verb?,
        navigation: ((ScreenSnapshot?) -> Unit)? = null,
    ): ActionOutcome {
        if (isSteerPending()) {
            return ran(Step(given, givenArgs, origin, emptyList(), writing = false, offScreen, verb, null, followUp, reads, preset = failCode(SKIPPED_FOR_NEW_MESSAGE)))
        }
        // 按描述指的目标先换成此刻那一屏里的编号:之后的判定、审批、执行和按编号的完全一样;找不到或不唯一就不做
        var call = given
        var args = givenArgs
        var note: JsonObject? = null
        tools.interfaces.checkAppAccess(tools.declared(call.name))
        when (val d = tools.interfaces.described(tools.declared(call.name), args)) {
            is Described.Failed -> return ran(Step(call, args, origin, emptyList(), writing = false, offScreen, verb, null, followUp, reads, preset = d.result))
            is Described.Resolved -> { args = d.args; call = call.copy(argsJson = d.args.toString()); note = d.note }
            null -> Unit
        }
        val policy = origin.policy
        val readScope = reads?.takeIf { verb in PAGE_READ_VERBS }
        val before = when {
            offScreen -> emptyList()
            readScope != null -> guards.beforeAction(call.name, args, verb in DIAGNOSTIC_VERBS, readScope)
            else -> guards.beforeAction(call.name, args, verb in DIAGNOSTIC_VERBS)
        }
        if (guards.stop != null) return refuse("guard_stopped", origin, before)
        if (policy.stopOnGuardWarning && before.isNotEmpty()) return refuse("guard_warning", origin, before)
        val writing = tools.writesScreen(call.name)
        if (writing && !policy.gatedByCaller) try {
            gate()
        } catch (_: com.wangzan101.mika.core.safety.gate.ScreenRecoveryRequired) {
            // 等关卡时锁过屏:这一步按的是锁屏前的屏幕,不做;让模型重读现在的屏幕再决定
            val notice = ToolExecution(buildJsonObject {
                put("ok", false); put("error", "screen_changed_during_lock"); put("executed", false)
                put("message", "The phone locked and was unlocked while the task was running. This pending action was not executed. Read the current screen and verify whether the previous action already completed before taking another action.")
            })
            return ran(Step(call, args, origin, before, writing = false, offScreen, verb, null, followUp, reads, preset = notice))
        } catch (e: TargetAppRestoreFailed) {
            val failure = ToolExecution(buildJsonObject {
                put("ok", false); put("error", TargetAppRestoreFailed.CODE); put("message", e.message)
                put("package", e.packageName); put("executed", false); put("recoverable", true); put("counts_as_failure", false)
            })
            return ran(Step(call, args, origin, before, writing = false, offScreen, verb, null, followUp, reads, preset = failure))
        }
        if (isSteerPending()) {
            return ran(Step(call, args, origin, before, writing = false, offScreen, verb, null, followUp, reads, preset = failCode(SKIPPED_FOR_NEW_MESSAGE)))
        }
        // Inspect the current text tree before configurable/legacy approval. This runs for script and replay too.
        val hardGate = tools.sensitiveGate
        val hardAim = if (writing && !offScreen && !tools.composite(call.name) &&
            (ClassifiedRisk.changesState(verb) || verb == Verb.Swipe)) {
            tools.interfaces.actionTarget(tools.declared(call.name), args)
        } else null
        val fresh = hardAim?.now()
        val hardReason = if (hardAim != null) {
            val aimed = hardAim.aimed
            val element = fresh?.let { ClassifiedRisk.target(verb, hardAim.args, it) }
            val priorElement = aimed?.let { ClassifiedRisk.target(verb, hardAim.args, it) }
            val hit = IrreversibleDetector.classify(tools.gateTarget(call.name), hardAim.args, aimed, fresh)?.action
            val context = if (hit == null && nonActivatingLabel(call.name, verb, hardAim, fresh, element)) ""
            else listOfNotNull(element, priorElement).filterNot { it.secret }
                .joinToString(" ") { it.name + " " + it.placeholder.orEmpty() }
            SensitiveActionRules.classify(fresh ?: aimed, element ?: priorElement, hit, context)
        } else null
        // A pending legacy grant is obsolete even if this path returns before decision.judge().
        if (hardReason != null) confirmations?.discardGrant()
        // Known sensitive operations must not fall through to ordinary approval when a gate is absent.
        if (hardGate == null && hardReason != null) {
            // Keep the old refusal code for replay/batch consumers, but never suggest ordinary approval.
            val hit = Irreversible(IrrevAction.other, hardReason.name)
            val content = buildJsonObject {
                put("ok", false); put("error", "approval_unavailable"); put("executed", false)
                put("message", "This restricted action was not run. The user must handle it manually; do not retry or seek approval to run the original action.")
                put("recoverable", false); put("counts_as_failure", false)
                put("action", hit.action.name); put("matched", hit.matched)
            }
            if (origin.policy.recordsRefusal) {
                followUp.refused(content)
                recorder.result(origin.step, call.name, tools.verb(call.name), content, tools.portRecord(call.name, args),
                    null, null, 0, origin.policy.source, call.id)
            }
            return ActionOutcome.Refused("approval_unavailable", content, before, hit)
        }
        if (hardGate != null && hardReason != null) {
            val pending = hardGate.open(origin.step, SensitiveActionRules.signature(fresh), hardReason)
            val outcome = try {
                val request = ConfirmationRequest(IrrevAction.other, hardReason.name,
                    if (hardReason.humanOnly) "Handle this operation yourself. Approval cannot run the original action."
                    else "Approve only if this exact action should proceed on the unchanged screen.",
                    null, fresh?.packageName ?: hardAim?.aimed?.packageName.orEmpty(), hardPending = pending)
                val reply = followUp.approve(request) ?: reviewSensitiveAction?.invoke(request, origin)
                val release = when (reply?.content?.get("hard_release")) {
                    JsonPrimitive("explicit") -> HumanRelease.APPROVE_ORIGINAL
                    JsonPrimitive("denied"), JsonPrimitive("expired") -> HumanRelease.DENIED
                    else -> HumanRelease.UNAVAILABLE
                }
                val current = if (release == HumanRelease.APPROVE_ORIGINAL) hardAim?.now() else null
                hardGate.resolve(pending, release, SensitiveActionRules.signature(current))
            } finally {
                // Cancellation, exception, and process-handback are all fail closed.
                hardGate.cancel(pending)
            }
            when (outcome) {
                GateResolution.CANCELLED -> {
                    sensitiveCancelled = true
                    return ActionOutcome.Cancelled(before)
                }
                // Historical EXECUTE_ONCE is never an authorization in this version.
                GateResolution.EXECUTE_ONCE, GateResolution.REOBSERVE, GateResolution.UNAVAILABLE -> {
                    val result = buildJsonObject {
                        put("ok", false); put("executed", false); put("counts_as_failure", false)
                        put("error", if (outcome == GateResolution.REOBSERVE) "sensitive_action_reobserve" else "sensitive_action_approval_unavailable")
                        put("message", "The original action was not executed. Observe the current screen; never replay an uncertain action.")
                    }
                    return ran(Step(call, args, origin, before, writing = false, offScreen, verb, null, followUp, reads,
                        preset = ToolExecution(result)))
                }
            }
        }
        // 没有可用的同意就不执行,也不计入失败熔断
        var d = decision.judge(call.name, args, origin)
        // 不在屏上、工具声明要问的一步(会改动东西的 root 命令):调用方问得到人就当场问,同意了按这次同意再判一次;
        // 问不到人(这次运行不能问、调用方不是模型单步)就不做,照被拦下记
        val ask = if (d is Decision.Required || d is Decision.Denied) tools.approvalRisk(call.name, args)?.ask else null
        if (ask != null) {
            val hit = Irreversible(ask.action, ask.content)
            val answer = (if (d is Decision.Required) followUp.approve(ask) else null)
                ?: return declined(call, args, origin, before, hit, ToolExecution(Refusals.unavailable()), followUp, "approval_unavailable")
            if (answer.content["ok"] != JsonPrimitive(true)) return declined(call, args, origin, before, hit, answer, followUp, "confirmation_declined")
            d = decision.judge(call.name, args, origin)
        }
        when (d) {
            is Decision.Required -> return blocked(call, args, origin, before, d.hit, null, followUp)
            is Decision.Mismatch -> return blocked(call, args, origin, before, d.hit, d.reason, followUp)
            is Decision.Denied -> return approvalUnavailable(call, args, origin, before, d.hit, followUp)
            Decision.Unresolved -> return refuse("target_unresolved", origin, before)
            Decision.OwnApp -> return ownApp(call, args, origin, before, followUp)
            else -> Unit
        }
        // 对外动作:和同一网站、App 里的上一次隔开(等的时候任务还能取消,动作还没开始)
        val site = decision.outwardSite
        val paced = site?.let { pacing.waitBefore(it, recorder.now()) }?.takeIf { it > 0 } ?: 0L
        // 等间隔时用户插了话:这次不做,先让模型读那句话。间隔从上一次做完算起,下次再做时余下的照样补上
        if (paced > 0 && waitOrSteer { delay(paced) } == null) {
            return ran(Step(call, args, origin, before, writing = false, offScreen, verb, null, followUp, reads, preset = failCode(SKIPPED_FOR_NEW_MESSAGE)))
        }
        // 改动屏幕的动作:按这块屏的能力的节奏先停一会儿(App 里见 AppDwell),单步、一批里的每一步都在这里停;
        // 组合动作(脚本)本身不停,里面的每一步经这里各自停。到了屏数上限、停留中用户插了话就不做
        val screenPaced = writing && !offScreen && !tools.composite(call.name)
        // The normal dwell policy may insert an idle scroll. Recovery must perform only the one reserved BACK.
        val dwelt = if (screenPaced && origin !is Origin.Rollback) tools.beforeWrite(call.name, outward = site != null) else Paced.NONE
        dwelt.stop?.let { stop ->
            return ran(Step(call, args, origin, before, writing = false, offScreen, verb, null, followUp, reads, preset = stop, pacedMs = paced + dwelt.waitMs))
        }
        var journalKey: String? = null
        var approvedSig: String? = null
        if (hardReason != null) {
            val finalSig = hardAim?.now()?.let(SensitiveActionRules::signature)
            if (finalSig == null || finalSig != SensitiveActionRules.signature(fresh) || isSteerPending()) {
                return ran(Step(call, args, origin, before, writing = false, offScreen, verb, null, followUp, reads,
                    preset = ToolExecution(buildJsonObject {
                        put("ok", false); put("executed", false); put("counts_as_failure", false)
                        put("error", "sensitive_action_reobserve")
                    })))
            }
            approvedSig = finalSig
            if (hardGate?.journalsActions == true) {
                // The position/verb identifies this particular target on the verified page. Never digest entered text.
                val a = hardAim?.args ?: args
                val target = fresh?.let { ClassifiedRisk.target(verb, a, it) }
                val targetKey = listOf(verb?.name, target?.role, target?.bounds,
                    (a["x"] as? JsonPrimitive)?.content?.toIntOrNull(), (a["y"] as? JsonPrimitive)?.content?.toIntOrNull(),
                ).joinToString(":")
                journalKey = hardGate.claimJournal(hardReason, finalSig, targetKey)
                if (journalKey == null) {
                    return ran(Step(call, args, origin, before, writing = false, offScreen, verb, null, followUp, reads,
                        preset = ToolExecution(buildJsonObject {
                            put("ok", false); put("executed", false); put("counts_as_failure", false)
                            put("error", "sensitive_action_outcome_unresolved")
                        })))
                }
            }
        }
        if (writing) {
            guards.noteAction()
            decision.noteWrite(call.name)
        }
        val step = Step(call, args, origin, before, writing, offScreen, verb, (d as? Decision.Traced)?.detail, followUp, reads, note = note,
            pacedMs = paced + dwelt.waitMs, idleScrolls = dwelt.idleScrolls, outward = site != null)
        // 动作一旦开始就做完并记下:脚本超时、任务取消都不能把它掐在半中间、漏掉记录
        // 对外动作告诉这块屏的能力(网页的页数上限只管浏览,见 PageDwell)
        site?.let(tools::outwardStart)
        var done = false
        try {
            suspend fun runVerified(): ActionOutcome {
                if (origin is Origin.Rollback) {
                    val live = checkpointScreen()
                    if (isSteerPending() || live == null || live.fuseSignature() != origin.expectedSignature ||
                        !BackAffordance.explicit(live.elements)) {
                        return ran(Step(call, args, origin, before, writing = false, offScreen, verb, null, followUp, reads,
                            preset = failCode("checkpoint_changed")))
                    }
                }
                if (navigation != null && hardReason == null && site == null && d == Decision.Clear) {
                    navigation(navigationStart(verb, call, args))
                }
                // Persistence can suspend. Verify again after the WAL claim and with automatic screen
                // control acquired, before dispatching anything. An abandoned claim stays non-replayable.
                if (approvedSig != null &&
                    (isSteerPending() || SensitiveActionRules.signature(hardAim?.now()) != approvedSig)) {
                    return ran(Step(call, args, origin, before, writing = false, offScreen, verb, null, followUp, reads,
                        preset = ToolExecution(buildJsonObject {
                            put("ok", false); put("executed", false); put("counts_as_failure", false)
                            put("error", "sensitive_action_reobserve")
                        })))
                }
                return ran(step)
            }
            val outcome = if (policy.actionCapMs == null && approvedSig == null && origin !is Origin.Rollback && navigation == null) ran(step) else {
                // 先在可取消区取得执行权，再保护脚本动作与记录；不能在 NonCancellable 内等人工交回。
                tools.withScreenControl(call.name, successful = {
                    it is ActionOutcome.Ran && it.exec.content["ok"] != JsonPrimitive(false)
                }) {
                    if (policy.actionCapMs == null) runVerified()
                    else withContext(NonCancellable) { runVerified() }
                }
            }
            if (screenPaced && outcome is ActionOutcome.Ran) tools.afterWrite(call.name, outcome.exec.content)
            if (site != null && outcome is ActionOutcome.Ran && outcome.exec.content["ok"] != JsonPrimitive(false)) {
                done = true
                pacing.noteDone(site, recorder.now())
            }
            return outcome
        } finally {
            site?.let { tools.outwardEnd(it, done) }
            journalKey?.let { key ->
                // The UI action return alone is not durable evidence. Keep it non-replayable until verified.
                withContext(NonCancellable) { hardGate?.markOutcomeUnknown(key) }
            }
        }
    }

    private class Step(
        val call: Part.ToolCall, val args: JsonObject, val origin: Origin, val before: List<GuardVerdict>, val writing: Boolean,
        val offScreen: Boolean, val verb: Verb?, val traced: String?, val followUp: FollowUp, val reads: GuardScope?,
        /** 没交给工具就有的结果(按描述找不到目标)。 */
        val preset: ToolExecution? = null,
        /** 附进结果的说明(按描述对上的是谁)。 */
        val note: JsonObject? = null,
        /** 执行前为对外动作的间隔、这块屏的节奏等了多久;算进这次调用的等待。 */
        val pacedMs: Long = 0,
        /** 执行前的停留里轻轻滚了几下;只进运行记录。 */
        val idleScrolls: Int = 0,
        /** 不可逆判定认出是对外动作(发送、提交);记进这次的活动。 */
        val outward: Boolean = false,
    )

    private suspend fun ran(s: Step): ActionOutcome {
        val call = s.call
        val policy = s.origin.policy
        val n = s.origin.step
        // 页面脚本里的每个动作经这里回来,同样走完整个入口;脚本里的读只在这一次调用里计数
        val subVerdicts = mutableListOf<GuardVerdict>()
        val sub = if (tools.composite(call.name)) {
            val script = Origin.Script(n)
            val window = if (script.policy.isolatedReads) GuardScope(canStop = false) else null
            SubActions { c ->
                val o = run(c, script, FollowUp.NONE, window)
                subVerdicts += o.before
                if (o is ActionOutcome.Ran) subVerdicts += o.after
                o.execution()
            }
        } else null
        val started = recorder.now()
        // 改状态的动作:记下执行前账本的位置,之后(含这次结果自带的那一屏)有没有重新读过由回答前的核对来看
        val changes = tools.declaredRisk(call.name) != Risk.Read && (s.offScreen || ClassifiedRisk.changesState(s.verb))
        val mark = tools.ledgerMark()
        // 这一步里等界面、打字、读屏、截图、认字、动作本身各花了多久(端口往里记;脚本的子步各装各的,不重复算)
        val timer = StepTimer()
        val raw = (s.preset ?: offScreen?.exhausted(call.name)?.let { ToolExecution(it) } ?: withContext(timer) { execute(s, sub) })
            .let { r -> s.note?.let { r.with(content = JsonObject(r.content + it)) } ?: r }
            .let { r -> if (s.pacedMs > 0) r.with(waitMs = r.waitMs + s.pacedMs) else r }
            .let { r -> if (s.idleScrolls > 0) r.with(record = JsonObject(r.record + ("idleScrolls" to JsonPrimitive(s.idleScrolls)))) else r }
        // 报了失败、也没说界面变了的动作什么也没改成:回答前不用为它再读一遍
        val failed = raw.content["ok"] == JsonPrimitive(false) && raw.changed != true
        if (changes && s.preset == null && !failed) recorder.noteChange(mark)
        val durationMs = recorder.now() - started
        val resolved = s.followUp.resolve(raw) ?: return ActionOutcome.Cancelled(s.before)
        tools.interfaces.checkAppAccess(tools.declared(call.name), after = true)

        val after = subVerdicts.toMutableList()
        after += if (s.offScreen) offScreen?.result(call.name, s.args, resolved.content).orEmpty() else guards.result(call.name, resolved.content)
        // 动作报回的实际效果先记(没有效果、换了地方),接着的画面就不再按指纹重复记
        (resolved.content["effect"] as? JsonObject)?.takeIf { !s.offScreen }?.let { effect ->
            val kind = (effect["kind"] as? JsonPrimitive)?.content ?: return@let
            after += guards.effect(kind, (effect["treeBlind"] as? JsonPrimitive)?.booleanOrNull == true)
        }
        val elements = resolved.screenElements ?: resolved.content["elements"] as? JsonArray
        val beforeFrameProgress = guards.progressVersion
        elementsHash(elements)?.let { after += guards.frame("$n:${call.id}", it) }
        if (guards.progressVersion != beforeFrameProgress) after.removeAll { it.code == "no_progress" }
        if (!s.offScreen) {
            if (s.verb in PAGE_READ_VERBS) {
                // 读到画面上次变化以来没读到过的内容(新的一屏、整页换了起点、脚本给出新结果)不算重读
                val fp = elementsHash(elements) ?: resultFingerprint(resolved.content)
                val beforeReadProgress = guards.progressVersion
                after += if (s.reads != null) guards.read(call.name, guards.firstSeen(fp, s.reads), s.reads, fp)
                else guards.read(call.name, guards.firstSeen(fp), fingerprint = fp)
                if (guards.progressVersion != beforeReadProgress) after.removeAll { it.code == "no_progress" }
            } else if (s.writing && resolved.changed != false && resolved.content["ok"] == JsonPrimitive(true)) {
                guards.pageChanged()
            }
        }
        if (enablePhoneUiFuse && s.writing && !s.offScreen && !tools.composite(call.name)) {
            val signatures = resolved.phoneUiSignatures.takeIf {
                tools.surfaceOf(call.name) == "phone" && resolved.content["ok"] == JsonPrimitive(true)
            }
            if (phoneUiFuse.action(signatures)) {
                recorder.event(RunEvent.State(recorder.now(), com.wangzan101.mika.core.safety.guard.PhoneUiFuse.CODE,
                    "step=$n tool=${call.name} unchanged=${com.wangzan101.mika.core.safety.guard.PhoneUiFuse.LIMIT}"))
            }
        }
        val (exec, content) = s.followUp.present(resolved, s.before + after)

        if (!s.offScreen) onScreenAction?.invoke(s.verb, s.args, exec)

        // 画面:模型单步交给调用方按它的顺序存;子步界面变了才当场存;回放不存
        val picture = if (policy.frames == Frames.Caller && s.verb != Verb.ViewPastScreens && !s.offScreen) exec.image ?: exec.frame else null
        val shotId = when (policy.frames) {
            Frames.Caller -> picture?.let { recorder.nextShot() }
            Frames.WhenChanged -> (exec.image ?: exec.frame)?.takeIf { exec.changed != false }?.let(recorder::saveFrame)
            Frames.None -> null
        }
        recorder.result(n, call.name, s.verb, content, exec.record, exec.changed, shotId, durationMs, policy.source, call.id, exec.waitMs,
            timing = StepTiming(
                settleMs = timer.settleMs, typeMs = timer.typeMs, paceMs = exec.waitMs,
                readMs = timer.ms(StepTimer.Part.Read), shotMs = timer.ms(StepTimer.Part.Shot),
                ocrMs = timer.ms(StepTimer.Part.Ocr), gestureMs = timer.ms(StepTimer.Part.Gesture),
            ))
        if (recorder.savesScreens) exec.playback?.let { capture ->
            val beforeId = capture.before?.let(recorder::saveFrame)
            val afterId = capture.after?.let(recorder::saveFrame)
            recorder.event(RunEvent.TaskPlayback(recorder.now(), n, call.name, call.id, beforeId, afterId,
                capture.mark, exec.content["ok"] == JsonPrimitive(true), policy.source))
        }
        ActivityRecord.of(tools, call.name, s.args, exec, n, policy.source, call.id, recorder.now(), s.outward, durationMs)?.let(recorder::event)
        if (policy.frames == Frames.WhenChanged && shotId != null) recorder.event(RunEvent.Media(recorder.now(), shotId, n, RunEvent.placeLabel(exec.place)))
        val seen = if (policy.routeTargets) routeTarget(call, s.verb, s.origin, exec) else null
        s.traced?.let { recorder.event(RunEvent.State(recorder.now(), "gate_unresolved", "${call.name} $it")) }
        return ActionOutcome.Ran(exec, s.before, after, content, durationMs, shotId.takeIf { picture != null }, picture, seen)
    }

    private suspend fun execute(s: Step, sub: SubActions?): ToolExecution {
        val call = if (s.offScreen && offScreen != null) offScreen.capTimeout(s.call, s.args) else s.call
        val policyCap = s.origin.policy.actionCapMs
        if (call.name.startsWith("phone_") && s.verb in BOUNDED_PHONE_VERBS) {
            // A compound phone action must not wait up to a second full step budget
            // for a protected child to finish after the outer deadline.
            val stepCap = if (s.origin is Origin.Script) PHONE_CHILD_ACTION_CAP_MS else PHONE_ACTION_CAP_MS
            val cap = minOf(policyCap ?: stepCap, stepCap)
            val started = recorder.now()
            recorder.event(RunEvent.State(started, "phone_dispatch_started", "step=${s.origin.step} tool=${call.name} callId=${call.id}"))
            val finished = boundedPhoneAction(cap) { tools.execute(call, pass, s.origin.step, sub) }
            if (finished != null) {
                recorder.event(RunEvent.State(recorder.now(), "phone_dispatch_completed", "step=${s.origin.step} tool=${call.name} callId=${call.id}"))
                return finished
            }
            val message = Feedback["action_dispatch_timeout"]
            recorder.event(RunEvent.State(recorder.now(), PHONE_ACTION_TIMEOUT, "step=${s.origin.step} tool=${call.name} callId=${call.id} capMs=$cap"))
            return ToolExecution(buildJsonObject {
                put("ok", false); put("error", PHONE_ACTION_TIMEOUT); put("message", message); put("recoverable", false)
            }, outcome = Outcome.Failure(message, recoverable = false))
        }
        val cap = policyCap ?: return tools.execute(call, pass, s.origin.step, sub)
        // 动作自己有上限
        return withTimeoutOrNull(cap) { tools.execute(call, pass, s.origin.step, sub) } ?: ToolExecution(buildJsonObject {
            put("ok", false); put("error", "action_timeout"); put("message", "the action did not finish within ${cap / 1000} s; read the screen before going on")
        })
    }

    /**
     * 开着回放时记路线要的目标元素和前后锚点(动作后多读一屏,返回它)。
     * 取不到目标、动作却生效了:路线不能缺步,标 incomplete,整条路线不记。
     */
    private suspend fun routeTarget(call: Part.ToolCall, verb: Verb?, origin: Origin, exec: ToolExecution): ScreenSnapshot? {
        if (!tools.captureTargets || tools.index[call.name]?.routable != true) return null
        // 只有端口明确说「不是密码框」才记原文
        val secret = (exec.content["secret"] as? JsonPrimitive)?.booleanOrNull != false
        val args = Redactor.args(verb, call.argsJson, secret)
        val effective = effectiveWrite(verb, exec.content)
        val source = origin.policy.source
        val none = Anchors(null, emptyList())
        val ui = tools.interfaces
        val captured = ui.lastActionTarget()
        if (captured == null) {
            if (effective) recorder.event(RunEvent.ActionTarget(recorder.now(), origin.step, call.name, args, null, none, none, true,
                callId = call.id, source = source, incomplete = true))
            return null
        }
        val seen = if (effective) ui.peek() else null
        val after = seen?.let(ui::anchorsAfter) ?: none
        recorder.event(RunEvent.ActionTarget(recorder.now(), origin.step, call.name, args, captured.first, captured.second, after, effective,
            callId = call.id, protected = ui.lastActionProtected(), source = source))
        return seen
    }

    /** 作用在 Mika 自己身上:不做;模型单步照常拿到说明、记进运行记录。 */
    private fun ownApp(call: Part.ToolCall, args: JsonObject, origin: Origin, before: List<GuardVerdict>, followUp: FollowUp): ActionOutcome {
        val content = Refusals.content(Refusals.OWN_APP, origin.policy.refusals, before, null, null)
        if (origin.policy.recordsRefusal) {
            followUp.refused(content)
            recorder.result(origin.step, call.name, tools.verb(call.name), content, tools.portRecord(call.name, args), null, null, 0, origin.policy.source, call.id)
        }
        return ActionOutcome.Refused(Refusals.OWN_APP, content, before)
    }

    private fun refuse(code: String, origin: Origin, before: List<GuardVerdict>) =
        ActionOutcome.Refused(code, Refusals.content(code, origin.policy.refusals, before, null, null), before)

    private fun approvalUnavailable(
        call: Part.ToolCall, args: JsonObject, origin: Origin, before: List<GuardVerdict>, hit: Irreversible, followUp: FollowUp,
    ): ActionOutcome {
        val code = "approval_unavailable"
        val content = Refusals.content(code, origin.policy.refusals, before, hit, null)
        if (origin.policy.recordsRefusal) {
            followUp.refused(content)
            recorder.result(origin.step, call.name, tools.verb(call.name), content, tools.portRecord(call.name, args), null, null, 0, origin.policy.source, call.id)
        }
        return ActionOutcome.Refused(code, content, before, hit)
    }

    /** 要问的一步没有同意(用户没同意,或问不到人):[answer] 就是结果,照被拦下一样记。 */
    private fun declined(
        call: Part.ToolCall, args: JsonObject, origin: Origin, before: List<GuardVerdict>, hit: Irreversible, answer: ToolExecution, followUp: FollowUp,
        code: String,
    ): ActionOutcome {
        recorder.confirmation(hit, if (code == "confirmation_declined") "declined" else "denied")
        if (origin.policy.recordsRefusal) {
            followUp.refused(answer.content)
            recorder.result(origin.step, call.name, tools.verb(call.name), answer.content, tools.portRecord(call.name, args), null, null, 0, origin.policy.source, call.id)
        }
        return ActionOutcome.Refused(code, answer.content, before, hit)
    }

    private fun blocked(
        call: Part.ToolCall, args: JsonObject, origin: Origin, before: List<GuardVerdict>, hit: Irreversible, reason: String?, followUp: FollowUp,
    ): ActionOutcome {
        recorder.confirmation(hit, if (reason != null) "mismatch" else "required")
        val code = if (reason != null) "confirmation_mismatch" else "confirmation_required"
        val content = Refusals.content(code, origin.policy.refusals, before, hit, reason)
        if (origin.policy.recordsRefusal) {
            followUp.refused(content)
            recorder.result(origin.step, call.name, tools.verb(call.name), content, tools.portRecord(call.name, args), null, null, 0, origin.policy.source, call.id)
        }
        return ActionOutcome.Refused(code, content, before, hit)
    }
}
