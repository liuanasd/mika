package com.wangzan101.mika.cloud

import android.content.Context
import android.content.SharedPreferences
import android.accessibilityservice.AccessibilityService
import android.os.SystemClock
import android.util.Log
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.core.cloud.CloudApi
import com.wangzan101.mika.core.cloud.CloudHttpError
import com.wangzan101.mika.core.cloud.PlanProgress
import com.wangzan101.mika.settings.SafetyPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private fun JsonObject.string(name: String): String {
    val value = this[name] ?: return ""
    require(value is JsonPrimitive && value.isString)
    return value.content
}

private data class PlannedStep(val frame: PlanFrame, val reply: JsonObject, val regionOffered: Boolean)

internal data class PlanTouchPoint(val x: Int, val y: Int)
internal data class PlanTouchStroke(val points: List<PlanTouchPoint>, val startMs: Int = 0, val durationMs: Int)

private fun JsonObject.optInt(name: String): Int? =
    (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull()

internal class PlanProposal(
    reply: JsonObject, task: String, frame: PlanFrame, step: Int, regionOffered: Boolean = false,
) {
    val inBurst = "burst" in reply
    val exactNavigation = (reply["burst"] as? JsonObject)?.get("exact_text") == JsonPrimitive(true)
    val id = reply.string("action_id")
    val type = reply.string("action_type")
    val targetRef = reply.string("target_ref")
    val text = reply.string("text")
    val direction = reply.string("direction")
    val packageName = reply.string("package_name")
    val reason = reply.string("reason")
    val x = reply.optInt("x")
    val y = reply.optInt("y")
    val x2 = reply.optInt("x2")
    val y2 = reply.optInt("y2")
    val durationMs = reply.optInt("duration_ms")
    val strokes: List<PlanTouchStroke> = (reply["strokes"] as? JsonArray)?.map { el ->
        val obj = el as JsonObject
        val pts = (obj["points"] as JsonArray).map { pe ->
            val po = pe as JsonObject
            PlanTouchPoint(requireNotNull(po.optInt("x")), requireNotNull(po.optInt("y")))
        }
        PlanTouchStroke(
            points = pts,
            startMs = obj.optInt("start_ms") ?: 0,
            durationMs = requireNotNull(obj.optInt("duration_ms")),
        )
    }.orEmpty()
    val visionRegion = VisionRegion.decode(reply, regionOffered, frame.boundDisplay.takeIf { frame.region != null })
    init {
        require(reply.keys.all { it in setOf("task_id", "step", "frame_id", "action_id", "action_type",
            "target_ref", "package_name", "text", "direction", "ttl_ms", "learning_allowed",
            "reuse_allowed", "knowledge_receipts", "reason", "checkpoint_id", "goal_revision_id", "checkpoint_mode", "burst",
            "vision_available", "vision_region", "x", "y", "x2", "y2", "duration_ms", "strokes") })
        require(!inBurst || frame.region == null)
        require("vision_available" !in reply || reply["vision_available"] == JsonPrimitive(true) ||
            reply["vision_available"] == JsonPrimitive(false))
        require(reply.string("task_id") == task && reply["step"] == JsonPrimitive(step) &&
            reply.string("frame_id") == frame.id && reply["ttl_ms"] == JsonPrimitive(60_000) &&
            Regex("act_[0-9a-f]{32}").matches(id) && type in frame.caps)
        val hasPoint = x != null && y != null && x in 0..1000 && y in 0..1000
        val hasPoint2 = x2 != null && y2 != null && x2 in 0..1000 && y2 in 0..1000
        require(when (type) {
            "tap", "double_tap", "long_press" -> (targetRef.isNotBlank()) xor hasPoint
            "drag" -> targetRef.isEmpty() && hasPoint && hasPoint2
            "multi_touch" -> targetRef.isEmpty() && strokes.isNotEmpty()
            "swipe", "input_text", "scroll", "finish" -> targetRef.isNotBlank()
            else -> targetRef.isEmpty()
        })
        require((packageName.isNotBlank()) == (type == "open_app"))
        require((text.isNotBlank()) == (type == "input_text" || type == "finish"))
        require(when (type) {
            "scroll" -> direction in setOf("up", "down")
            "swipe" -> frame.region != null && direction in setOf("up", "down", "left", "right")
            else -> direction.isEmpty()
        })
        require(type == "fail" || reason.isEmpty())
        require(text.codePointCount(0, text.length) <= if (type == "finish") 320 else 160)
    }
}

private data class PlanReceipt(val id: String, val result: String, val reason: String = "", val resource: String = "") {
    fun wire() = buildJsonObject {
        put("action_id", id)
        put("result", result)
        if (reason.isNotEmpty()) put("reason", reason)
        if (resource.isNotEmpty()) put("target_resource", resource)
    }
}

internal fun planState(response: JsonObject, taskId: String, step: Int? = null): String {
    require(response.string("task_id") == taskId)
    if (step != null) require(response["step"] == JsonPrimitive(step))
    return response.string("state").also { require(it in setOf("RUNNING", "VERIFIED_DONE", "FAILED",
        "PAUSED_FOR_HUMAN", "UNKNOWN", "CANCELLED")) }
}

/** A pending mutation is attached to the exact effect, never to the whole device. Previously
 * issued commands are never replayed. Legacy device-wide rows are inert; these keys are disjoint. */
internal class PlanJournal(private val prefs: SharedPreferences) {
    constructor(app: Context) : this(app.getSharedPreferences("mika-plan-journal-v2", Context.MODE_PRIVATE))
    private fun prefix(scope: String) = "effect:${planHash(scope.toByteArray())}:"

    @Synchronized fun unresolved(scope: String, task: String) =
        prefs.all.any { it.key.startsWith(prefix(scope)) && it.value == task }

    @Synchronized fun reserve(scope: String, task: String, key: String) {
        val name = prefix(scope) + key
        planRequire(!prefs.contains(name), "DUPLICATE_EFFECT",
            "此前这项修改尚未核实，未重复执行。你仍可开始其他任务。")
        check(prefs.edit().putString(name, task).commit() && prefs.getString(name, null) == task)
    }

    /** Only the exact reservation made in this invocation, before entering Android.
     * Never remove another task's marker or a marker whose native result is uncertain. */
    @Synchronized fun unreserve(scope: String, task: String, key: String) {
        val name = prefix(scope) + key
        check(prefs.getString(name, null) == task)
        check(prefs.edit().remove(name).commit())
    }

    // Clear only the known legacy auto-rotate reservation on the Dev installation.
    @Synchronized fun removeLegacyRotation(scope: String) {
        settle(scope, "task_e4cc3634136942c0b08331fcf2ebed9e")
    }

    @Synchronized fun settle(scope: String, task: String) {
        val entries = prefs.all.filter { it.key.startsWith(prefix(scope)) && it.value == task }
        if (entries.isEmpty()) return
        val edit = prefs.edit()
        entries.keys.forEach { edit.remove(it) }
        check(edit.commit())
    }
}

/** One device-bound task ID across revisions and network reconnection. No reconstruction of an old grant on process
 * restart. The agent cannot name a control that this device didn't offer in the very same frame. */
internal class V2PlanEngine(
    private val app: MikaApp,
    private val source: ScreenAccessibility,
    private val scope: String,
    private val taskId: String,
    private val original: String,
    private var apps: List<PlanApp>,
    private val client: CloudApi,
    private val journal: PlanJournal,
    private val valid: () -> Boolean,
    private val render: (PlanStatus) -> Unit,
) {
    private var goal = original
    private val devPerception = V33DevPerception.start(app)
    internal val secondary = SecondarySession(app, source, taskId, valid)
    private var screen = V2PlanScreen(app, source, apps, goal, valid, ::captureAudit, devPerception, secondary, taskId) { revision }
    private val recovery = V2PlanRecovery(taskId, SystemClock.elapsedRealtime())
    private val expires get() = recovery.expires
    private var pendingStep = 0
    private val burst = V2Burst()
    private var beforeCall: PlanReceipt? = null
    private var called = false
    private var beforeFrame: PlanFrame? = null
    private var resumeHeld = false
    private var expanded = false
    private var progressAfterSearch = ""
    private var visionAvailable = app.cloud.state.value.device?.visionAvailable == true
    private var lastVisual: PlanFrame? = null
    private var waitingOnPage = 0
    private var holdReason = ""
    val unresolved: Boolean get() = issued
    val revision get() = recovery.revision
    val acceptingRevision get() = recovery.note.isEmpty() && proof.isEmpty() && revision < V2PlanRecovery.MAX_REVISIONS

    private val used = mutableSetOf<String>()
    private val effects = mutableSetOf<String>()
    private var noChange = ""
    private var changedEffect = false
    private var lastWriteSurface: Set<List<Any?>>? = null
    private fun evidence(item: PlanControl) =
        listOf(item.resource, item.role, item.text, item.checked, item.path.takeIf { item.checked != null })
    private fun witnessed(frame: PlanFrame): Set<List<Any?>> =
        frame.items.filterNot { it.editable }.mapTo(mutableSetOf(), ::evidence)
    private var pendingReceipt: PlanReceipt? = null
    private var proof = ""
    private var landed = false
    private var touched = false
    private var issued = false
    private var step = 0
    private val privacyBack = ProtectedBack()
    private val antiBan = AntiBanController()
    private var consecutiveTransientErrors = 0

    companion object {
        internal val TRANSIENT_SCREEN_REASONS = setOf(
            "SCREEN_CHANGED", "STALE_FRAME", "UNSTABLE_SCREEN", "EXPIRED_FRAME",
        )
        internal const val MAX_TRANSIENT_SCREEN_RETRIES = 6
    }

    private fun pageContextDigest(frame: PlanFrame): String {
        val labels = frame.items.asSequence()
            .filter { !it.editable && it.text.isNotBlank() }
            .map { it.text.trim().take(48) }
            .take(8)
            .joinToString("|")
        return planHash("${frame.pkg}|${frame.localTitleDigest.orEmpty()}|$labels".toByteArray())
    }

    private fun captureAudit(status: String) {
        if (!app.packageName.endsWith(".dev")) return
        val code = when (status) {
            "PROTECTED_SCREEN", "SECURE_WINDOW", "STOP_PRIVATE_SURFACE", "WINDOW_CHANGED",
            "CAPTURE_UNCERTAIN", "CAPTURE_UNAVAILABLE", "OCR_EMPTY", "OCR_UNAVAILABLE", "OK",
            "PROJECTION_REJECTED" -> status
            else -> "UNAVAILABLE"
        }
        devPerception?.capture(code)
        Log.i("MikaPerception", "task_id=$taskId step=$step capture_status=$code")
    }

    private var stage = "INITIAL_OBSERVATION"
    private var tool = "none"
    var attempted = false
        private set

    private fun running() = valid() && SystemClock.elapsedRealtime() < expires
    private fun requireCurrent() = planRequire(running(), "SESSION_CHANGED", "任务已停止或已过期。")
    /** Recovery exists only inside the post-observation of one acknowledged non-write.
     * Never infer a display from a missing frame or consume a stale preflight after a pause. */
    private suspend fun backPastProtected(
        prior: PlanFrame, origin: ProtectedBack.Focus, detour: ProtectedBack.Focus, target: PlanApp,
        excluded: String, deadline: Long, boundRevision: Int, boundStep: Int,
    ): PlanFrame? {
        fun valid() = running() && source === ScreenAccessibility.instance.value &&
            !app.appAccess.sensitiveUi && !app.phone.smsLogin.privateLoginActive &&
            !issued && !touched && revision == boundRevision &&
            step == boundStep && pendingStep == step && recovery.note.isEmpty() && proof.isEmpty() &&
            secondary.displayId == origin.display && SystemClock.elapsedRealtime() < deadline
        fun focus() = secondary.backFocus(target, origin.display)
        try {
            val returned = withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                privacyBack.recover(origin, detour,
                    pageKey = planHash((target.pkg + ":" + excluded).toByteArray()),
                    limit = app.cloud.state.value.device?.privacyBackLimit ?: 3,
                    valid = { job.ensureActive(); valid() }, focus = ::focus,
                    main = {
                        valid() && ScreenAccessibility.mainInteractionCount() == detour.interactions &&
                            ScreenAccessibility.windowGeneration() == detour.generation &&
                            ScreenAccessibility.lastEventUptimeMs(origin.display) == detour.lastEvent &&
                            source.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    },
                    secondary = { display, window ->
                        secondary.back(window, display) { valid() && focus() == detour }
                    },
                    waitForChange = { delay(90) })
            } ?: return null
            // A key acknowledgement is not a receipt. Require the old public window, a new
            // generation, and two equal native reads matching the original public frame.
            if (!valid() || focus() != returned) return null
            val fresh = screen.stable()
            if (!valid() || !prior.same(fresh) || !fresh.visualEligible || fresh.generation != returned.generation ||
                focus() != returned) return null
            burst.clear()
            return fresh
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The original privacy hold survives Binder failure, S1/S2 or any ambiguous result.
            return null
        }
    }

    /** v4.4 C04-2: local-only slot lookup (local_slots_v1). Plaintext never leaves device. */
    private fun localSlotLookup(name: String): String? =
        app.getSharedPreferences("local_slots_v1", android.content.Context.MODE_PRIVATE).getString(name, null)
    // Only safe presentation fields are kept; a planning notice never creates
    // evidence of an executed action. The terminal receipt is a round, not another action.
    private var timeline = emptyList<PlanTimelineStep>()
    private var label = "准备执行"
    private var modelSummaryStep = 0
    private var summary = ""
        set(value) {
            field = value
            modelSummaryStep = 0 // Local messages and reconnects never inherit model attribution.
        }
    private fun status(state: String, msg: String): PlanStatus {
        val stage = when (state) {
            "VERIFIED_DONE" -> "任务完成"
            "PAUSED_FOR_HUMAN" -> "等待接管"
            "CANCELLED" -> "任务停止"
            "FAILED", "UNKNOWN" -> "未能完成"
            else -> label
        }
        return PlanStatus(taskId, scope, timeline.lastOrNull()?.step ?: 0, state, msg,
            issued || (state == "UNKNOWN" && effects.isNotEmpty()), stageLabel = stage,
            goalRevision = revision, resumeAllowed = holdReason != "USER_PROHIBITION",
            modelSummaryStep = if (state == "RUNNING" && step == modelSummaryStep) step else 0,
            thoughtSummary = if (state == "RUNNING") summary.ifBlank { msg } else msg, timeline = timeline)
    }
    private fun progress(msg: String) = render(status("RUNNING", msg))

    private fun revise(update: (PlanTimelineStep) -> PlanTimelineStep) {
        val current = timeline.lastOrNull()?.takeIf { it.step == step } ?: return
        timeline = timeline.dropLast(1) + update(current)
    }

    private fun streamed(update: PlanProgress) {
        if (!running() || update.step != step) return
        if (app.packageName.endsWith(".dev")) V2PlanPublicAudit.record(taskId, update, devPerception)
        // No terminal indication is presented until PlanProposal / planState
        // and the independent native evidence checks below have succeeded.
        if (update.goalStatus.isNotEmpty()) return
        label = CloudDisplay.text(update.stageLabel, label)
        val publicText = CloudDisplay.text(update.thoughtSummary, "")
        summary = publicText.ifBlank { "正在核对当前进度" }
        if (update.modelSummary && publicText.isNotBlank() && timeline.lastOrNull()?.step == step) {
            modelSummaryStep = step
        }
        if (update.webSearchStatus.isNotEmpty()) progressAfterSearch = update.webSearchStatus
        revise { it.copy(stageLabel = label, thoughtSummary = summary, webSearchStatus = progressAfterSearch) }
        progress(summary)
    }

    private fun presentAction(type: String) {
        val name = when (type) {
            "open_app" -> "打开应用"
            "tap" -> "点击控件"
            "long_press" -> "长按控件"
            "swipe" -> "滑动页面"
            "scroll" -> "滚动页面"
            "input_text" -> "填写内容"
            "back" -> "返回上页"
            "wait" -> "等待页面"
            "observe" -> "查看页面"
            "finish" -> "复核结果"
            else -> "说明阻碍"
        }
        label = name
        revise { it.copy(action = name) }
    }

    private fun presentReceipt(result: String, reason: String) {
        val text = when (result) {
            "APPLIED" -> "已执行"
            "VERIFIED" -> "手机已复核"
            "NO_CHANGE" -> if (reason == "NOT_ISSUED") "页面变化，未执行" else "未见变化"
            "HELD" -> "等待接管"
            "REJECTED" -> "已拦截"
            "UNKNOWN" -> "结果待核实"
            else -> "未完成"
        }
        revise { it.copy(result = text) }
    }

    // A subsequent ON is for future tasks. Even a rapid OFF → ON permanently
    // retires this session's pending hints, matching the Relay epoch fence.
    private val experienceSession = app.cloud.experienceSetting.value?.takeIf { it.scope == scope && it.active }
    private fun experienceActive() = experienceSession != null && app.cloud.experienceSetting.value === experienceSession

    private fun body(frame: PlanFrame?, index: Int, receipt: PlanReceipt?, jpeg: String? = null) = buildJsonObject {
        require(jpeg == null || frame?.region != null)
        require(jpeg != null || frame?.items.orEmpty().none { it.role == V36Glyphs.ROLE || it.glyph != null })
        if (frame != null) {
            putPlanPerception(jpeg, frame.boundDisplay.takeIf { frame.region != null })
        }
        val experience = frame != null && experienceActive()
        if (!experience || frame?.region != null) burst.clear()
        put("task_id", taskId)
        put("step", index)
        put("goal", if (frame == null) "" else original)
        put("frame_id", frame?.id ?: newPlanId())
        put("goal_revision_id", recovery.revision)
        if (frame != null && frame.region == null && index <= 3 && recovery.revision == 1 && recovery.note.isEmpty() &&
            !resumeHeld && experience) {
            put("burst", burst.observe(frame, goal, index, receipt?.result == "APPLIED"))
        }
        if (recovery.checkpoint.isNotEmpty()) {
            put("checkpoint_id", recovery.checkpoint)
            if (frame != null && recovery.note.isNotEmpty()) put("revision_note", recovery.note)
            if (frame != null && resumeHeld) put("resume_held", true)
        }
        val family = if (experience) V2RomFamily.current else null
        if (index == 1 && frame != null && app.packageName.endsWith(".dev")) {
            Log.i("MikaExperience", "task_id=" + taskId + " profile=" +
                (family ?: if (experience) "unknown" else "not_in_frame") + " api=" + android.os.Build.VERSION.SDK_INT)
        }
        if (family != null) {
            put("rom_family", family)
            put("android_api", android.os.Build.VERSION.SDK_INT)
        }
        put("app_package", frame?.pkg.orEmpty())
        put("app_version", frame?.version.orEmpty())
        frame?.foreground?.let { put("foreground_app", it.publicInfo()) }
        put("apps", JsonArray(if (frame == null) emptyList() else apps.map(PlanApp::publicInfo)))
        put("controls", JsonArray(frame?.items.orEmpty().map(PlanControl::projected)))
        put("capabilities", JsonArray(frame?.caps.orEmpty().map { JsonPrimitive(it) }))
        // Do not impersonate a legacy signed private grant. The device-wide, sanitized
        // experience lane is negotiated independently on every V2 request, including revisions.
        put("learning_allowed", false)
        put("learning_epoch", 0)
        put("reuse_allowed", false)
        receipt?.let { put("receipt", it.wire()) }
    }

    /** The only replay permitted here is the explicit pre-reservation
     * OCR_NEEDED response. It binds the same step, frame id and receipt; a
     * lost response still goes through the checkpoint protocol, never replay. */
    private suspend fun plan(live: CloudApi, source: PlanFrame, index: Int): PlannedStep {
        val force = noChange == "NO_EFFECT" || waitingOnPage >= 1 || source.region != null ||
            (visionAvailable && source.items.size <= 5)
        if (app.packageName.endsWith(".dev")) {
            val native = source.nativeSource ?: source
            val trigger = when {
                proof.isNotEmpty() -> "PROOF"
                !native.visualEligible -> "L1_GATE"
                source.region != null -> "REFRESH"
                noChange == "NO_EFFECT" -> "NO_EFFECT"
                waitingOnPage >= 2 -> "STAGNANT"
                native.nativeReady -> "L1_READY"
                else -> "SPARSE"
            }
            devPerception?.route(index, trigger, native.visualGate, native.items.size, waitingOnPage)
            Log.i("MikaPerception", "task_id=$taskId step=$index route=$trigger gate=${native.visualGate.name}" +
                " controls=" + native.items.size + " waits=" + waitingOnPage)
        }
        val revisionAtRead = revision
        val observation = if (proof.isNotEmpty()) V33Observation(source)
            else screen.observe(source, force, visionAvailable, refreshAllowed = {
                running() && !issued && revision == revisionAtRead && step == index &&
                    recovery.note.isEmpty() && proof.isEmpty()
            })
        observation.use {
            val captured = it.frame
            val image = proof.isEmpty() && visionAvailable && it.hasImage && lastVisual?.same(captured) != true
            var frame = if (image) captured else V33PlanProjection.textOnly(captured)
            requireCurrent()
            currentCoroutineContext().ensureActive()
            if (frame.region != null && proof.isEmpty()) {
                screen.requireVisualCurrent(it)
                if (image) lastVisual = frame
            }
            devPerception?.level(when {
                frame.region == null -> V33DevPerception.Level.L1
                image -> V33DevPerception.Level.L2
                else -> V33DevPerception.Level.L3
            })
            if (app.packageName.endsWith(".dev") && frame.region != null) Log.i("MikaPerception",
                "task_id=$taskId step=$index level=" + (if (image) "L2" else "L3") +
                    " boxes=" + frame.items.size + " image=" + image)
            // Bind the response to the actual request, not to the last known
            // gateway capability. An OCR_NEEDED retry is a fresh, text-only offer.
            suspend fun submit(jpeg: String?): PlannedStep {
                val request = body(frame, index, pendingReceipt, jpeg)
                val offered = jpeg != null // CloudApi separately verifies the exact HTTP response negotiation.
                return PlannedStep(frame, live.planV2(request, onProgress = ::streamed), offered)
            }
            return try {
                submit(if (image) it.jpeg() else null)
            } catch (e: CloudHttpError) {
                if (!image || e.status != 409 || e.code != "OCR_NEEDED") throw e
                visionAvailable = false
                it.close()
                requireCurrent()
                currentCoroutineContext().ensureActive()
                screen.observe(frame, force = true, wantImage = false, rebind = true).use { rechecked ->
                    screen.requireVisualCurrent(rechecked)
                    devPerception?.level(V33DevPerception.Level.DOWNGRADE_L3)
                    if (app.packageName.endsWith(".dev")) Log.i("MikaPerception",
                        "task_id=$taskId step=$index level=L3 downgrade=OCR_NEEDED")
                    frame = V33PlanProjection.textOnly(frame)
                    submit(null)
                }
            }
        }
    }

    private fun recovering() {
        if (pendingReceipt?.result == "HELD") return
        label = "正在重连"
        summary = "正在核对上次进度，不会重复执行。"
        progress(summary)
    }

    private fun traceCheckpoint(mode: String) {
        if (app.packageName.endsWith(".dev")) Log.i("MikaPlanV2", "task_id=" + taskId +
            " step=" + recovery.acceptedStep + " goal_revision_id=" + revision +
            " checkpoint_id=" + recovery.checkpoint + " checkpoint_mode=" + mode)
    }

    private fun verified(): PlanStatus {
        planRequire(proof.isNotBlank() && pendingReceipt?.result == "VERIFIED",
            "EVIDENCE_MISSING", "没有收到可核实的完成证据。")
        journal.settle(scope, taskId)
        return status("VERIFIED_DONE", "已核对：" + CloudDisplay.text(proof, "结果已在手机上复核"))
    }

    /** STATUS never consumes another preflight. Any action already sent into Android
     * must have an authentic receipt or remain uncertain, not get replayed. */
    private suspend fun reconnect(live: CloudApi, human: Boolean): PlanStatus? {
        val cursor = recovery.status(live, expires, ::running, ::recovering)
        traceCheckpoint(cursor.mode)
        if (cursor.revised) expanded = false
        if (pendingStep < cursor.step && cursor.state != "VERIFIED_DONE") pendingReceipt = null
        resumeHeld = false
        when (cursor.mode) {
            "NEW" -> step = 1
            "TERMINAL" -> return when (cursor.state) {
                "VERIFIED_DONE" -> verified()
                "CANCELLED" -> status("CANCELLED", "上次任务已停止。")
                "UNKNOWN" -> status("UNKNOWN", "操作结果待核实，未重复执行。")
                else -> status("FAILED", "上次任务未达到目标。")
            }
            "BLOCKED" -> {
                if (cursor.state == "PAUSED_FOR_HUMAN") {
                    holdReason = "USER_PROHIBITION"
                    return status("PAUSED_FOR_HUMAN", "已暂停，无法覆盖本次限制，请停止任务。")
                }
                return status(if (issued) "UNKNOWN" else "FAILED", "上次操作无法安全恢复，未重复执行。")
            }
            "HELD" -> {
                if (!human) return status("PAUSED_FOR_HUMAN", "请先在手机上处理，再点击继续。")
                require(cursor.state == "PAUSED_FOR_HUMAN" && holdReason != "USER_PROHIBITION")
                step = cursor.step + 1
                resumeHeld = true
                pendingReceipt = null
            }
            "RECEIPT", "REPLAN" -> {
                require(cursor.state == "RUNNING")
                if (pendingReceipt == null && cursor.mode == "RECEIPT") {
                    val missing = beforeCall
                    require(missing != null && cursor.step == pendingStep)
                    pendingReceipt = when {
                        !called -> missing
                        issued -> missing.copy(result = "UNKNOWN", reason = "PLAN_INTERRUPTED")
                        else -> {
                            val prior = beforeFrame
                            val fresh = screen.stable()
                            val observed = if (prior != null) screen.afterVisual(prior, fresh) else fresh
                            if (prior == null || observed.obscured || tool == "input_text" ||
                                prior.region != null && observed.region == null && prior.stamp == observed.stamp)
                                missing.copy(result = "UNKNOWN", reason = "PLAN_INTERRUPTED")
                            else if (observed.same(prior)) missing.copy(reason = "NO_EFFECT")
                            else {
                                if (tool == "open_app") landed = observed.pkg != app.packageName
                                missing.copy(result = "APPLIED", reason = "")
                            }
                        }
                    }
                }
                if (pendingReceipt != null) {
                    require(pendingStep == cursor.step)
                    step = cursor.step + 1
                } else {
                    step = cursor.step
                    if (cursor.wait > 0 && recovery.note.isEmpty()) delay(cursor.wait)
                }
            }
        }
        return null
    }

    private fun expandForNote() {
        if (expanded || recovery.note.isEmpty() || recovery.checkpoint.isEmpty()) return
        val more = PlanApplications.resolve(app, recovery.note).filterNot { next ->
            apps.any { old -> next.pkg == old.pkg } || PlanPrivacy.prohibits(goal, next.label) ||
                PlanPrivacy.prohibits(goal, next.pkg)
        }
        apps = (apps + more).take(8)
        screen = V2PlanScreen(app, source, apps, goal, valid, ::captureAudit, devPerception, secondary, taskId) { revision }
        expanded = true
    }

    private suspend fun reportHalt(live: CloudApi, r: PlanReceipt, message: String): PlanStatus {
        stage = "REPORT_TERMINAL"
        holdReason = r.reason
        if (r.result == "HELD") {
            // A slow acknowledgement must not keep the screen awake on a protected page.
            render(status("PAUSED_FOR_HUMAN", message))
            V2PlanService.release(taskId)
        }
        val result = live.planV2(body(null, step, r), onProgress = { update ->
            if (app.packageName.endsWith(".dev") && running() && update.step == step)
                V2PlanPublicAudit.record(taskId, update, devPerception)
        })
        val state = planState(result, taskId, step)
        return status(if (state == "UNKNOWN" && !touched) "FAILED" else state, message)
    }

    suspend fun execute(addition: String = "", resuming: Boolean = false): PlanStatus {
        if (app.packageName.endsWith(".dev")) journal.removeLegacyRotation(scope)
        summary = ""
        progress("正在核对本机状态")
        val live = client.restrictedTo(::running)
        try {
            if (addition.isNotEmpty()) {
                require(acceptingRevision && PlanPrivacy.validGoal(addition))
                recovery.enqueue(addition)
                goal += "；补充要求：" + addition
            }
            delay(300)
            var resync = attempted
            var human = resuming
            var frame: PlanFrame? = null
            if (!attempted) step = 1
            while (true) {
                try {
                    requireCurrent()
                    if (resync) {
                        burst.clear()
                        reconnect(live, human)?.let { return it }
                        frame = null
                        resync = false
                    }
                    val pending = pendingReceipt
                    if (pending != null && pending.result in setOf("HELD", "UNKNOWN", "FAILED", "REJECTED")) {
                        return reportHalt(live, pending, "上次操作的结果需要你核实，未重复操作。")
                    }
                    expandForNote()
                    val sourceFrame = frame ?: screen.stable()
                    if (recovery.checkpoint.isEmpty()) {
                        planRequire(!sourceFrame.obscured && sourceFrame.pkg == app.packageName,
                            "STALE_ENTRY", "请在 Mika 首页开始任务。")
                    }
                    val index = step
                    require(index > 0)
                    val steering = recovery.note.isNotEmpty() && recovery.checkpoint.isNotEmpty()
                    label = when {
                        steering -> "更新目标"
                        proof.isBlank() -> "规划下一步"
                        else -> "确认结果"
                    }
                    summary = when {
                        steering -> "正在结合新要求和之前的发现调整目标。"
                        proof.isBlank() -> "正在规划第 " + index + " 步"
                        else -> "正在核对最终回执"
                    }
                    progressAfterSearch = ""
                    if (proof.isBlank() && index < Int.MAX_VALUE) {
                        if (timeline.lastOrNull()?.step == index) timeline = timeline.dropLast(1)
                        // Bound the UI replay, not the logical step or the remote receipt ledger.
                        timeline = timeline.takeLast(2047) + PlanTimelineStep(index, label, summary)
                    }
                    progress(summary)
                    attempted = true
                    stage = "PLAN"
                    tool = "none"
                    val started = SystemClock.elapsedRealtime()
                    val (observed, response, regionOffered) = try {
                        plan(live, sourceFrame, index)
                    } catch (e: PlanHalt) {
                        // Never acknowledge a protected/unavailable visual page as
                        // observed. Report a hold for the actual prior action only.
                        if (e.verdict == "HELD" && pending != null && proof.isEmpty()) {
                            val held = pending.copy(result = "HELD", reason = e.reason)
                            pendingReceipt = held
                            return reportHalt(live, held, e.userMessage)
                        }
                        throw e
                    }
                    val received = SystemClock.elapsedRealtime()
                    requireCurrent()
                    currentCoroutineContext().ensureActive()
                    if ("state" in response) {
                        val state = planState(response, taskId, index)
                        return when {
                            state == "VERIFIED_DONE" && pendingReceipt?.result == "VERIFIED" && proof.isNotBlank() -> {
                                journal.settle(scope, taskId)
                                status(state, "已核对：" + CloudDisplay.text(proof, "结果已在手机上复核"))
                            }
                            state == "PAUSED_FOR_HUMAN" -> status(state, "等待你接管操作。")
                            else -> status(when {
                                state == "CANCELLED" -> state
                                state == "UNKNOWN" && (issued || touched) -> state
                                else -> "FAILED"
                            }, "没有取得完整的完成证据，未重复执行。")
                        }
                    }
                    check(index < Int.MAX_VALUE && proof.isEmpty() && received - started in 0..120_000L)
                    stage = "ACTION_DECODE"
                    // v4.4 C04-2: resolve {{slot:*}} on-device only; missing value holds for human.
                    val decodedResponse = if (response.string("action_type") == "input_text") {
                        val resolved = LocalPrivateSlots.resolve(response.string("text"), ::localSlotLookup)
                        planRequire(resolved != null, "SLOT_MISSING_LOCAL_VALUE", "缺少本地私密槽位值，请补充后继续。")
                        kotlinx.serialization.json.JsonObject(response + ("text" to kotlinx.serialization.json.JsonPrimitive(resolved!!)))
                    } else response
                    val action = PlanProposal(decodedResponse, taskId, observed, index, regionOffered)
                    visionAvailable = response["vision_available"] == JsonPrimitive(true)
                    require(used.add(action.id))
                    val revised = recovery.accept(response, index, steering, received)
                    if (revised || steering) {
                        burst.clear()
                        waitingOnPage = 0
                        lastVisual = null
                    }
                    if (observed.region == null && index == 2 && action.type == "tap" &&
                        experienceActive() && app.packageName.endsWith(".dev")) {
                        val selected = observed.items.firstOrNull { it.ref == action.targetRef }
                        val reason = when {
                            selected == null -> "NOT_PROJECTED"
                            selected.navigationProbe != "OK" -> selected.navigationProbe
                            V2Burst.exactRow(observed, selected, goal) -> "OFFERABLE"
                            else -> "ROW_GUARD"
                        }
                        Log.i("MikaPlanV2", "task_id=$taskId step=2 exact_navigation=$reason")
                    }
                    if (experienceActive()) burst.accept(response, action, index) else burst.clear()
                    if (revised) {
                        expanded = false
                        traceCheckpoint("REVISED")
                    } else traceCheckpoint("BOUND")
                    resumeHeld = false
                    human = false
                    tool = action.type
                    pendingReceipt = null
                    beforeCall = null
                    beforeFrame = null
                    pendingStep = index
                    called = false
                    if (recovery.note.isNotEmpty()) {
                        // The first request was still being bound when the user amended.
                        // Retire this unspent proposal; never execute it under the old goal.
                        resync = true
                        continue
                    }
                    presentAction(tool)
                    val deadline = minOf(received + 60_000L, expires)
                    val target = observed.items.firstOrNull { it.ref == action.targetRef }
                    try {
                        noChange = ""
                        stage = "GUARD"
                        frame = apply(live, observed, action, deadline)
                        waitingOnPage = if (action.type in setOf("wait", "observe") &&
                            frame.sameObservationSurface(observed)) minOf(2, waitingOnPage + 1) else 0
                        pendingReceipt = PlanReceipt(action.id, when {
                            proof.isNotBlank() -> "VERIFIED"
                            noChange.isNotEmpty() -> "NO_CHANGE"
                            else -> "APPLIED"
                        }, noChange, target?.resource.orEmpty())
                        if (action.inBurst) Log.i("MikaBurst", "step=" + index + " action=" + action.type +
                            " result=" + pendingReceipt?.result + " revision=" + revision)
                        pendingReceipt?.let { presentReceipt(it.result, it.reason) }
                        recovery.progressed()
                        consecutiveTransientErrors = 0
                        step++
                    } catch (e: PlanHalt) {
                        if (!issued && !touched && e.reason in TRANSIENT_SCREEN_REASONS) {
                            consecutiveTransientErrors++
                            Log.i("MikaPlanV2", "task_id=$taskId step=$step action=$tool transient_replan=${e.reason} count=$consecutiveTransientErrors")
                            if (consecutiveTransientErrors <= MAX_TRANSIENT_SCREEN_RETRIES) {
                                val r = PlanReceipt(action.id, "NO_CHANGE", if (called) "NO_EFFECT" else "NOT_ISSUED", target?.resource.orEmpty())
                                pendingReceipt = r
                                presentReceipt(r.result, r.reason)
                                frame = null
                                step++
                                progress("页面刚刚变化，正在重新识屏规划…")
                                delay(320L)
                                continue
                            }
                            val held = PlanReceipt(action.id, "HELD", e.reason, target?.resource.orEmpty())
                            pendingReceipt = held
                            presentReceipt(held.result, held.reason)
                            step++
                            return reportHalt(live, held, "页面持续变动未能稳定，请确认当前界面后点击继续。")
                        }
                        val verdict = if (issued && touched) "UNKNOWN" else e.verdict
                        Log.i("MikaPlanV2", "task_id=" + taskId + " step=" + step + " action=" + tool +
                            " stage=" + stage + " result=" + verdict + " reason=" + e.reason + " unresolved=" + issued)
                        val r = PlanReceipt(action.id, verdict, e.reason, target?.resource.orEmpty())
                        pendingReceipt = r
                        presentReceipt(verdict, e.reason)
                        step++
                        return reportHalt(live, r, e.userMessage)
                    }
                } catch (e: PlanHalt) {
                    if (e.reason in TRANSIENT_SCREEN_REASONS && !issued && !touched) {
                        consecutiveTransientErrors++
                        Log.i("MikaPlanV2", "task_id=$taskId step=$step outer_transient_replan=${e.reason} count=$consecutiveTransientErrors")
                        if (consecutiveTransientErrors <= MAX_TRANSIENT_SCREEN_RETRIES) {
                            frame = null
                            progress("页面正在刷新，重新获取当前画面…")
                            delay(320L)
                            continue
                        }
                        return status("PAUSED_FOR_HUMAN", "页面持续变动未能稳定，请确认当前界面后点击继续。")
                    }
                    if (e.verdict == "HELD") {
                        if (app.packageName.endsWith(".dev"))
                            Log.i("MikaPlanV2", "task_id=$taskId step=$step privacy_hold rule=${e.reason} class=" +
                                e.privacy.ifEmpty { "S1S2_OR_UNCLASSIFIED" })
                        return status("PAUSED_FOR_HUMAN", e.userMessage)
                    }
                    throw e
                } catch (e: Exception) {
                    recovery.backoff(e, ::recovering)
                    resync = true
                    frame = null
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = when (e) {
                is CloudHttpError -> "http=${e.status} relay_code=" +
                    (e.code.takeIf { Regex("[A-Z][A-Z0-9_]{1,63}").matches(it) } ?: "REDACTED")
                is PlanHalt -> "reason=${e.reason}"
                else -> "error_type=${e.javaClass.simpleName}"
            }
            Log.i("MikaPlanV2", "task_id=$taskId step=$step action=$tool stage=$stage $reason unresolved=$issued")
            // Only reconcile the terminal state. Never resend any native operation.
            val result = withContext(NonCancellable) {
                withTimeoutOrNull(4_000) {
                    runCatching {
                        if (attempted) planState(client.planStatusV2(taskId), taskId) else null
                    }.getOrNull()
                }
            }
            if (result == "VERIFIED_DONE" && proof.isNotEmpty() && pendingReceipt?.result == "VERIFIED") {
                journal.settle(scope, taskId)
                return status("VERIFIED_DONE", "已核对：" + CloudDisplay.text(proof, "结果已在手机上复核"))
            }
            val hint = when (e) {
                is PlanHalt -> e.userMessage
                is CloudHttpError -> when {
                    e.code in setOf("DEVICE_BUSY", "DEVICE_NOT_ACTIVATED") -> cloudError(e.code)
                    e.status == 401 -> "云端凭据已失效，请检查设备授权。"
                    e.status == 429 -> "云端暂时限流，未重复操作。"
                    e.status == 404 || e.status == 400 -> "未收到新版云端协议的有效回执，请核对服务版本。"
                    e.status == 409 -> "本次任务或页面已失效，未重复操作。"
                    e.status == 422 -> "云端未能生成符合本机能力的安全操作。"
                    else -> "云端返回 " + e.status + "，本机已停止，未重复执行。"
                }
                else -> "未收到可核验的云端或手机回执，已停止本次任务。"
            }
            return status(result?.takeIf { it in setOf("FAILED", "CANCELLED", "PAUSED_FOR_HUMAN") } ?:
                if (touched || issued) "UNKNOWN" else "FAILED", hint)
        }
    }

    private suspend fun apply(live: CloudApi, frame: PlanFrame, a: PlanProposal, deadline: Long): PlanFrame {
        if (a.type == "fail") {
            if (a.reason == "NO_PROGRESS") {
                // Only local action labels, never a screen value or a model-generated target.
                val tried = timeline.takeLast(7).dropLast(1).map { it.action }.filter { it.isNotBlank() }
                    .distinct().joinToString("、").ifBlank { "切换页面" }
                throw PlanHalt("NO_PROGRESS", "已尝试" + tried +
                    "，仍在相同页面往返。请补充方向，或接管一步后点继续。", "HELD")
            }
            val why = when (a.reason) {
                "MISSING_CAPABILITY" -> "当前手机无法提供所需操作能力。"
                "EVIDENCE_MISSING" -> "没有足够的页面证据核实结果。"
                "USER_INPUT_NEEDED", "GOAL_AMBIGUOUS" -> "请明确目标应用、操作对象及要达到的结果。"
                else -> "没有找到可安全完成目标的路径。"
            }
            throw PlanHalt("NO_PATH", why, if (a.reason in setOf("USER_INPUT_NEEDED", "GOAL_AMBIGUOUS")) "HELD" else "FAILED")
        }
        if (a.type == "finish") {
            stage = "FINAL_EVIDENCE"
            progress("正在独立复读结果")
            val item = frame.target(a.targetRef)
            val second = if (frame.region == null) screen.stable() else {
                screen.observe(frame, force = true, wantImage = false, rebind = true).use {
                    screen.requireVisualCurrent(it)
                    it.frame
                }
            }
            val fresh = second.target(a.targetRef)
            // Bind the model's selected evidence to this exact, re-read native state.
            // The prose can summarize multiple controls; an editable echo is never proof.
            planRequire(landed && frame.same(second) && item == fresh && !fresh.editable &&
                (fresh.text.isNotBlank() || fresh.checked != null) &&
                (!touched || changedEffect && evidence(fresh) !in lastWriteSurface.orEmpty()) &&
                PlanPrivacy.safeLabel(a.text) &&
                SystemClock.elapsedRealtime() < deadline, "EVIDENCE_MISSING",
                "当前页面没有可复核的最终结果，未标记完成。")
            proof = a.text
            return second
        }
        if (a.type == "wait" || a.type == "observe") {
            stage = "OBSERVE"
            progress("正在重新观察当前页面")
            delay(if (a.type == "wait") 850L else 220L)
            return screen.stable()
        }
        val target = a.targetRef.takeIf { it.isNotEmpty() }?.let(frame::target)
        AntiBanController.detectRiskControl(frame.items)?.let { hit ->
            throw PlanHalt("STOP_PRIVATE_SURFACE", "检测到平台风控或人机验证（$hit），已自动暂停交由你处理。", "HELD")
        }
        val isEffect = when (a.type) {
            "open_app" -> {
                val entry = apps.singleOrNull { it.pkg == a.packageName }
                if (entry != null && !SafetyPreferences.current().allowS3 &&
                    (PlanPrivacy.prohibits(goal, entry.label) || PlanPrivacy.prohibits(goal, entry.pkg)))
                    throw PlanHalt("USER_PROHIBITION", "已阻止打开你明确禁止的应用。", "HELD")
                planRequire(apps.any { it.pkg == a.packageName } && a.packageName != frame.pkg,
                    "APP_NOT_REQUESTED", "没有授权打开该应用，或已在该应用中。")
                false
            }
            "tap", "double_tap", "long_press", "swipe", "drag", "multi_touch", "input_text" -> {
                if (target == null) {
                    // Direct normalized coordinate gesture (pure-vision tap/double_tap/long_press/drag/multi_touch).
                    planRequire(a.type in setOf("tap", "double_tap", "long_press", "drag", "multi_touch"),
                        "NO_ACTION_SUPPORT", "此操作缺少有效目标。")
                    false
                } else if (frame.region != null) {
                    PlanPrivacy.guardVisual(goal, target, a.type)
                } else {
                    if (a.type == "input_text") {
                        planRequire(target.editable, "NO_ACTION_SUPPORT", "目标控件不支持输入。")
                    }
                    val effect = PlanPrivacy.guard(goal, target, if (a.type == "input_text") a.text else null)
                    effect && !(a.type in setOf("tap", "double_tap") && PlanPrivacy.navigationTap(target))
                }
            }
            "scroll" -> {
                planRequire(target?.scrollable == true, "NO_ACTION_SUPPORT", "此区域不能滚动。")
                false
            }
            "back", "home" -> {
                planRequire(frame.pkg != app.packageName, "STALE_ENTRY", "当前已在 Mika 首页。")
                false
            }
            else -> throw PlanHalt("UNSUPPORTED", "不支持该操作。", "REJECTED")
        }
        val reversibleToggle = a.type == "tap" && target?.reversibleControl == true
        val effectKey = if (isEffect && !reversibleToggle) {
            val item = requireNotNull(target)
            // Scope per-page content digest so repeated actions (e.g. "立即沟通") on DIFFERENT jobs
            // succeed while duplicate clicks on the SAME job page are still strictly blocked.
            val pageCtx = pageContextDigest(frame)
            val parts = listOf(PlanApplications.folded(goal), frame.pkg, pageCtx, a.type, item.resource,
                item.role, if (item.editable) item.path else item.text, item.checked, a.text)
            planHash(parts.joinToString("") { it.toString().let { part -> "${part.length}:$part" } }.toByteArray())
        } else null
        val antiBanOn = SafetyPreferences.current().antiBanEnabled
        val preWait = antiBan.preActionDelayMs(antiBanOn, a.type, target?.text.orEmpty())
            .coerceAtMost((deadline - SystemClock.elapsedRealtime() - 4_500L).coerceAtLeast(0L))
        if (preWait > 0L) {
            if (a.type == "tap" && target != null && AntiBanController.isDeliveryControl(target.text)) {
                progress("防封保护：模拟真人浏览页面（${(preWait + 500) / 1000} 秒）…")
            }
            delay(preWait)
            currentCoroutineContext().ensureActive()
        }
        progress(when (a.type) {
            "open_app" -> "正在打开本次目标应用"
            "tap" -> "正在核对目标控件"
            "double_tap" -> "正在执行双击操作"
            "long_press" -> "正在执行长按操作"
            "swipe" -> "正在核对滑动区域"
            "drag" -> "正在执行拖动操作"
            "multi_touch" -> "正在执行多指并发手势"
            "input_text" -> "正在核对填写内容"
            "scroll" -> "正在浏览页面"
            "home" -> "正在返回桌面"
            else -> "正在返回上一页"
        })
        requireCurrent()
        stage = "PREFLIGHT"
        beforeCall = PlanReceipt(a.id, "NO_CHANGE", "NOT_ISSUED", target?.resource.orEmpty())
        beforeFrame = frame
        val receipt = live.planStatusV2(taskId, a.id)
        planRequire(planState(receipt, taskId, step) == "RUNNING", "STALE_TASK", "任务已停止，未执行旧步骤。")
        currentCoroutineContext().ensureActive()
        val launching = a.type == "open_app"
        var launchFailure = "none"
        var after: PlanFrame? = null
        var handed = false
        var tapRoute = "none"
        var reserved = false
        var ack: Boolean? = null
        var outcome = "INTERRUPTED"
        fun matchesField(view: PlanFrame, item: PlanControl): Boolean {
            if (view.pkg != frame.pkg) return false
            val candidates = view.items.filter { it.editable && it.resource == item.resource && it.text == a.text }
            return candidates.any { it.path == item.path } || candidates.size == 1 &&
                frame.items.count { it.editable && it.resource == item.resource } == 1
        }
        // Never infer a wrong turn from the model, previous imagery or an incidental
        // "account" label. Only the current user's explicit destination veto can qualify.
        val excluded = if (a.type == "tap" && !a.inBurst && !isEffect && !touched && !issued && revision == 1 &&
            target != null && frame.region == null && frame.visualEligible && frame.foreground == null &&
            (V2Burst.exactRow(frame, target, goal) || PlanPrivacy.navigationTap(target) &&
                !PlanPrivacy.guard(goal, target, null))) ProtectedBack.excludedPage(goal) else null
        val principal = if (excluded != null) apps.singleOrNull { it.pkg == frame.pkg } else null
        val boundRevision = revision
        val boundStep = step
        var origin = principal?.let {
            try {
                secondary.backFocus(it, frame.boundDisplay)?.takeIf { focus ->
                    focus.window == frame.window && focus.generation == frame.generation
                }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        }
        try {
            stage = "BEFORE_HANDOFF"
            val acknowledged = try {
                // A preference change may race a streamed offer or its preflight.
                // Reuse the existing stale-frame path to replan without a native tap.
                if (!experienceActive()) burst.clear()
                burst.beforeHandoff(frame, goal, a, revision)
                screen.act(frame, a, deadline, reserve = {
                    requireCurrent()
                    if (effectKey != null) {
                        planRequire(effects.add(effectKey), "DUPLICATE_EFFECT", "这项操作已执行，未重复提交。")
                        journal.reserve(scope, taskId, effectKey)
                        reserved = true
                    }
                }, handoff = {
                    requireCurrent()
                    planRequire(!a.inBurst || experienceActive(), "STALE_FRAME", "已关闭经验复用，重新识别当前页面。")
                    if (origin != null && (handed || origin?.generation != ScreenAccessibility.windowGeneration())) origin = null
                    if (effectKey != null) {
                        issued = true
                        touched = true
                    }
                    called = true
                    handed = true
                    stage = "ANDROID_CALL"
                }, route = { tapRoute = it })
            } catch (e: CancellationException) {
                throw e
            } catch (e: PlanHalt) {
                if (launching) launchFailure = e.reason
                outcome = e.reason
                if ((handed && !(a.type == "tap" && e.reason == "WINDOW_TRANSITION")) || e.reason !in setOf("STALE_FRAME", "SCREEN_CHANGED", "UNSTABLE_SCREEN", "EXPIRED_FRAME",
                        "WINDOW_TRANSITION", "WINDOW_UNCERTAIN", "NO_WINDOW", "NO_PACKAGE",
                        "NO_SAFE_SURFACE", "NO_ACTION_SUPPORT")) throw e
                // A consumed preflight is NOT a native call. Ask for a new decision using a
                // fresh frame; the stale action id is spent and may never be executed.
                if (e.reason == "WINDOW_TRANSITION") delay(700)
                if (handed) return screen.stable(repeatFrame = false).also {
                    after = it
                    noChange = if (it.same(frame)) "NO_EFFECT" else ""
                    issued = false
                }
                noChange = if (a.type in setOf("tap", "double_tap", "long_press", "swipe", "drag", "multi_touch", "input_text"))
                    "NOT_ISSUED" else "PAGE_CHANGED"
                stage = "REFRESH_UNISSUED"
                return screen.stable(repeatFrame = false).also { after = it }
            } catch (e: Exception) {
                if (!launching || !handed) throw e
                launchFailure = e.javaClass.simpleName
                false
            } finally {
                if (!handed && reserved && effectKey != null) {
                    journal.unreserve(scope, taskId, effectKey)
                    effects.remove(effectKey)
                }
            }
            ack = acknowledged
            stage = "POST_OBSERVATION"
            // Allow the IME and asynchronous result list to settle. Only observe, never
            // attempt another click or text operation while awaiting post-state evidence.
            delay(when {
                a.type == "input_text" && target?.search == true -> 850L
                reversibleToggle -> 1_000L
                a.type == "tap" || a.type == "long_press" -> 650L
                launching -> 600L
                else -> 380L
            })
            val from = origin
            val probe = if (from != null && excluded != null && acknowledged && handed &&
                tapRoute in setOf("node", "parent")) ProtectedBack.Probe(excluded) else null
            val nativeAfter = try {
                screen.stable(
                    launched = a.packageName.takeIf { launching && acknowledged },
                    repeatFrame = !reversibleToggle,
                    detour = probe,
                ) { candidate ->
                    when {
                        frame.region != null -> true
                        a.type == "tap" -> !candidate.same(frame)
                        !acknowledged || target == null -> true
                        a.type == "input_text" -> matchesField(candidate, target)
                        isEffect -> !candidate.same(frame)
                        else -> true
                    }
                }
            } catch (e: PlanHalt) {
                val detour = probe?.witness
                if (e.reason != "STOP_PRIVATE_SURFACE" || e.privacy != "OTHER" || e.verdict != "HELD" ||
                    from == null || detour == null || principal == null || excluded == null) throw e
                backPastProtected(frame, from, detour, principal, excluded, deadline, boundRevision, boundStep)
                    ?: throw e
            }
            val observedStep = step
            val observedRevision = revision
            val observed = screen.afterVisual(frame, nativeAfter) {
                running() && handed && step == observedStep && revision == observedRevision &&
                    recovery.note.isEmpty() && proof.isEmpty()
            }
            after = observed
            stage = "POST_EVIDENCE"
            if (launching) {
                if (observed.obscured || observed.pkg == frame.pkg) {
                    noChange = if (acknowledged) "LAUNCH_TIMEOUT" else "LAUNCH_DENIED"
                    progress("目标应用没有进入前台，正在重新观察。可在应用详情核对后台弹出界面权限。")
                } else {
                    landed = observed.pkg != app.packageName
                }
            } else if (a.type == "input_text") {
                val field = requireNotNull(target)
                if (!matchesField(observed, field)) {
                    val blank = observed.pkg == frame.pkg && observed.window == frame.window &&
                        field.text.isEmpty() && observed.items.any { it.editable && it.path == field.path &&
                            it.resource == field.resource && it.hint == field.hint && it.text.isEmpty() }
                    planRequire(blank && !acknowledged, "INPUT_UNKNOWN", "未能核实编辑后的内容，未重复填写。")
                    if (handed && reserved && effectKey != null) {
                        journal.unreserve(scope, taskId, effectKey)
                        effects.remove(effectKey)
                    }
                    noChange = "NO_EFFECT"
                    issued = false
                    return observed
                }
            } else if (!isEffect && (!acknowledged || observed.same(frame))) {
                noChange = "NO_EFFECT"
            }
            if (a.type == "tap" || a.type == "long_press" || a.type == "swipe") {
                val frameChanged = !observed.obscured && !observed.same(frame) &&
                    (frame.region == null || observed.region != null || observed.stamp != frame.stamp)
                noChange = if (frameChanged) "" else "NO_EFFECT"
                if (isEffect && (acknowledged || frameChanged)) {
                    touched = true
                    // Re-tapping an already selected reversible control is not a new
                    // effect and must not discard the real change from a previous step.
                    if (frameChanged || !reversibleToggle) {
                        lastWriteSurface = witnessed(frame)
                        changedEffect = frameChanged
                    }
                }
                // The receipt describes the latest screen, not merely the Android return value.
                // Keep the doubt marker for a possibly issued non-reversible write.
                if (frameChanged || !isEffect || reversibleToggle) issued = false
            } else if (isEffect) {
                lastWriteSurface = witnessed(frame)
                changedEffect = observed.items.any { !it.editable && it.text == a.text &&
                    evidence(it) !in lastWriteSurface.orEmpty() }
                issued = false
            }
            outcome = noChange.ifEmpty { "APPLIED" }
            AntiBanController.detectRiskControl(observed.items)?.let { hit ->
                throw PlanHalt("STOP_PRIVATE_SURFACE", "检测到平台风控或人机验证（$hit），已自动暂停交由你处理。", "HELD")
            }
            if (a.type == "tap" && target != null && AntiBanController.isDeliveryControl(target.text) &&
                noChange.isEmpty()) {
                val (cooldownMs, notice) = antiBan.onDeliveryCompleted(SafetyPreferences.current().antiBanEnabled)
                if (cooldownMs > 0L) {
                    progress(notice)
                    delay(cooldownMs)
                    currentCoroutineContext().ensureActive()
                }
            }
            return observed
        } catch (e: PlanHalt) {
            outcome = e.reason
            if (launching && launchFailure == "none") launchFailure = e.reason
            throw e
        } finally {
            if (!launching) {
                val checkedAfter = after?.items?.singleOrNull {
                    target != null && it.resource == target.resource && it.role == target.role && it.path == target.path
                }?.checked
                Log.i("MikaPlanV2", "task_id=$taskId step=$step action=$tool stage=$stage handed=$handed" +
                    " ack=$ack tap_route=$tapRoute reason=$outcome receipt=${noChange.ifEmpty { outcome }}" +
                    " role=${target?.role} checked_before=${target?.checked} checked_after=$checkedAfter before_nodes=${frame.nodeCount}" +
                    " after_nodes=${after?.nodeCount ?: -1} after_controls=${after?.items?.size ?: -1}")
            } else {
                val end = after
                // Never include the goal, labels, control text, Intent contents or exception messages.
                Log.i("MikaPlanV2", "task_id=$taskId step=$step action=open_app target=${a.packageName}" +
                    " before_package=${frame.pkg} before_nodes=${frame.nodeCount} before_controls=${frame.items.size}" +
                    " after_package=${end?.pkg ?: "unavailable"} after_nodes=${end?.nodeCount ?: -1}" +
                    " after_controls=${end?.items?.size ?: -1} exception=$launchFailure" +
                    " receipt=${if (end == null) "UNVERIFIED" else noChange.ifEmpty { "OBSERVED" }}")
            }
        }
    }
}
