package com.wangzan101.mika.cloud

import android.content.Context
import android.content.SharedPreferences
import android.accessibilityservice.AccessibilityService
import android.os.SystemClock
import android.util.Log
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.capsule.IslandPreferences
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
    val exploreMode = reply["explore_mode"] == JsonPrimitive(true)
    val humanPrompt = reply.string("human_prompt")
    val stageLabel = reply.string("stage_label")
    val runtimeConfig = reply["runtime_config"] as? JsonObject
    val visionRegion = VisionRegion.decode(reply, regionOffered, 0.takeIf { frame.region != null })
    init {
        // Forward-compatible server-driven protocol: allow new server fields without breaking
        // installed clients while still strictly validating required execution envelope fields.
        require(!inBurst || frame.region == null)
        require("vision_available" !in reply || reply["vision_available"] == JsonPrimitive(true) ||
            reply["vision_available"] == JsonPrimitive(false))
        require(reply.string("task_id") == task && reply["step"] == JsonPrimitive(step) &&
            reply.string("frame_id") == frame.id && reply["ttl_ms"] == JsonPrimitive(60_000) &&
            Regex("act_[0-9a-f]{32}").matches(id) && type in frame.caps)
        val hasPoint = x != null && y != null && x in 0..1000 && y in 0..1000
        val hasPoint2 = x2 != null && y2 != null && x2 in 0..1000 && y2 in 0..1000
        require(when (type) {
            "tap", "double_tap", "long_press" -> targetRef.isNotBlank() || hasPoint || visionRegion != null
            "drag" -> targetRef.isEmpty() && hasPoint && hasPoint2
            "multi_touch" -> targetRef.isEmpty() && strokes.isNotEmpty()
            "swipe", "scroll" -> true
            "input_text" -> targetRef.isNotBlank() || hasPoint
            "finish" -> targetRef.isNotBlank() || frame.region != null
            else -> targetRef.isEmpty()
        })
        require((packageName.isNotBlank()) == (type == "open_app"))
        require((text.isNotBlank()) == (type == "input_text" || type == "finish"))
        require(when (type) {
            "scroll" -> direction in setOf("up", "down")
            "swipe" -> direction in setOf("up", "down", "left", "right")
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
    private val source: ScreenAccessibility?,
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
    private fun createScreen(): PlanScreenDriver = source?.let { svc ->
        V2PlanScreen(app, svc, apps, goal, valid, ::captureAudit, devPerception, secondary, taskId) { revision }
    } ?: ShellPureVisionScreen(app, apps, goal, valid, ::captureAudit, secondary, taskId)
    private var screen: PlanScreenDriver = createScreen()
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
    private var visionAvailable = app.cloud.state.value.device?.visionAvailable ?: true
    private var preferL2Vision = true
    private var appCatalogLimit = 80
    private var pendingUserDemos: List<UserDemoRecorder.DemoStep> = emptyList()
    private var lastVisual: PlanFrame? = null
    private var waitingOnPage = 0
    private var holdReason = ""
    val unresolved: Boolean get() = issued
    val revision get() = recovery.revision
    val acceptingRevision get() = recovery.note.isEmpty() && proof.isEmpty() && revision < V2PlanRecovery.MAX_REVISIONS

    private val used = mutableSetOf<String>()
    private val effects = mutableSetOf<String>()
    private var noChange = ""
    private var uncertainReason = ""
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
    private var lastCompletedRawAction: String = ""
    private var lastCompletedResult: String = ""
    private val deliveredVisualDigests = mutableListOf<String>()
    private var pendingAntiBanCooldownMs: Long = 0L
    private var pendingAntiBanNotice: String = ""
    private var pendingAntiBanOrigin: WaitOrigin = WaitOrigin.ANTI_BAN_COOLDOWN
    private var currentStepAntiBanWait: Boolean = false
    private var lastIndependentActionDoneMs: Long = 0L
    private val waitGate = InterruptibleWaitGate()
    private val pendingLiveRevision = java.util.concurrent.atomic.AtomicReference<String?>(null)
    @Volatile internal var lastTargetApp: PlanApp? = null

    internal fun wakeForControl(reason: String) {
        waitGate.wake(reason)
    }

    /**
     * Submits a live user steering note without pausing the task or destroying SecondarySession.
     * Wakes any active wait immediately (< 100ms) and NEVER pre-increments `goal_revision_id`
     * (Relay owns revision increment; client adopts it from Relay's response).
     */
    internal fun submitLiveRevision(addition: String): Boolean {
        val clean = addition.trim()
        if (clean.isEmpty() || !acceptingRevision || !PlanPrivacy.validGoal(clean)) return false
        if (!pendingLiveRevision.compareAndSet(null, clean)) return false
        waitGate.wake("amend")
        return true
    }

    companion object {
        internal enum class WaitOrigin {
            MODEL_PAGE_LOAD,
            ANTI_BAN_CLICK_INTERVAL,
            ANTI_BAN_HUMAN_READ,
            ANTI_BAN_COOLDOWN,
            PLATFORM_LIMIT,
            USER_REQUESTED,
        }

        internal fun describeWait(origin: WaitOrigin, waitMs: Long, customNotice: String = ""): String {
            val secs = ((waitMs + 500L) / 1_000L).coerceAtLeast(1L)
            return when (origin) {
                WaitOrigin.MODEL_PAGE_LOAD -> "页面加载中，等待 $secs 秒后重新查看…"
                WaitOrigin.ANTI_BAN_CLICK_INTERVAL -> "防封节奏：拟人点击间隔（$secs 秒）…"
                WaitOrigin.ANTI_BAN_HUMAN_READ -> "防封节奏：模拟阅读停留（$secs 秒）…"
                WaitOrigin.ANTI_BAN_COOLDOWN -> customNotice.ifBlank { "防封节奏：模拟操作休息（$secs 秒）…" }
                WaitOrigin.PLATFORM_LIMIT -> customNotice.ifBlank { "平台频率保护：暂停等待 $secs 秒…" }
                WaitOrigin.USER_REQUESTED -> "按你的要求等待 $secs 秒…"
            }
        }

        /**
         * Immediately interruptible wait gate so amend / pause / stop / display-switch wake any
         * active wait in < 100ms instead of blocking until a long timer expires.
         */
        internal class InterruptibleWaitGate {
            private val active = java.util.concurrent.atomic.AtomicReference<kotlinx.coroutines.CompletableDeferred<String>?>(null)
            private val pendingWake = java.util.concurrent.atomic.AtomicReference<String?>(null)

            fun wake(reason: String) {
                val waiter = active.getAndSet(null)
                if (waiter != null && waiter.complete(reason)) {
                    pendingWake.set(null)
                } else {
                    pendingWake.set(reason)
                }
            }

            fun clearPendingWake() {
                pendingWake.set(null)
            }

            suspend fun awaitMs(durationMs: Long): String? {
                if (durationMs <= 0L) return pendingWake.getAndSet(null)
                pendingWake.getAndSet(null)?.let { return it }
                val deferred = kotlinx.coroutines.CompletableDeferred<String>()
                active.getAndSet(deferred)?.cancel()
                // Double-check for a wake that raced right before active.getAndSet.
                pendingWake.getAndSet(null)?.let { raced ->
                    active.compareAndSet(deferred, null)
                    deferred.complete(raced)
                    return raced
                }
                return try {
                    withTimeoutOrNull(durationMs) { deferred.await() }
                } finally {
                    active.compareAndSet(deferred, null)
                }
            }
        }
        internal val TRANSIENT_SCREEN_REASONS = setOf(
            "SCREEN_CHANGED", "STALE_FRAME", "UNSTABLE_SCREEN", "EXPIRED_FRAME", "DISPLAY_SWITCHED",
        )
        internal const val MAX_TRANSIENT_SCREEN_RETRIES = 6

        internal enum class GestureOutcomeState {
            NOT_ISSUED,
            DISPATCHED_NO_EFFECT,
            DISPATCHED_UNCONFIRMED,
            PAGE_CHANGED,
            VERIFIED,
            UNKNOWN,
        }

        internal data class GestureReceiptDecision(
            val state: GestureOutcomeState,
            val wireResult: String,
            val wireReason: String,
            val keepIssuedLock: Boolean,
        )

        /**
         * Six-state local gesture outcome classifier mapped strictly onto canonical wire tuples
         * accepted by BOTH old and new Relay whitelists (zero unknown JSON fields / reason codes).
         * Never treats OS touch acknowledgement (`acknowledged=true`) alone as `APPLIED` when the
         * screen did not actually change.
         */
        internal fun classifyGestureOutcome(
            acknowledged: Boolean,
            frameChanged: Boolean,
            isWriteEffect: Boolean,
            reversibleToggle: Boolean,
        ): GestureReceiptDecision = when {
            frameChanged -> GestureReceiptDecision(
                state = GestureOutcomeState.PAGE_CHANGED,
                wireResult = "APPLIED",
                wireReason = "",
                keepIssuedLock = false,
            )
            !acknowledged -> GestureReceiptDecision(
                state = GestureOutcomeState.NOT_ISSUED,
                wireResult = "NO_CHANGE",
                wireReason = "NOT_ISSUED",
                keepIssuedLock = false,
            )
            isWriteEffect && !reversibleToggle -> GestureReceiptDecision(
                state = GestureOutcomeState.DISPATCHED_UNCONFIRMED,
                wireResult = "UNKNOWN",
                wireReason = "EFFECT_NOT_OBSERVED",
                keepIssuedLock = true,
            )
            else -> GestureReceiptDecision(
                state = GestureOutcomeState.DISPATCHED_NO_EFFECT,
                wireResult = "NO_CHANGE",
                wireReason = "NO_EFFECT",
                keepIssuedLock = false,
            )
        }

        /**
         * Determines whether the screen genuinely changed between [before] and [after] on either
         * Main Display (0) or VirtualDisplay (> 0). Never mistakes a monotonic `shell:*:gen`
         * stamp increment for a real visual change.
         */
        internal fun didScreenActuallyChange(before: PlanFrame, after: PlanFrame): Boolean {
            if (after.obscured) return false
            if (before.boundDisplay != after.boundDisplay ||
                before.pkg != after.pkg ||
                before.window != after.window
            ) {
                return true
            }
            if (before.items.isNotEmpty() || after.items.isNotEmpty()) {
                if (before.items != after.items) return true
                val shellStamp = before.stamp.startsWith("shell:") || after.stamp.startsWith("shell:")
                if (!shellStamp && before.stamp != after.stamp) return true
            }
            val d1 = before.localTitleDigest?.takeIf { it.isNotBlank() }
            val d2 = after.localTitleDigest?.takeIf { it.isNotBlank() }
            if (d1 != null && d2 != null) {
                if (d1.startsWith("dhash:") && d2.startsWith("dhash:")) {
                    return ShellPureVisionScreen.hammingDistanceDHash64(d1, d2) > 3
                }
                return d1 != d2
            }
            return false
        }

        private val SYSTEM_OVERLAY_PACKAGES = setOf(
            "android",
            "com.android.systemui",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.lbe.security.miui",
        )

        /**
         * Determines whether Mika should automatically move the active target app into the
         * VirtualDisplay when the user leaves the target app on Display 0 to use their phone.
         */
        internal fun shouldAutoHandoffToSecondary(
            secondaryRunning: Boolean,
            userPrefersMain: Boolean,
            secondaryEnabled: Boolean,
            step: Int,
            hasCheckpoint: Boolean,
            lastTargetPkg: String?,
            foregroundPkg: String,
            mikaPkg: String,
            knownTargetPkgs: Set<String>,
        ): Boolean {
            if (secondaryRunning || userPrefersMain || !secondaryEnabled) return false
            if (step <= 1 || !hasCheckpoint || lastTargetPkg.isNullOrBlank()) return false
            if (foregroundPkg.isBlank() || foregroundPkg == mikaPkg || foregroundPkg == lastTargetPkg) return false
            if (foregroundPkg in knownTargetPkgs || foregroundPkg in SYSTEM_OVERLAY_PACKAGES) return false
            return true
        }

        /**
         * Returns the previous completed raw protocol action type (never UI timeline labels)
         * strictly when its native receipt succeeded (APPLIED/VERIFIED).
         */
        internal fun previousRawActionForDelivery(lastRawAction: String, lastResult: String): String =
            if (lastResult in setOf("APPLIED", "VERIFIED")) lastRawAction else ""

        /**
         * Canonicalizes a visual content digest against already-delivered screens in this task.
         * When the current screen's cropped 64-bit dHash is within [DHASH_SAME_SCREEN_THRESHOLD]
         * Hamming bits of a previously delivered screen, returns that prior digest so both
         * in-memory [effects] and durable [PlanJournal] compute the exact same dedup key.
         */
        internal fun canonicalVisualDigest(
            currentDigest: String?,
            priorDigests: Collection<String>,
        ): String? {
            val raw = currentDigest?.takeIf { it.isNotBlank() } ?: return null
            if (raw in priorDigests) return raw
            if (raw.startsWith("dhash:")) {
                val match = priorDigests.firstOrNull { prev ->
                    ShellPureVisionScreen.hammingDistanceDHash64(raw, prev) <=
                        ShellPureVisionScreen.DHASH_SAME_SCREEN_THRESHOLD
                }
                if (match != null) return match
            }
            return raw
        }

        /**
         * Computes a per-page context digest for [PlanJournal] effect deduplication.
         * In Accessibility mode it binds to visible labels + local title digest;
         * in Zero-Accessibility pure-vision mode (`items` empty) it binds to the
         * cropped perceptual dHash (`localTitleDigest`), falling back strictly to
         * `"window:${frame.window}"` (never monotonic `frame.stamp` / generation)
         * so slightly scrolled or clock-ticked frames of the same job dedup reliably.
         */
        internal fun pageContextDigest(
            frame: PlanFrame,
            priorVisualDigests: Collection<String> = emptyList(),
        ): String {
            val labels = frame.items.asSequence()
                .filter { !it.editable && it.text.isNotBlank() }
                .map { it.text.trim().take(48) }
                .take(8)
                .joinToString("|")
            val titleOrVisual = canonicalVisualDigest(frame.localTitleDigest, priorVisualDigests)
                ?: if (labels.isEmpty()) "window:${frame.window}" else ""
            return planHash("${frame.pkg}|$titleOrVisual|$labels".toByteArray())
        }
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

    /**
     * Dynamically toggles the active task between the physical main display (Display 0 — never
     * Mika's MainActivity) and the VirtualDisplay (`displayId > 0`) without pausing the task.
     */
    internal suspend fun toggleDisplay(): String {
        waitGate.wake("toggle_display")
        return if (secondary.running) {
            if (secondary.switchToMainDisplay()) {
                progress("已切到主屏继续运行")
                "MAIN"
            } else {
                progress("切到主屏未成功，保持当前屏幕")
                "FAILED"
            }
        } else {
            val target = lastTargetApp
                ?: apps.firstOrNull { it.pkg != app.packageName }
                ?: return "NO_TARGET".also { progress("目标应用尚未打开，暂无法切到副屏") }
            if (secondary.switchToSecondary(target)) {
                progress("已切到副屏运行，主屏可自由使用")
                "SECONDARY"
            } else {
                progress("副屏切换未就绪（请确认内置 Shell 通道在线），继续在主屏运行")
                "FAILED"
            }
        }
    }

    private fun running() = valid() && SystemClock.elapsedRealtime() < expires
    private fun requireCurrent() = planRequire(running(), "SESSION_CHANGED", "任务已停止或已过期。")
    /** Recovery exists only inside the post-observation of one acknowledged non-write.
     * Never infer a display from a missing frame or consume a stale preflight after a pause. */
    private suspend fun backPastProtected(
        prior: PlanFrame, origin: ProtectedBack.Focus, detour: ProtectedBack.Focus, target: PlanApp,
        excluded: String, deadline: Long, boundRevision: Int, boundStep: Int,
    ): PlanFrame? {
        val svc = source ?: return null
        val sec = secondary ?: return null
        fun valid() = running() && svc === ScreenAccessibility.instance.value &&
            !app.appAccess.sensitiveUi && !app.phone.smsLogin.privateLoginActive &&
            !issued && !touched && revision == boundRevision &&
            step == boundStep && pendingStep == step && recovery.note.isEmpty() && proof.isEmpty() &&
            sec.displayId == origin.display && SystemClock.elapsedRealtime() < deadline
        fun focus() = sec.backFocus(target, origin.display)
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
                            svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    },
                    secondary = { display, window ->
                        sec.back(window, display) { valid() && focus() == detour }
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
    private var latestModelThought = ""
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
            latestModelThought = publicText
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
            // Cloud VLM always addresses the active captured viewport as logical display 0;
            // device-side dispatch binds execution strictly to frame.boundDisplay (VD or main).
            putPlanPerception(jpeg, 0.takeIf { frame.region != null })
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
            if (frame != null && resumeHeld) {
                put("resume_held", true)
                if (pendingUserDemos.isEmpty()) {
                    pendingUserDemos = UserDemoRecorder.consume(taskId)
                }
                if (pendingUserDemos.isNotEmpty()) {
                    put("user_demo_steps", UserDemoRecorder.toJsonArray(pendingUserDemos))
                }
            }
        }
        if (index == 1 && frame != null) {
            val catalog = PlanApplications.catalog(app, appCatalogLimit)
            if (catalog.isNotEmpty()) {
                put("installed_apps", JsonArray(catalog.map { (pkg, label) ->
                    buildJsonObject {
                        put("package_name", pkg)
                        put("label", label)
                    }
                }))
            }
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
        if (frame != null && pendingAntiBanCooldownMs > 0L) {
            put("anti_ban_cooldown_ms", pendingAntiBanCooldownMs.coerceIn(1_000L, 600_000L))
        }
    }

    /** The only replay permitted here is the explicit pre-reservation
     * OCR_NEEDED response. It binds the same step, frame id and receipt; a
     * lost response still goes through the checkpoint protocol, never replay. */
    private suspend fun plan(live: CloudApi, source: PlanFrame, index: Int): PlannedStep {
        // Vision-first architecture: whenever gateway vision is available and we are inside a
        // target app (not Mika dashboard) on a non-S1/S2 page, attach the live L2 screenshot
        // on EVERY step alongside native controls so the VLM sees the full UI natively.
        val force = preferL2Vision && visionAvailable && source.pkg != app.packageName && source.visualEligible
        if (app.packageName.endsWith(".dev")) {
            val native = source.nativeSource ?: source
            val trigger = when {
                proof.isNotEmpty() -> "PROOF"
                !native.visualEligible -> "L1_GATE"
                force -> "VISION_DEFAULT"
                source.region != null -> "REFRESH"
                noChange == "NO_EFFECT" -> "NO_EFFECT"
                else -> "L1_READY"
            }
            devPerception?.route(index, trigger, native.visualGate, native.items.size, waitingOnPage)
            DevTraceLog.init(app)
            DevTraceLog.i("MikaPerception", "task_id=$taskId step=$index route=$trigger gate=${native.visualGate.name}" +
                " visionAvail=$visionAvailable force=$force controls=" + native.items.size + " waits=" + waitingOnPage)
        }
        val revisionAtRead = revision
        val observation = if (proof.isNotEmpty()) V33Observation(source)
            else screen.observe(source, force, visionAvailable, refreshAllowed = {
                running() && !issued && revision == revisionAtRead && step == index &&
                    recovery.note.isEmpty() && proof.isEmpty()
            })
        observation.use {
            val captured = it.frame
            val image = proof.isEmpty() && visionAvailable && it.hasImage
            var frame = if (image) captured else V33PlanProjection.textOnly(captured)
            requireCurrent()
            currentCoroutineContext().ensureActive()
            if (frame.region != null && proof.isEmpty() && image) {
                lastVisual = frame
            }
            devPerception?.level(when {
                frame.region == null -> V33DevPerception.Level.L1
                image -> V33DevPerception.Level.L2
                else -> V33DevPerception.Level.L3
            })
            if (app.packageName.endsWith(".dev")) DevTraceLog.i("MikaPerception",
                "task_id=$taskId step=$index level=" + (when {
                    frame.region == null -> "L1"
                    image -> "L2"
                    else -> "L3"
                }) + " boxes=" + frame.items.size + " image=" + image + " pkg=" + frame.pkg)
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
                devPerception?.level(V33DevPerception.Level.DOWNGRADE_L3)
                if (app.packageName.endsWith(".dev")) Log.i("MikaPerception",
                    "task_id=$taskId step=$index level=L1 downgrade=OCR_NEEDED")
                frame = source.nativeSource ?: source
                submit(null)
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
        screen = createScreen()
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
                    pendingLiveRevision.getAndSet(null)?.let { liveNote ->
                        if (acceptingRevision && PlanPrivacy.validGoal(liveNote)) {
                            recovery.enqueue(liveNote)
                            goal += DISPLAY_AMENDMENT + liveNote
                            progress("已收到补充，正在切换到新方向…")
                        }
                    }
                    expandForNote()
                    val sourceFrame = frame ?: screen.stable()
                    if (sourceFrame.pkg.isNotBlank() && sourceFrame.pkg != app.packageName) {
                        apps.firstOrNull { it.pkg == sourceFrame.pkg }?.let { lastTargetApp = it }
                    }
                    val handoffTarget = lastTargetApp
                    if (handoffTarget != null && shouldAutoHandoffToSecondary(
                            secondaryRunning = secondary.running,
                            userPrefersMain = secondary.userPrefersMain,
                            secondaryEnabled = IslandPreferences.secondary(app),
                            step = step,
                            hasCheckpoint = recovery.checkpoint.isNotEmpty(),
                            lastTargetPkg = handoffTarget.pkg,
                            foregroundPkg = sourceFrame.pkg,
                            mikaPkg = app.packageName,
                            knownTargetPkgs = apps.mapTo(mutableSetOf()) { it.pkg },
                        )
                    ) {
                        if (secondary.switchToSecondary(handoffTarget)) {
                            frame = null
                            progress("检测到你正在使用主屏，已自动切到副屏继续运行")
                            delay(350L)
                            continue
                        }
                    }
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
                    latestModelThought = ""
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
                    DevTraceLog.i("MikaPlanV2", "task_id=$taskId step=$index proposed=${action.type}" +
                        " ref=${action.targetRef} xy=${action.x},${action.y} dir=${action.direction}" +
                        " visAvail=${response["vision_available"]}")
                    if ("vision_available" in response) {
                        visionAvailable = response["vision_available"] == JsonPrimitive(true)
                    }
                    action.runtimeConfig?.let { cfg ->
                        cfg.optInt("max_local_retries")?.let { recovery.maxRetries = it }
                        if ("prefer_l2_vision" in cfg) {
                            preferL2Vision = cfg["prefer_l2_vision"] == JsonPrimitive(true)
                        }
                        cfg.optInt("app_catalog_limit")?.let { appCatalogLimit = it.coerceIn(10, 100) }
                        if ("demo_capture_enabled" in cfg) {
                            UserDemoRecorder.setEnabled(cfg["demo_capture_enabled"] == JsonPrimitive(true))
                        }
                        (cfg["anti_ban_profile"] as? JsonObject)?.let { ab ->
                            antiBan.applyServerProfile(ab)
                        }
                        (cfg["perception_profile"] as? JsonObject)?.let { perc ->
                            if ("prefer_shell_touch" in perc) {
                                V33PlanGesture.setPreferShellTouch(perc["prefer_shell_touch"] == JsonPrimitive(true))
                            }
                            if ("prefer_shell_capture" in perc) {
                                AntiBanController.setPreferShellCapture(perc["prefer_shell_capture"] == JsonPrimitive(true))
                            }
                        }
                        if (index == 1) {
                            DevTraceLog.i(
                                "MikaPlanV2",
                                "runtime_config_applied task_id=$taskId ver=${cfg.optInt("config_version")}" +
                                    " hasAntiBan=${cfg["anti_ban_profile"] is JsonObject}" +
                                    " shellTouch=${V33PlanGesture.preferShellTouch}" +
                                    " shellCapture=${AntiBanController.preferShellCapture}" +
                                    " engine=${if (source == null) "shell_pure_vision" else "hybrid"}",
                            )
                        }
                    }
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
                        progress("新目标已生效（v$revision）")
                    } else traceCheckpoint("BOUND")
                    resumeHeld = false
                    pendingUserDemos = emptyList()
                    UserDemoRecorder.stop(taskId)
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
                    currentStepAntiBanWait = action.type == "wait" && pendingAntiBanCooldownMs > 0L
                    if (action.type == "wait" && (action.durationMs ?: 0) >= 1_000) {
                        pendingAntiBanCooldownMs = 0L
                    }
                    val deadline = minOf(received + 60_000L, expires)
                    val target = observed.items.firstOrNull { it.ref == action.targetRef }
                    try {
                        noChange = ""
                        uncertainReason = ""
                        stage = "GUARD"
                        frame = apply(live, observed, action, deadline)
                        val isAntiBanCooldownWait = action.type == "wait" && currentStepAntiBanWait
                        waitingOnPage = if (action.type in setOf("wait", "observe") && !isAntiBanCooldownWait &&
                            frame.sameObservationSurface(observed)) minOf(2, waitingOnPage + 1) else 0
                        val receiptResult = when {
                            proof.isNotBlank() -> "VERIFIED"
                            uncertainReason.isNotEmpty() -> "UNKNOWN"
                            noChange.isNotEmpty() -> "NO_CHANGE"
                            else -> "APPLIED"
                        }
                        val receiptReason = if (uncertainReason.isNotEmpty()) uncertainReason else noChange
                        pendingReceipt = PlanReceipt(action.id, receiptResult, receiptReason, target?.resource.orEmpty())
                        if (receiptResult in setOf("APPLIED", "VERIFIED")) {
                            lastCompletedRawAction = action.type
                            lastCompletedResult = receiptResult
                        } else {
                            lastCompletedRawAction = ""
                            lastCompletedResult = receiptResult
                        }
                        if (action.inBurst) Log.i("MikaBurst", "step=" + index + " action=" + action.type +
                            " result=" + pendingReceipt?.result + " revision=" + revision)
                        pendingReceipt?.let { presentReceipt(it.result, it.reason) }
                        recovery.progressed()
                        consecutiveTransientErrors = 0
                        step++
                    } catch (e: PlanHalt) {
                        lastCompletedRawAction = ""
                        lastCompletedResult = "NO_CHANGE"
                        if (!issued && (!touched || e.reason == "DISPLAY_SWITCHED") && e.reason in TRANSIENT_SCREEN_REASONS) {
                            consecutiveTransientErrors++
                            Log.i("MikaPlanV2", "task_id=$taskId step=$step action=$tool transient_replan=${e.reason} count=$consecutiveTransientErrors")
                            if (consecutiveTransientErrors <= MAX_TRANSIENT_SCREEN_RETRIES) {
                                val r = PlanReceipt(action.id, "NO_CHANGE", if (called) "NO_EFFECT" else "NOT_ISSUED", target?.resource.orEmpty())
                                pendingReceipt = r
                                presentReceipt(r.result, r.reason)
                                frame = null
                                step++
                                progress(if (e.reason == "DISPLAY_SWITCHED") "已切换屏幕，正在新屏幕继续规划…" else "页面刚刚变化，正在重新识屏规划…")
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
                    if (e.reason in TRANSIENT_SCREEN_REASONS && !issued && (!touched || e.reason == "DISPLAY_SWITCHED")) {
                        consecutiveTransientErrors++
                        Log.i("MikaPlanV2", "task_id=$taskId step=$step outer_transient_replan=${e.reason} count=$consecutiveTransientErrors")
                        if (consecutiveTransientErrors <= MAX_TRANSIENT_SCREEN_RETRIES) {
                            frame = null
                            progress(if (e.reason == "DISPLAY_SWITCHED") "已切换屏幕，正在新屏幕重新识屏…" else "页面正在刷新，重新获取当前画面…")
                            delay(320L)
                            continue
                        }
                        return status("PAUSED_FOR_HUMAN", "页面持续变动未能稳定，请确认当前界面后点击继续。")
                    }
                    if (e.verdict == "HELD") {
                        UserDemoRecorder.start(taskId)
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
                    e.status == 422 -> "云端动作与当前页面或应用清单不匹配（${e.code.ifBlank { "422" }}），已停止。"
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
                val prompt = a.humanPrompt.ifBlank {
                    "已尝试$tried，仍在相同页面往返。请补充方向，或操作 1~2 步后点继续。"
                }
                throw PlanHalt("NO_PROGRESS", prompt, "HELD")
            }
            if (a.reason in setOf("STALL_NEED_HUMAN", "NEED_HUMAN", "EXPLORE_BUDGET_EXHAUSTED",
                    "LOW_CONFIDENCE_NEED_HUMAN", "EXPLORE_WRITE_GUARD")) {
                val prompt = a.humanPrompt.ifBlank {
                    when (a.reason) {
                        "EXPLORE_BUDGET_EXHAUSTED" -> "已在陌生界面安全探索多步，请文字提示或示范 1~2 步后点继续。"
                        "EXPLORE_WRITE_GUARD" -> "探索模式遇到可能涉及写入/发送/删除的操作，请确认或接管后点继续。"
                        else -> "当前步骤受阻，请文字提示或操作 1~2 步后点继续。"
                    }
                }
                throw PlanHalt(a.reason, prompt, "HELD")
            }
            val why = a.humanPrompt.ifBlank {
                when (a.reason) {
                    "MISSING_CAPABILITY" -> "当前手机无法提供所需操作能力。"
                    "EVIDENCE_MISSING" -> "没有足够的页面证据核实结果。"
                    "USER_INPUT_NEEDED", "GOAL_AMBIGUOUS" -> "请明确目标应用、操作对象及要达到的结果。"
                    else -> "没有找到可安全完成目标的路径。"
                }
            }
            throw PlanHalt("NO_PATH", why, if (a.reason in setOf("USER_INPUT_NEEDED", "GOAL_AMBIGUOUS")) "HELD" else "FAILED")
        }
        if (a.type == "finish") {
            stage = "FINAL_EVIDENCE"
            progress("正在确认最终页面结果")
            val item = a.targetRef.takeIf { it.isNotBlank() }?.let { ref -> frame.items.firstOrNull { it.ref == ref } }
            val second = screen.stable(repeatFrame = false)
            val fresh = a.targetRef.takeIf { it.isNotBlank() }?.let { ref ->
                second.items.firstOrNull { it.ref == ref } ?: item
            }
            val finishText = a.text.ifBlank { timeline.lastOrNull()?.thoughtSummary.orEmpty() }
                .replace(Regex("[\\r\\n\\t]+"), " ").trim().take(300)
            val evidenceOk = if (fresh != null) {
                !fresh.editable && (fresh.text.isNotBlank() || fresh.checked != null)
            } else {
                frame.region != null && finishText.isNotBlank()
            }
            planRequire(landed && evidenceOk &&
                PlanPrivacy.safeLabel(finishText) &&
                SystemClock.elapsedRealtime() < deadline, "EVIDENCE_MISSING",
                "当前页面没有可复核的最终结果，未标记完成。")
            proof = finishText
            return second
        }
        if (a.type == "wait" || a.type == "observe") {
            stage = "OBSERVE"
            val waitMs = if (a.type == "wait") {
                (a.durationMs?.toLong() ?: 850L).coerceIn(250L, 600_000L)
            } else {
                220L
            }
            if (a.type == "wait") {
                val origin = if (currentStepAntiBanWait) pendingAntiBanOrigin else WaitOrigin.MODEL_PAGE_LOAD
                val custom = if (currentStepAntiBanWait) pendingAntiBanNotice else ""
                pendingAntiBanNotice = ""
                progress(describeWait(origin, waitMs, custom))
            } else {
                progress("正在重新观察当前页面")
            }
            val woke = waitGate.awaitMs(waitMs)
            currentCoroutineContext().ensureActive()
            if (woke == "amend" || woke == "toggle_display") {
                DevTraceLog.i("MikaPlanV2", "wait_interrupted task_id=$taskId step=$step reason=$woke")
            }
            return screen.stable()
        }
        val target = a.targetRef.takeIf { it.isNotEmpty() }?.let { ref ->
            frame.items.firstOrNull { it.ref == ref }
        }
        // P0-1 fix: for pure-vision coordinate gestures (target == null), reverse-lookup
        // the enclosing control box at (x, y) so S1/S2/S3 & write-reconciliation are NEVER bypassed.
        val resolvedTarget = target ?: PlanPrivacy.hitControlAt(frame.items, a.x, a.y)
        AntiBanController.detectRiskControl(frame.items)?.let { hit ->
            throw PlanHalt("STOP_PRIVATE_SURFACE", "检测到平台风控或人机验证（$hit），已自动暂停交由你处理。", "HELD")
        }
        val isEffect = when (a.type) {
            "open_app" -> {
                var entry = apps.singleOrNull { it.pkg == a.packageName }
                if (entry == null) {
                    val dynamic = PlanApplications.bindDynamic(app, a.packageName)
                    if (dynamic != null) {
                        apps = (apps + dynamic).distinctBy { it.pkg }
                        screen = createScreen()
                        entry = dynamic
                    }
                }
                if (entry != null && !SafetyPreferences.current().allowS3 &&
                    (PlanPrivacy.prohibits(goal, entry.label) || PlanPrivacy.prohibits(goal, entry.pkg)))
                    throw PlanHalt("USER_PROHIBITION", "已阻止打开你明确禁止的应用。", "HELD")
                if (entry == null || a.packageName == frame.pkg) {
                    noChange = "NOT_ISSUED"
                    return screen.stable(repeatFrame = false)
                }
                false
            }
            "tap", "double_tap", "long_press", "swipe", "drag", "multi_touch", "input_text", "scroll" -> {
                if (a.type == "input_text" && target == null && (a.x == null || a.y == null)) {
                    noChange = "NOT_ISSUED"
                    return screen.stable(repeatFrame = false)
                }
                if (resolvedTarget != null) {
                    val effect = PlanPrivacy.guardVisual(goal, resolvedTarget, a.type, if (a.type == "input_text") a.text else null)
                    effect && !(a.type in setOf("tap", "double_tap") && PlanPrivacy.navigationTap(resolvedTarget))
                } else {
                    false
                }
            }
            "back", "home" -> {
                if (frame.pkg == app.packageName) {
                    noChange = "NOT_ISSUED"
                    return screen.stable(repeatFrame = false)
                }
                false
            }
            else -> {
                noChange = "NOT_ISSUED"
                return screen.stable(repeatFrame = false)
            }
        }
        val reversibleToggle = a.type == "tap" && resolvedTarget?.reversibleControl == true
        val effectKey = if (isEffect && !reversibleToggle && resolvedTarget != null) {
            val item = resolvedTarget
            // Scope per-page content digest so repeated actions (e.g. "立即沟通") on DIFFERENT jobs
            // succeed while duplicate clicks on the SAME job page are still strictly blocked.
            val pageCtx = pageContextDigest(frame, deliveredVisualDigests)
            val parts = listOf(PlanApplications.folded(goal), frame.pkg, pageCtx, a.type, item.resource,
                item.role, if (item.editable) item.path else item.text, item.checked, a.text)
            planHash(parts.joinToString("") { it.toString().let { part -> "${part.length}:$part" } }.toByteArray())
        } else null
        val antiBanOn = SafetyPreferences.current().antiBanEnabled
        val prevActionType = previousRawActionForDelivery(lastCompletedRawAction, lastCompletedResult)
        val visualDelivery = if (a.type == "tap") {
            if (target != null) {
                val hit = AntiBanController.isDeliveryControl(target.text)
                VisualDeliveryMatch(hit, if (hit) target.text else "", if (hit) "target_ref" else "none")
            } else {
                AntiBanController.matchDeliveryByPointOrThought(
                    items = frame.items,
                    normX = a.x,
                    normY = a.y,
                    thoughtSummary = latestModelThought,
                    pkg = frame.pkg,
                    previousAction = prevActionType,
                )
            }
        } else {
            VisualDeliveryMatch(false)
        }
        val effectiveEffectKey = if (effectKey != null) {
            effectKey
        } else if (visualDelivery.isDelivery) {
            val pageCtx = pageContextDigest(frame, deliveredVisualDigests)
            val parts = listOf(PlanApplications.folded(goal), frame.pkg, pageCtx, "visual_delivery", visualDelivery.matchedLabel)
            planHash(parts.joinToString("") { part -> "${part.length}:$part" }.toByteArray())
        } else null
        if (app.packageName.endsWith(".dev")) {
            DevTraceLog.i(
                "MikaPlanV2",
                "antiban_check task_id=$taskId step=$step action=${a.type} hasTarget=${target != null} xy=${a.x},${a.y}" +
                    " delivery=${visualDelivery.isDelivery} source=${visualDelivery.source} label=${visualDelivery.matchedLabel.take(24)} antiBan=$antiBanOn",
            )
        }
        val deliveryWait = if (visualDelivery.isDelivery) {
            antiBan.preActionDelayMs(antiBanOn, a.type, visualDelivery.matchedLabel.ifBlank { "立即沟通" })
        } else 0L
        val skipBackWait = if (!visualDelivery.isDelivery && a.type == "back") {
            antiBan.skipDetailDwellMs(antiBanOn, frame.pkg)
        } else 0L
        val browsePaceWait = if (!visualDelivery.isDelivery && skipBackWait == 0L &&
            a.type in setOf("tap", "double_tap", "long_press", "swipe", "scroll", "drag", "back")) {
            antiBan.browsePaceDelayMs(antiBanOn)
        } else 0L
        // Never stack simulated waits: pick the single applicable target interval and subtract
        // elapsed time since the previous action (AI inference + screenshot + network latency).
        val (targetWaitMs, waitOrigin) = when {
            deliveryWait > 0L -> deliveryWait to WaitOrigin.ANTI_BAN_HUMAN_READ
            skipBackWait > 0L -> skipBackWait to WaitOrigin.ANTI_BAN_HUMAN_READ
            else -> browsePaceWait to WaitOrigin.ANTI_BAN_CLICK_INTERVAL
        }
        val elapsedSincePrev = if (lastIndependentActionDoneMs > 0L) {
            (SystemClock.elapsedRealtime() - lastIndependentActionDoneMs).coerceAtLeast(0L)
        } else 0L
        val remainingTargetWait = AntiBanController.computeRemainingWaitMs(targetWaitMs, elapsedSincePrev)
        val preWait = remainingTargetWait.coerceAtMost((deadline - SystemClock.elapsedRealtime() - 4_500L).coerceAtLeast(0L))
        if (preWait > 0L) {
            progress(describeWait(waitOrigin, preWait))
            if (app.packageName.endsWith(".dev")) {
                DevTraceLog.i("MikaPlanV2", "antiban_pace task_id=$taskId step=$step action=${a.type} targetMs=$targetWaitMs elapsedMs=$elapsedSincePrev waitMs=$preWait origin=$waitOrigin")
            }
            val woke = waitGate.awaitMs(preWait)
            currentCoroutineContext().ensureActive()
            if (woke == "amend") {
                noChange = "NOT_ISSUED"
                return screen.stable(repeatFrame = false)
            }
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
                secondary?.backFocus(it, frame.boundDisplay)?.takeIf { focus ->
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
                    if (effectiveEffectKey != null) {
                        planRequire(effects.add(effectiveEffectKey), "DUPLICATE_EFFECT", "这项操作已执行，未重复提交。")
                        journal.reserve(scope, taskId, effectiveEffectKey)
                        reserved = true
                    }
                }, handoff = {
                    requireCurrent()
                    planRequire(!a.inBurst || experienceActive(), "STALE_FRAME", "已关闭经验复用，重新识别当前页面。")
                    if (origin != null && (handed || origin?.generation != ScreenAccessibility.windowGeneration())) origin = null
                    if (effectiveEffectKey != null) {
                        issued = true
                        touched = true
                        if (visualDelivery.isDelivery) {
                            frame.localTitleDigest?.takeIf { it.isNotBlank() }?.let { d ->
                                if (d !in deliveredVisualDigests) deliveredVisualDigests.add(d)
                            }
                        }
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
                val hardSafety = e.reason in setOf(
                    "STOP_PRIVATE_SURFACE", "PROTECTED_SCREEN", "PROTECTED_TARGET",
                    "FINANCIAL_ACTION", "USER_PROHIBITION", "STALE_TASK", "DUPLICATE_EFFECT",
                )
                if (hardSafety) throw e
                if (handed && e.reason !in setOf("WINDOW_TRANSITION", "SCREEN_CHANGED", "STALE_FRAME", "UNSTABLE_SCREEN")) {
                    // Action was already handed to Android; re-read screen instead of killing task.
                    return screen.stable(repeatFrame = false).also {
                        after = it
                        noChange = if (it.same(frame)) "NO_EFFECT" else ""
                        issued = false
                    }
                }
                // A consumed preflight is NOT a native call. Ask for a new decision using a
                // fresh frame; the stale action id is spent and may never be executed.
                if (e.reason == "WINDOW_TRANSITION") delay(700)
                if (handed) return screen.stable(repeatFrame = false).also {
                    after = it
                    noChange = if (it.same(frame)) "NO_EFFECT" else ""
                    issued = false
                }
                noChange = "NOT_ISSUED"
                stage = "REFRESH_UNISSUED"
                return screen.stable(repeatFrame = false).also { after = it }
            } catch (e: Exception) {
                if (!launching || !handed) {
                    if (app.packageName.endsWith(".dev")) {
                        Log.w("MikaPlanV2", "task_id=$taskId step=$step action=${a.type} route_error=${e.javaClass.simpleName}:${e.message}")
                    }
                    noChange = if (handed) "NO_EFFECT" else "NOT_ISSUED"
                    return screen.stable(repeatFrame = false).also { after = it }
                }
                launchFailure = e.javaClass.simpleName
                false
            } finally {
                if (!handed && reserved && effectiveEffectKey != null) {
                    journal.unreserve(scope, taskId, effectiveEffectKey)
                    effects.remove(effectiveEffectKey)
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
            val observed = if (frame.items.isEmpty() && !launching &&
                a.type in setOf("tap", "double_tap", "long_press", "swipe", "drag", "multi_touch", "scroll")
            ) {
                screen.afterVisual(frame, nativeAfter)
            } else {
                nativeAfter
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
                if (target != null && !matchesField(observed, target)) {
                    if (handed && reserved && effectKey != null) {
                        journal.unreserve(scope, taskId, effectKey)
                        effects.remove(effectKey)
                    }
                    noChange = if (acknowledged) "NO_EFFECT" else "NOT_ISSUED"
                    issued = false
                    return observed
                }
            } else if (!isEffect && (!acknowledged || !didScreenActuallyChange(frame, observed))) {
                noChange = if (acknowledged) "NO_EFFECT" else "NOT_ISSUED"
            }
            if (a.type in setOf("tap", "double_tap", "long_press", "swipe", "drag", "multi_touch", "scroll")) {
                val frameChanged = didScreenActuallyChange(frame, observed)
                val decision = classifyGestureOutcome(
                    acknowledged = acknowledged,
                    frameChanged = frameChanged,
                    isWriteEffect = isEffect,
                    reversibleToggle = reversibleToggle,
                )
                when (decision.wireResult) {
                    "APPLIED" -> {
                        noChange = ""
                        uncertainReason = ""
                    }
                    "UNKNOWN" -> {
                        noChange = ""
                        uncertainReason = decision.wireReason
                    }
                    else -> {
                        noChange = decision.wireReason
                        uncertainReason = ""
                    }
                }
                if (isEffect && (frameChanged || acknowledged)) {
                    touched = true
                    if (frameChanged || !reversibleToggle) {
                        lastWriteSurface = witnessed(frame)
                        changedEffect = frameChanged
                    }
                }
                issued = decision.keepIssuedLock
            } else if (isEffect) {
                lastWriteSurface = witnessed(frame)
                changedEffect = observed.items.any { !it.editable && it.text == a.text &&
                    evidence(it) !in lastWriteSurface.orEmpty() }
                issued = false
            }
            outcome = when {
                uncertainReason.isNotEmpty() -> uncertainReason
                noChange.isNotEmpty() -> noChange
                else -> "APPLIED"
            }
            AntiBanController.detectRiskControl(observed.items)?.let { hit ->
                throw PlanHalt("STOP_PRIVATE_SURFACE", "检测到平台风控或人机验证（$hit），已自动暂停交由你处理。", "HELD")
            }
            lastIndependentActionDoneMs = SystemClock.elapsedRealtime()
            if (visualDelivery.isDelivery && noChange.isEmpty()) {
                val (cooldownMs, notice) = antiBan.onDeliveryCompleted(SafetyPreferences.current().antiBanEnabled)
                if (app.packageName.endsWith(".dev")) {
                    DevTraceLog.i("MikaPlanV2", "antiban_delivery_cooldown task_id=$taskId step=$step source=${visualDelivery.source} cooldownMs=$cooldownMs total=${antiBan.deliveredCount}")
                }
                if (cooldownMs > 0L) {
                    // Decouple delivery receipt settlement from anti-ban cooldown:
                    // settle Step k's APPLIED receipt immediately within strict 75s TTL,
                    // then let Relay issue an explicit non-effect wait(duration_ms) step.
                    pendingAntiBanCooldownMs = cooldownMs.coerceIn(1_000L, 600_000L)
                    pendingAntiBanNotice = notice
                    pendingAntiBanOrigin = if (notice.contains("近 1 小时")) WaitOrigin.PLATFORM_LIMIT else WaitOrigin.ANTI_BAN_COOLDOWN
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
