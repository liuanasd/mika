package com.wangzan101.mika.capsule

import com.wangzan101.mika.ui.components.bindWindowPacing
import com.wangzan101.mika.ui.components.PacingWorkload
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.OverlayExclusion
import com.wangzan101.mika.core.run.ExecutionMode
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.task.AlertKind
import com.wangzan101.mika.task.GlobalBannerState
import com.wangzan101.mika.task.TaskService
import com.wangzan101.mika.ui.components.GlobalStatusBanner
import com.wangzan101.mika.ui.theme.MikaTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

internal object GlobalOverlayLayoutMath {
    fun clampHorizontalOffset(
        xPx: Int,
        screenWidthPx: Int,
        viewWidthPx: Int,
        marginPx: Int = 8,
    ): Int {
        if (screenWidthPx <= 0 || viewWidthPx <= 0 || viewWidthPx >= screenWidthPx) return 0
        val halfFree = (screenWidthPx - viewWidthPx) / 2
        val limit = (halfFree - marginPx).coerceAtLeast(0)
        return xPx.coerceIn(-limit, limit)
    }

    const val MAX_WIDTH_FRACTION = 0.72f

    fun maxIslandWidthDp(screenWidthDp: Float): Float =
        (screenWidthDp * MAX_WIDTH_FRACTION).coerceAtLeast(180f)


}

/**
 * 后台/主屏直控全局悬浮状态条窗口与 AGSL 流光控制器：
 * - 使用 `WRAP_CONTENT` + 最大 72% 屏宽灵动岛式紧凑窗口，左右两侧完全不拦截触摸；
 * - 主屏截图期间通过 [OverlayExclusion.temporaryHideOverlay] 瞬时隐藏顶栏避免遮挡目标屏幕像素；
 * - 任务结束或出错且不在前台时也会弹出横幅并支持「查看 / 重试 / 切到主屏继续」。
 */
