package com.wangzan101.mika.capsule

import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.view.Gravity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.OverlayPlacement
import com.wangzan101.mika.cap.phone.a11y.OverlayWindow
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.cloud.PlanStatus
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.task.DeviceStateWatcher
import com.wangzan101.mika.task.TaskCenterState
import com.wangzan101.mika.task.TaskService
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.animationsOff
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** Single task-scoped accessibility overlay. Never creates an idle window. */
class CapsuleController(
    private val app: MikaApp,
    internal val tasks: TaskCenterState,
    private val foreground: AppForeground,
) {
    internal val context: Context get() = app
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal var follow: String? = null // System assistant conversation, not an island action.
    private val flags = FeatureFlags.get(app)
    private val plans get() = app.cloud.plans
    private val visible = MutableStateFlow(false)
    val showing = visible.asStateFlow()
    private val detail = MutableStateFlow<String?>(null)
    internal val requestedDetail = detail.asStateFlow()
    internal fun openedDetail(id: String) { detail.compareAndSet(id, null) }
    private val home = MutableStateFlow<String?>(null)
    internal val requestedHome = home.asStateFlow()
    internal fun openedHome(id: String) { home.compareAndSet(id, null) }
    internal fun showIdleHome(): Boolean {
        val service = source ?: return false
        if (service !== allowedService || service !== ScreenAccessibility.instance.value ||
            flags.quitRequested() || app.appAccess.sensitiveUi || app.phone.smsLogin.privateLoginActive ||
            suppressed || captureHidden || plans.busy) return false
        collapse()
        detail.value = null
        home.value = ""
        return runCatching { service.startActivity(TaskService.openAppIntent(app)) }
            .onFailure { openedHome("") }.isSuccess
    }
    private val failed = MutableStateFlow(false)
    internal val attachFailed = failed.asStateFlow()
    private var window: OverlayWindow? = null
    // Actual window measurements, also available to the device diagnostics.
    internal val edgeHidden: Boolean get() = window?.clippedHorizontally == true
    internal val alpha: Float get() = window?.contentAlpha ?: 0f
    private var source: ScreenAccessibility? = null
    private var current by mutableStateOf<PlanStatus?>(null)
    private var geometry by mutableStateOf(IslandGeometry())
    private var summaries by mutableStateOf(true)
    private var expanded by mutableStateOf(false)
    private var editing by mutableStateOf(false)
    private var folded by mutableStateOf(false)
    private var fading by mutableStateOf(false)
    private var openedTask: String? = null
    private var keyboardBounds: Job? = null
    private var keyboardTop: Int? = null
    private var suppressed = false
    private var captureHidden = false
    private var allowedService: ScreenAccessibility? = null
    private var expiry: Job? = null
    private var dismissed: String? = null
    private var observation: Job? = null
    private var drawnTask: String? = null
    private var drawnStep = 0

    // A Dev draw receipt is not a user confirmation or a task result. Never log
    // the sentence, screen, target, or goal. Keep the secure surface unchanged.
    private fun modelSummaryDrawn(plan: PlanStatus) {
        if (!app.packageName.endsWith(".dev") || (drawnTask == plan.taskId && drawnStep == plan.step)) return
        val card = window ?: return
        if (!plan.running || plan.step <= 0 || plan.step != plan.modelSummaryStep ||
            current !== plan || !summaries || editing || captureHidden || suppressed ||
            app.appAccess.sensitiveUi || !card.isAttachedToSystem() || card.contentAlpha <= 0f) return
        drawnTask = plan.taskId
        drawnStep = plan.step
        android.util.Log.i("MikaPlanIsland", "task_id=" + plan.taskId + " step_index=" + plan.step +
            " event=summary_drawn summary_source=model")
    }

    fun start() {
        if (observation != null || !app.cloud.devicePlanner) return
        val screen = DeviceStateWatcher(app) { -1 }
        val availability = combine(
            ScreenAccessibility.instance, flags.capsuleModeChanges(), flags.quitChanges(),
            foreground.visible, screen.locked,
        ) { service, mode, quit, inApp, locked ->
            service?.takeUnless { mode == CapsuleMode.Off || quit || inApp || locked }
        }
        observation = scope.launch {
            combine(availability, plans.progress, app.cloud.state, flags.islandSummaryChanges()) {
                service, status, _, showSummary ->
                Snapshot(service, status?.takeIf { it.scope == app.cloud.consentScope }, showSummary)
            }.collect { snapshot ->
                allowedService = snapshot.service
                summaries = snapshot.summaries
                val before = current
                val next = snapshot.plan
                if (before?.taskId != next?.taskId) {
                    close()
                    dismissed = null
                    openedTask = null
                    folded = false
                    failed.value = false
                }
                if (before?.state != next?.state) folded = false
                // Never keep a focused editor (or a draft) on a changed or protected screen.
                if (next?.state == "STOPPING" ||
                    editing && (next?.paused != true || !next.canResume || next.goalRevision != before?.goalRevision)
                ) collapse()
                current = next
                if (next == null || next.running || next.held || next.state == "STOPPING") {
                    fading = false
                    expiry?.cancel()
                    expiry = null
                } else if (before?.taskId != next.taskId || before?.state != next.state) {
                    collapse()
                    fading = false
                    expiry?.cancel()
                    expiry = scope.launch {
                        delay(5_720)
                        if (current?.taskId != next.taskId) return@launch
                        fading = !animationsOff(app)
                        delay(280)
                        if (current?.taskId == next.taskId) dismiss()
                    }
                }
                render()
            }
        }
        app.registerComponentCallbacks(object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                // Re-read safe bounds once Android has delivered the new metrics.
                position()
                scope.launch { delay(250L); position() }
            }
            @Deprecated("Deprecated in Java")
            override fun onLowMemory() = Unit
        })
    }

    private data class Snapshot(val service: ScreenAccessibility?, val plan: PlanStatus?, val summaries: Boolean)

    private fun render() {
        val plan = current
        val service = allowedService
        if (plan == null || plan.taskId == dismissed || service == null || suppressed ||
            plan.scope != app.cloud.consentScope || app.appAccess.sensitiveUi ||
            ScreenAccessibility.instance.value !== service || flags.quitRequested()) {
            close()
            return
        }
        if (source === service && window?.isOpen == true) return
        close()
        source = service
        if (plan.running && openedTask != plan.taskId) {
            expanded = IslandPreferences.expanded(app)
        }
        position()
        val host = service.overlays()
        val attached = host.open(geometry.placement, onOutside = { if (!editing) collapse() }, secure = true, onInsetsChanged = ::position) {
            val state = current
            if (state != null && state.scope == app.cloud.consentScope) {
                MikaTheme(reduceMotion = animationsOff(app)) {
                    TaskIsland(
                        plan = state, geometry = geometry, summaries = summaries, expanded = expanded,
                        onModelSummaryDrawn = ::modelSummaryDrawn,
                        folded = folded, editing = editing, fading = fading,
                        onExpand = { if (editing || expanded) collapse() else { expanded = true; folded = false } },
                        onFold = { if (state.held) { collapse(); folded = true } else dismiss() },
                        onStop = { collapse(); plans.stop(state.taskId) },
                        onPause = { collapse(); plans.pause(state.taskId) },
                        onContinue = { collapse(); plans.resume(state.taskId) },
                        onEdit = { openEditor(state) },
                        onSend = { text ->
                            val live = plans.progress.value
                            if (editing && live?.taskId == state.taskId && live.paused &&
                                live.goalRevision == state.goalRevision && live.canResume &&
                                plans.amend(state.taskId, text)) {
                                collapse()
                                true
                            } else false
                        },
                        onMain = { openApp(state, replay = false) },
                        onDetails = { openApp(state, replay = true) },
                    )
                }
            }
        }
        window = attached
        if (attached != null && plan.running) openedTask = plan.taskId
        failed.value = attached == null
        attached?.onBack(::collapse)
        setCaptureHidden(captureHidden)
    }

    private fun openApp(plan: PlanStatus, replay: Boolean) {
        val service = source ?: return
        if (plan.taskId != current?.taskId || plan.scope != app.cloud.consentScope) return
        collapse()
        detail.value = if (replay) plan.taskId else null
        home.value = if (replay) null else plan.taskId
        runCatching { service.startActivity(TaskService.openAppIntent(app)) }.onFailure {
            openedHome(plan.taskId)
            openedDetail(plan.taskId)
        }
    }

    /** Pause first: all transitions and power-lock release stay in the plan controller.
     * Neither a screen takeover nor a stale gesture can focus this overlay's IME. */
    private fun openEditor(plan: PlanStatus) {
        val card = window ?: return
        val host = source?.overlays() ?: return
        if (editing || captureHidden || suppressed || !card.visible || app.appAccess.sensitiveUi) return
        val live = plans.progress.value ?: return
        if (live.taskId != plan.taskId || live.goalRevision != plan.goalRevision ||
            live.scope != app.cloud.consentScope) return
        if (live.running) plans.pause(live.taskId)
        val paused = plans.progress.value ?: return
        if (!paused.paused || !paused.canResume || paused.taskId != plan.taskId ||
            paused.goalRevision != plan.goalRevision || card !== window) return
        editing = true
        expanded = true
        card.setFocusable(true)
        keyboardBounds = scope.launch {
            host.imeTop().collect { top ->
                keyboardTop = top
                position()
            }
        }
    }

    /** Only the visible, secure progress card can request temporary IME focus.
     * No invisible window or privileged input method, and never interrupt the editor. */
    internal suspend fun withPasteIndicator(cleaning: Boolean, block: () -> Boolean): Boolean =
        kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
            val card = window?.takeIf { it.visible } ?: return@withContext false
            if (editing || captureHidden || suppressed || app.appAccess.sensitiveUi ||
                (!cleaning && current?.running != true)) return@withContext false
            card.setFocusable(true)
            try {
                repeat(15) {
                    if (window !== card || editing || !card.visible || (!cleaning && current?.running != true))
                        return@withContext false
                    if (card.focused) return@withContext block()
                    delay(16)
                }
                false
            } finally {
                if (card === window && !editing) card.setFocusable(false)
            }
        }

    private fun position() {
        val service = source ?: return
        val area = service.overlays().area()
        val density = service.resources.displayMetrics.density.coerceAtLeast(1f)
        val center = (area.width + area.insetLeft - area.insetRight) / 2
        val cutout = service.overlays().topCutout(area.insetTop)
        // Keep the two header lanes clear of a center camera. A wide, unknown or off-center
        // notch gets the entire safe top inset instead; avoid the side cutout in landscape.
        val available = ((area.width - area.insetLeft - area.insetRight) / density - 12).coerceAtLeast(1f)
        val gap = cutout?.let { 2 * maxOf(abs(center - it.left), abs(it.right - center)) / density + 12 }
            ?.takeIf { it < 72f && available - it >= 200 && (cutout?.bottom ?: Int.MAX_VALUE) <= 44 * density }
        val top = (if (gap == null) area.insetTop + (3 * density).roundToInt() else (2 * density).roundToInt()) +
            (IslandPreferences.offsetDp(app) * density).roundToInt()
        val bottom = minOf(area.height - area.insetBottom, keyboardTop ?: area.height)
        val updated = IslandGeometry(
            placement = OverlayPlacement(Gravity.TOP or Gravity.CENTER_HORIZONTAL, center - area.width / 2, top),
            available = available, cameraGap = gap?.takeIf { (cutout?.bottom ?: 0) > top } ?: 0f,
            maxHeight = ((bottom - top) / density - 8).coerceAtLeast(72f),
        )
        if (updated == geometry) return
        geometry = updated
        window?.place(updated.placement)
    }

    private fun collapse() {
        editing = false
        expanded = false
        keyboardBounds?.cancel()
        keyboardBounds = null
        if (keyboardTop != null) {
            keyboardTop = null
            position()
        }
        window?.setFocusable(false)
    }

    private fun dismiss() {
        dismissed = current?.taskId
        close()
    }

    private fun close() {
        collapse()
        val owned = window
        window = null
        source = null
        visible.value = false
        owned?.close()
    }

    fun stopNow() = close()
    fun resume() = render()
    fun yieldToTeaching() = close()

    internal fun setCaptureHidden(hidden: Boolean) {
        captureHidden = hidden
        window?.setVisible(!hidden)
        visible.value = window?.visible == true
    }

    internal fun suppressForScopedRead(): () -> Boolean {
        suppressed = true
        val owned = window
        close()
        return { owned?.isAttachedToSystem() != true }
    }

    internal fun restoreAfterScopedRead() {
        suppressed = false
        render()
    }
}

internal data class IslandGeometry(
    val placement: OverlayPlacement = OverlayPlacement(Gravity.TOP or Gravity.CENTER_HORIZONTAL),
    val available: Float = 320f,
    val cameraGap: Float = 0f,
    val maxHeight: Float = 480f,
)
