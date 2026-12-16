package com.wangzan101.mika.capsule

import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.provider.Settings
import android.view.Gravity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.OverlayHost
import com.wangzan101.mika.cap.phone.a11y.OverlayPlacement
import com.wangzan101.mika.cap.phone.a11y.OverlayWindow
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.cloud.PlanStatus
import com.wangzan101.mika.core.device.shell.BuiltinShellStatus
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

/** Single secure overlay. Idle access is opt-in and never captures on its own. */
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
        if (flags.quitRequested() || app.appAccess.sensitiveUi || app.phone.smsLogin.privateLoginActive ||
            suppressed || captureHidden || plans.busy) return false
        // Dashboard's explicit “启动下一件” is already inside Mika. There is
        // deliberately no accessibility window while this Activity is visible.
        if (foreground.visible.value) {
            detail.value = null
            home.value = ""
            return true
        }
        val activeHost = activeOverlayHost ?: return false
        val service = source
        if (service != null && (service !== allowedService || service !== ScreenAccessibility.instance.value)) return false
        if (service == null && activeHost !== appOverlayHost) return false
        collapse()
        detail.value = null
        home.value = ""
        val starter: Context = service ?: app
        return runCatching { starter.startActivity(TaskService.openAppIntent(app)) }
            .onFailure { openedHome("") }.isSuccess
    }
    private val failed = MutableStateFlow(false)
    internal val attachFailed = failed.asStateFlow()
    private var window: OverlayWindow? = null
    private var tools: IslandTools? = null
    private var windowScope: String? = null
    private var resumeAfterQueue = false
    private var watchPreferences: AutoCloseable? = null
    private var fullscreenWatch: Job? = null
    private var watched: ScreenAccessibility? = null
    private var fullscreen = false
    // Actual window measurements, also available to the device diagnostics.
    internal val edgeHidden: Boolean get() = window?.clippedHorizontally == true
    internal val alpha: Float get() = window?.contentAlpha ?: 0f
    private var source: ScreenAccessibility? = null
    private var activeOverlayHost: OverlayHost? = null
    private val appOverlayHost: OverlayHost by lazy { OverlayHost.forApplication(app) }
    private var appOverlayAllowed = false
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
        watchPreferences = IslandPreferences.observe(app) {
            tools?.refreshVoice()
            watchFullscreen()
            position()
            render()
        }
        val screen = DeviceStateWatcher(app) { -1 }
        val shellAliveFlow = app.phone.shellControl.status
        // Control remains visible in the app as well as outside, independent of
        // whether the optional island is enabled or compacted for fullscreen.
        ControlBorder.observe(app, scope, combine(ScreenAccessibility.instance, shellAliveFlow, flags.quitChanges(),
            screen.locked, app.cloud.state) { service, shellStatus, quit, locked, _ ->
            if (quit || locked) null
            else service ?: app.takeIf { shellStatus == BuiltinShellStatus.Running && Settings.canDrawOverlays(app) }
        })
        val availability = combine(
            ScreenAccessibility.instance, shellAliveFlow, flags.capsuleModeChanges(), flags.quitChanges(),
            foreground.visible, screen.locked,
        ) { values ->
            val service = values[0] as ScreenAccessibility?
            val shellStatus = values[1] as BuiltinShellStatus
            val mode = values[2] as CapsuleMode
            val quit = values[3] as Boolean
            val inApp = values[4] as Boolean
            val locked = values[5] as Boolean
            if (mode == CapsuleMode.Off || quit || inApp || locked) Availability(null, false)
            else if (service != null) Availability(service, false)
            else Availability(null, shellStatus == BuiltinShellStatus.Running && Settings.canDrawOverlays(app))
        }
        observation = scope.launch {
            combine(availability, plans.progress, app.cloud.state, flags.islandSummaryChanges()) {
                avail, status, _, showSummary ->
                Snapshot(avail.service, avail.appOverlay, status?.takeIf { it.scope == app.cloud.consentScope }, showSummary)
            }.collect { snapshot ->
                allowedService = snapshot.service
                appOverlayAllowed = snapshot.appOverlay
                summaries = snapshot.summaries
                val before = current
                val next = snapshot.plan
                if (before?.taskId != next?.taskId || before?.goalRevision != next?.goalRevision ||
                    window != null && windowScope != app.cloud.consentScope) {
                    close()
                    dismissed = null
                    openedTask = null
                    folded = false
                    failed.value = false
                }
                if (before?.state != next?.state) folded = false
                // Never keep a focused editor (or a draft) on a changed or protected screen.
                if (next?.state == "STOPPING" ||
                    tools?.let { it.active && !it.validFor(next) } == true ||
                    editing && (next?.paused != true || !next.canResume || next.goalRevision != before?.goalRevision)
                ) collapse()
                current = next
                watchFullscreen()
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
                if (tools?.active == true) collapse()
                // Re-read safe bounds once Android has delivered the new metrics.
                relayout()
                scope.launch { delay(250L); relayout() }
            }
            @Deprecated("Deprecated in Java")
            override fun onLowMemory() = Unit
        })
    }

    private data class Availability(val service: ScreenAccessibility?, val appOverlay: Boolean)
    private data class Snapshot(
        val service: ScreenAccessibility?,
        val appOverlay: Boolean,
        val plan: PlanStatus?,
        val summaries: Boolean,
    )

    private fun watchFullscreen() {
        val service = allowedService?.takeIf {
            (IslandPreferences.alwaysOn(app) || current?.running == true) &&
                IslandPreferences.autoHideFullscreen(app)
        }
        if (watched === service) return
        fullscreenWatch?.cancel()
        fullscreen = false
        watched = service
        if (service == null) return
        fullscreenWatch = scope.launch {
            service.overlays().fullscreenChanges().collect { full ->
                if (watched === service) updateFullscreen(full)
            }
        }
    }

    private fun updateFullscreen(full: Boolean) {
        if (fullscreen == full) return
        fullscreen = full
        // Tighten once when entering immersive content. A deliberate later tap may
        // still expand controls. Never dismiss a takeover, draft, picker or voice edit.
        if (full && current?.running == true && !editing && tools?.active != true) expanded = false
        position()
        render()
    }

    private fun relayout() {
        watched?.let { updateFullscreen(it.overlays().fullscreenNow()) }
        position()
    }

    private fun render() {
        val plan = current?.takeUnless { it.taskId == dismissed }
        val service = allowedService
        val useAppOverlay = service == null && appOverlayAllowed && Settings.canDrawOverlays(app)
        val desiredHost: OverlayHost? = when {
            service != null -> service.overlays()
            useAppOverlay -> appOverlayHost
            else -> null
        }
        // Never take away a safety takeover or stop control from a running task.
        if (plan == null && (plans.busy || CapsuleFullscreen.hideIdle(
                IslandPreferences.alwaysOn(app), fullscreen, tools?.active == true)) ||
            desiredHost == null || suppressed || plan != null && plan.scope != app.cloud.consentScope ||
            app.appAccess.sensitiveUi || app.phone.smsLogin.privateLoginActive ||
            (service != null && ScreenAccessibility.instance.value !== service) || flags.quitRequested()) {
            close()
            return
        }
        if (activeOverlayHost === desiredHost && source === service && window?.isOpen == true && tools?.sameSession() == true) return
        close()
        source = service
        activeOverlayHost = desiredHost
        windowScope = app.cloud.consentScope
        if (plan?.running == true && openedTask != plan.taskId) {
            expanded = !fullscreen && IslandPreferences.expanded(app)
        }
        position()
        val host = desiredHost
        val actions = IslandTools(app, service, scope, card = { window }, valid = {
            activeOverlayHost === host && source === service &&
                (if (service != null) service === allowedService else appOverlayAllowed) &&
                !captureHidden && !suppressed &&
                !flags.quitRequested() && !foreground.visible.value && window?.visible == true
        }, focus = ::setFocus, picker = ::setPicker, collapse = ::collapse, seed = plan)
        tools = actions
        val attached = host.open(geometry.placement, onOutside = {
            if (!editing && !actions.active) collapse()
        }, secure = true, onInsetsChanged = ::relayout,
            windowTitle = com.wangzan101.mika.cap.phone.a11y.VisualWindowEvents.ISLAND_TITLE) {
            val state = current?.takeUnless { it.taskId == dismissed }
            // Ending dictation or closing an editor need not change the underlying
            // app window. Recheck auto-hide even when Android sends no new insets.
            if (state == null && geometry.fullscreenCompact && !actions.active) {
                LaunchedEffect(actions) { if (tools === actions) render() }
            }
            MikaTheme(reduceMotion = animationsOff(app)) {
                when {
                    actions.selecting -> IslandSelection(actions, ::collapse)
                    actions.asking -> IslandQuestion(actions, geometry, ::collapse)
                    state == null -> IslandIdle(actions, geometry, expanded,
                        onExpand = { if (expanded) collapse() else expanded = true },
                        onMain = { showIdleHome() }, onClose = ::collapse)
                    state.scope == app.cloud.consentScope -> TaskIsland(
                        tools = actions,
                        plan = state, geometry = geometry, summaries = summaries, expanded = expanded,
                        onModelSummaryDrawn = ::modelSummaryDrawn,
                        folded = folded, editing = editing, fading = fading,
                        onExpand = { if (editing || expanded) collapse() else { expanded = true; folded = false } },
                        onFold = { if (state.held) { collapse(); folded = true } else dismiss() },
                        onStop = { collapse(); plans.stop(state.taskId) },
                        onPause = { collapse(); plans.pause(state.taskId) },
                        onContinue = { collapse(); plans.resume(state.taskId) },
                        onEdit = { openEditor(state) },
                        onQueue = { text ->
                            val live = plans.progress.value
                            if (editing && live?.taskId == state.taskId && live.paused && live.canResume &&
                                live.goalRevision == state.goalRevision && plans.queueNext(state.taskId, text)) {
                                val resume = resumeAfterQueue
                                collapse()
                                if (resume) plans.resume(state.taskId)
                                true
                            } else false
                        },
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
                        onToggleDisplay = { collapse(); plans.toggleDisplay(state.taskId) },
                    )
                    else -> Unit
                }
            }
        }
        window = attached
        if (attached != null && plan?.running == true) openedTask = plan.taskId
        failed.value = attached == null
        attached?.onBack(::collapse)
        setCaptureHidden(captureHidden)
    }

    private fun openApp(plan: PlanStatus, replay: Boolean) {
        if (activeOverlayHost == null) return
        if (plan.taskId != current?.taskId || plan.scope != app.cloud.consentScope) return
        collapse()
        detail.value = if (replay) plan.taskId else null
        home.value = if (replay) null else plan.taskId
        val starter: Context = source ?: app
        runCatching { starter.startActivity(TaskService.openAppIntent(app)) }.onFailure {
            openedHome(plan.taskId)
            openedDetail(plan.taskId)
        }
    }

    /** Pause first: all transitions and power-lock release stay in the plan controller.
     * Neither a screen takeover nor a stale gesture can focus this overlay's IME. */
    private fun openEditor(plan: PlanStatus) {
        val card = window ?: return
        if (editing || captureHidden || suppressed || !card.visible || app.appAccess.sensitiveUi) return
        val live = plans.progress.value ?: return
        if (live.taskId != plan.taskId || live.goalRevision != plan.goalRevision ||
            live.scope != app.cloud.consentScope) return
        resumeAfterQueue = live.running
        if (live.running) plans.pause(live.taskId)
        val paused = plans.progress.value ?: return
        if (!paused.paused || !paused.canResume || paused.taskId != plan.taskId ||
            paused.goalRevision != plan.goalRevision || card !== window) return
        editing = true
        expanded = true
        setFocus(true)
    }

    private fun setPicker(active: Boolean) {
        val card = window ?: return
        card.setFullScreen(active)
        card.place(if (active) OverlayPlacement(Gravity.TOP or Gravity.LEFT, 0, 0) else geometry.placement)
    }

    private fun setFocus(enabled: Boolean) {
        val card = window ?: return
        val host = activeOverlayHost ?: return
        keyboardBounds?.cancel()
        keyboardBounds = null
        card.setFocusable(enabled)
        if (!enabled) {
            keyboardTop = null
            position()
            return
        }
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
            if (editing || tools?.active == true || captureHidden || suppressed || app.appAccess.sensitiveUi ||
                (!cleaning && current?.running != true)) return@withContext false
            card.setFocusable(true)
            try {
                repeat(15) {
                    if (window !== card || editing || tools?.active == true || !card.visible || (!cleaning && current?.running != true))
                        return@withContext false
                    if (card.focused) return@withContext block()
                    delay(16)
                }
                false
            } finally {
                if (card === window && !editing && tools?.active != true) card.setFocusable(false)
            }
        }

    private fun position() {
        val host = activeOverlayHost ?: return
        val snapshot = host.islandArea()
        val area = snapshot.safe
        val density = (source?.resources ?: app.getResources()).displayMetrics.density
        // TYPE_APPLICATION_OVERLAY (mBaseLayer 111000) renders beneath StatusBar (mBaseLayer 151000).
        // In Zero-A11y non-fullscreen mode, dock cleanly below insetTop with gapDp=0
        // so the Dynamic Island pill is 100% visible and touchable instead of obscured by StatusBar.
        val dockCamera = if (
            host.windowType == android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY &&
            !fullscreen
        ) {
            null
        } else {
            snapshot.camera?.let { IslandDock.Camera(it.left, it.right, it.bottom) }
        }
        val dock = IslandDock.place(area.width, area.height, area.insetLeft, area.insetTop,
            area.insetRight, maxOf(area.insetBottom, area.gestureBottom),
            density, dockCamera, IslandPreferences.offsetDp(app), keyboardTop)
        val updated = IslandGeometry(
            placement = OverlayPlacement(Gravity.TOP or Gravity.CENTER_HORIZONTAL, dock.x, dock.top),
            available = dock.widthDp, cameraGap = dock.gapDp, maxHeight = dock.heightDp,
            fullscreenCompact = fullscreen,
        )
        if (updated == geometry) return
        geometry = updated
        if (tools?.selecting != true) window?.place(updated.placement)
        if (app.packageName.endsWith(".dev") && dock.landscape) {
            android.util.Log.i("MikaPlanIsland", "event=landscape_dock gravity=TOP_CENTER" +
                " compact=$fullscreen safe_top=" + area.insetTop + " top=" + dock.top +
                " x_offset=" + dock.x + " display_height=" + area.height)
        }
    }

    private fun collapse() {
        tools?.reset()
        resumeAfterQueue = false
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
        render()
    }

    private fun close() {
        collapse()
        val owned = window
        window = null
        tools = null
        windowScope = null
        source = null
        activeOverlayHost = null
        visible.value = false
        owned?.close()
    }

    fun stopNow() = close()
    fun resume() = render()
    fun yieldToTeaching() = close()

    internal fun setCaptureHidden(hidden: Boolean) {
        if (hidden && tools?.active == true) collapse()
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
    val fullscreenCompact: Boolean = false,
)