internal class GlobalStatusOverlayController(private val app: MikaApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val wm = app.getSystemService(WindowManager::class.java)
    private val touchRipple = TouchRippleOverlayController(app)
    private val auraForeground = MutableStateFlow(false)
    private val scopedRead = MutableStateFlow(false)
    // Main-thread ownership prevents a stale finally from restoring a newer guarded run.
    private var scopedOwner: String? = null

    internal suspend fun suppressOwnedForScopedRead(taskId: String): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (scopedOwner != null && scopedOwner != taskId) return false
        scopedOwner = taskId
        val banner = bannerView
        val noEdge = ControlBorder.detachedCheck()
        val noCapsule = app.capsule.suppressForScopedRead()
        val noRipple = touchRipple.setScopedSuppressed(true)
        scopedRead.value = true
        ControlBorder.hide()
        removeBanner()
        // Check the actual old app-owned Views after removeViewImmediate; never assume success.
        return kotlinx.coroutines.withTimeoutOrNull(600L) {
            while (banner?.isAttachedToWindow == true || !noEdge() || !noCapsule() || !noRipple()) {
                kotlinx.coroutines.delay(16L)
            }
            true
        } ?: false
    }

    internal fun restoreOwnedAfterScopedRead(taskId: String) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (scopedOwner != taskId) return
        scopedOwner = null
        scopedRead.value = false
        touchRipple.setScopedSuppressed(false)
        app.capsule.restoreAfterScopedRead()
    }
    private var bannerView: View? = null
    private var bannerOwner: OverlayOwner? = null
    private var watchJob: Job? = null

    private fun runOnMainSync(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching(action)
            return
        }
        val latch = CountDownLatch(1)
        val posted = mainHandler.post {
            try {
                runCatching(action)
            } finally {
                latch.countDown()
            }
        }
        if (posted) {
            runCatching { latch.await(250L, TimeUnit.MILLISECONDS) }
        }
    }

    fun setAuraForeground(inForeground: Boolean) {
        auraForeground.value = inForeground
        if (inForeground) {
            runOnMainSync {
                if (!app.cloud.devicePlanner) ControlBorder.hide()
                removeBanner()
            }
        }
    }

    fun start() {
        if (watchJob != null) return
        if (!app.cloud.devicePlanner) touchRipple.start()
        OverlayExclusion.temporaryHideOverlay = { hidden ->
            runOnMainSync {
                app.capsule.setCaptureHidden(hidden)
                if (Build.VERSION.SDK_INT < 34) ControlBorder.setCaptureHidden(hidden)
                bannerView?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
            }
        }
        watchJob = scope.launch {
            combine(
                app.taskState.globalBanner,
                app.taskState.activeExecutionMode,
                app.taskState.mainScreenActive,
                auraForeground, scopedRead,
            ) { banner, mode, mainActive, inForeground, scoped ->
                val isTakeoverOrPaused = banner is GlobalBannerState.Alert && (
                    banner.kind == AlertKind.TakeoverActive ||
                        banner.kind == AlertKind.TakeoverNeeded ||
                        banner.kind == AlertKind.Paused
                    )
                val showEdge = mainActive || (
                    mode == ExecutionMode.MainScreen && (banner is GlobalBannerState.Running || isTakeoverOrPaused)
                    )
                Triple(banner, showEdge to isTakeoverOrPaused, inForeground || scoped)
            }.collect { (banner, edgePair, inForeground) ->
                val (showEdge, isTakeoverOrPaused) = edgePair
                val canDraw = !scopedRead.value && Settings.canDrawOverlays(app)
                if (!app.cloud.devicePlanner)
                    ControlBorder.legacy(canDraw && showEdge && !inForeground, isTakeoverOrPaused)
                val showOverlayBanner = canDraw && !inForeground && banner != GlobalBannerState.Hidden
                if (showOverlayBanner) ensureBannerAttached() else removeBanner()
            }
        }
    }

    fun stop() {
        watchJob?.cancel()
        watchJob = null
        OverlayExclusion.temporaryHideOverlay = null
        OverlayExclusion.setBannerBounds(null)
        touchRipple.stop()
        ControlBorder.releaseAll()
        removeBanner()
        scope.cancel()
    }

    private fun ensureBannerAttached() {
        if (bannerView != null) return
        val manager = wm ?: return
        val owner = OverlayOwner()
        val dm = app.getResources().displayMetrics
        val screenWidthDp = (dm.widthPixels / dm.density.coerceAtLeast(1f))
        val maxIslandDp = GlobalOverlayLayoutMath.maxIslandWidthDp(screenWidthDp).dp
        // Fixed max overlay width prevents per-frame WindowManager IPC relayout jank
        // when the island expands or collapses; inner visuals animate purely via graphicsLayer.
        val fixedOverlayWidthPx = (minOf(screenWidthDp * 0.88f, 396f) * dm.density).toInt()
        val params = WindowManager.LayoutParams(
            fixedOverlayWidthPx,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val view = ComposeView(app).apply {
            val pacing = bindWindowPacing(manager, params)
            setViewTreeLifecycleOwner(owner)
            setViewTreeViewModelStoreOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            val hostView = this
            setContent {
                val banner by app.taskState.globalBanner.collectAsState()
                var quickSteerExpanded by remember { mutableStateOf(false) }
                var virtualPreviewExpanded by remember { mutableStateOf(false) }
                val runningBanner = banner as? GlobalBannerState.Running
                val runningConvId = runningBanner?.conversationId
                androidx.compose.runtime.SideEffect {
                    pacing.base(if (runningBanner != null) PacingWorkload.STREAMING else PacingWorkload.IDLE)
                }
                LaunchedEffect(banner) {
                    val current = banner
                    if (current !is GlobalBannerState.Running) {
                        if (quickSteerExpanded) quickSteerExpanded = false
                        if (virtualPreviewExpanded) virtualPreviewExpanded = false
                    } else if (current.mode != ExecutionMode.VirtualDisplay && virtualPreviewExpanded) {
                        virtualPreviewExpanded = false
                    }
                }
                val activeRun = remember(runningConvId) { runningConvId?.let { app.taskState.run(it) } }
                val virtualPreviewFrame by produceState<Bitmap?>(null, virtualPreviewExpanded, activeRun) {
                    if (!virtualPreviewExpanded || activeRun == null) {
                        value = null
                        return@produceState
                    }
                    activeRun.frames.filterNotNull().previewFrames(same = ::sameFrame).collect { value = it }
                }
                val pipOperate = remember(virtualPreviewExpanded) { FeatureFlags.get(app).pipOperate() }
                val activePipInput = if (virtualPreviewExpanded) activeRun?.pipInput?.collectAsState()?.value else null
                LaunchedEffect(quickSteerExpanded, virtualPreviewExpanded) { pacing.interaction(ISLAND_INTERACTION_BOOST_MS) }
                LaunchedEffect(quickSteerExpanded, runningConvId) {
                    val baseFlags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    if (quickSteerExpanded && banner is GlobalBannerState.Running) {
                        TaskService.pauseForOverlaySteer(app, runningConvId)
                        params.flags = baseFlags
                        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    } else {
                        params.flags = baseFlags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
                        if (!quickSteerExpanded) {
                            TaskService.resumeAfterOverlaySteer(app, runningConvId)
                        }
                    }
                    runCatching { manager.updateViewLayout(hostView, params) }
                }
                DisposableEffect(Unit) {
                    onDispose {
                        TaskService.resumeAfterOverlaySteer(app, null)
                    }
                }
                val activeMaxDp = when {
                    quickSteerExpanded -> minOf(screenWidthDp * 0.86f, 390f).dp
                    virtualPreviewExpanded -> minOf(screenWidthDp * 0.80f, 350f).dp
                    else -> maxIslandDp
                }
                MikaTheme {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .padding(vertical = 6.dp),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        GlobalStatusBanner(
                            state = banner,
                            maxWidth = activeMaxDp,
                            quickSteerExpanded = quickSteerExpanded,
                            onToggleQuickSteer = { expand ->
                                if (expand) {
                                    virtualPreviewExpanded = false
                                }
                                quickSteerExpanded = expand
                                if (!expand) {
                                    TaskService.resumeAfterOverlaySteer(app, runningConvId)
                                }
                            },
                            onSubmitQuickSteer = { text ->
                                quickSteerExpanded = false
                                TaskService.steerFromOverlay(app, runningConvId, text)
                            },
                            virtualPreviewFrame = virtualPreviewFrame,
                            virtualPreviewExpanded = virtualPreviewExpanded,
                            onToggleVirtualPreview = { expand ->
                                if (expand) {
                                    if (quickSteerExpanded) {
                                        quickSteerExpanded = false
                                        TaskService.resumeAfterOverlaySteer(app, runningConvId)
                                    }
                                }
                                virtualPreviewExpanded = expand
                            },
                            virtualPreviewPipInput = activePipInput,
                            virtualPreviewTouchEnabled = pipOperate,
                            onStop = {
                                quickSteerExpanded = false
                                TaskService.resumeAfterOverlaySteer(app, runningConvId)
                                TaskService.cancel(app)
                            },
                            onOpenDetails = { convId ->
                                ControlBorder.hide()
                                removeBanner()
                                app.startActivity(TaskService.openAppIntent(app, convId))
                            },
                            onRetry = { goal, convId ->
                                val mode = app.taskState.activeExecutionMode.value
                                TaskService.start(app, goal, convId, executionMode = mode)
                            },
                            onSwitchToMainScreen = { goal, convId ->
                                TaskService.switchActiveRunToMainScreen(app, convId, goal)
                            },
                            onTakeover = {
                                val convId = (app.taskState.globalBanner.value as? GlobalBannerState.Alert)?.conversationId
                                val runKey = convId?.let { app.taskState.run(it)?.key }
                                TaskService.takeOver(app, runKey = runKey)
                            },
                            onHandBack = { convId ->
                                val runKey = convId?.let { app.taskState.run(it)?.key }
                                TaskService.handBack(app, runKey = runKey)
                            },
                            onResume = { convId ->
                                val runKey = convId?.let { app.taskState.run(it)?.key }
                                TaskService.resume(app, runKey)
                            },
                            onApproveConfirmation = { key ->
                                TaskService.approve(app, key)
                            },
                            onDeclineConfirmation = { key ->
                                TaskService.decline(app, key)
                            },
                            onDismiss = { app.taskState.dismissBanner() },
                            onBoundsChanged = { localRect ->
                                if (localRect.isEmpty) {
                                    OverlayExclusion.setBannerBounds(null)
                                } else {
                                    val loc = IntArray(2)
                                    hostView.getLocationOnScreen(loc)
                                    OverlayExclusion.setBannerBounds(
                                        Rect(
                                            loc[0] + localRect.left,
                                            loc[1] + localRect.top,
                                            loc[0] + localRect.right,
                                            loc[1] + localRect.bottom,
                                        ),
                                    )
                                }
                            },
                        )
                    }
                }
            }
        }
        runCatching {
            owner.moveTo(Lifecycle.State.RESUMED)
            manager.addView(view, params)
            bannerView = view
            bannerOwner = owner
        }.onFailure {
            owner.moveTo(Lifecycle.State.DESTROYED)
        }
    }

    private fun removeBanner() {
        val view = bannerView ?: return
        bannerView = null
        val owner = bannerOwner
        bannerOwner = null
        OverlayExclusion.setBannerBounds(Rect())
        runCatching { wm?.removeViewImmediate(view) }
        owner?.moveTo(Lifecycle.State.DESTROYED)
    }

    private class OverlayOwner : LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {
        private val registry = LifecycleRegistry(this)
        private val store = ViewModelStore()
        private val saved = SavedStateRegistryController.create(this).apply { performRestore(null) }
        override val lifecycle: Lifecycle get() = registry
        override val viewModelStore: ViewModelStore get() = store
        override val savedStateRegistry: SavedStateRegistry get() = saved.savedStateRegistry
        fun moveTo(state: Lifecycle.State) {
            registry.currentState = state
        }
    }
}
