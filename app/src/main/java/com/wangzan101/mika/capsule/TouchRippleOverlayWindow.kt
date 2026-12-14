package com.wangzan101.mika.capsule

import com.wangzan101.mika.ui.components.bindWindowPacing
import com.wangzan101.mika.ui.components.PacingWorkload
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.wangzan101.mika.ui.components.FramePacing
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.cap.phone.a11y.TouchRippleBus
import com.wangzan101.mika.cap.phone.a11y.TouchRippleEvent
import com.wangzan101.mika.ui.theme.MikaTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.sin

internal const val TOUCH_RIPPLE_DURATION_MS = 420f
private const val TOUCH_RIPPLE_DURATION_NANOS = 420_000_000L
private const val MAX_CONCURRENT_RIPPLES = 12

internal class ActiveTouchRipple(
    val event: TouchRippleEvent,
    val startNanos: Long,
)

internal object TouchRippleMath {
    /** 中心高亮圆点弹性显现曲线（0f -> ~1.15f -> 1f，末段平滑淡出）。 */
    fun dotScale(progress: Float): Float {
        val p = progress.coerceIn(0f, 1f)
        return if (p < 0.36f) {
            val u = p / 0.36f
            val easeOut = 1f - (1f - u) * (1f - u)
            easeOut + 0.30f * sin(u * PI.toFloat())
        } else {
            1f
        }
    }

    /** 外圈发光涟漪扩散半径（dp）：[minRadiusDp] -> [maxRadiusDp]。 */
    fun ringRadiusDp(progress: Float, minRadiusDp: Float = 6f, maxRadiusDp: Float = 38f): Float {
        val p = progress.coerceIn(0f, 1f)
        val easeOut = 1f - (1f - p) * (1f - p) * (1f - p)
        return minRadiusDp + (maxRadiusDp - minRadiusDp) * easeOut
    }

    fun ringAlpha(progress: Float): Float = (1f - progress.coerceIn(0f, 1f)) * 0.88f
}

/**
 * 物理主屏 AI 点击视觉反馈悬浮层：
 * - 设置 `FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE | FLAG_LAYOUT_IN_SCREEN`，完全触摸穿透、不抢焦点；
 * - 全屏 1:1 映射设备真实像素坐标，并发维护点击涟漪队列（独立计时、互不打断）；
 * - 无活跃涟漪时自动隐藏并移除帧循环，零后台能耗。
 */
internal class TouchRippleOverlayController(private val app: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeRipples = mutableStateListOf<ActiveTouchRipple>()
    private var collectJob: Job? = null
    private var hideJob: Job? = null
    private var overlayView: View? = null
    private var overlayWm: WindowManager? = null
    private var owner: RippleOverlayOwner? = null

    private var scopedSuppressed = false
    internal fun setScopedSuppressed(value: Boolean): () -> Boolean {
        val old = overlayView
        scopedSuppressed = value
        if (value) {
            hideJob?.cancel()
            activeRipples.clear()
            removeOverlay()
        }
        return { old?.isAttachedToWindow != true }
    }

    fun start() {
        if (collectJob != null) return
        collectJob = scope.launch {
            TouchRippleBus.events.collect { event ->
                if (scopedSuppressed || event.displayId != Display.DEFAULT_DISPLAY) return@collect
                hideJob?.cancel()
                ensureAttached() ?: return@collect
                val now = System.nanoTime()
                activeRipples.removeAll { now - it.startNanos >= TOUCH_RIPPLE_DURATION_NANOS }
                while (activeRipples.size >= MAX_CONCURRENT_RIPPLES) {
                    activeRipples.removeAt(0)
                }
                activeRipples += ActiveTouchRipple(event, now)
                hideJob = scope.launch {
                    delay(TOUCH_RIPPLE_DURATION_MS.toLong() + 180L)
                    if (activeRipples.isEmpty()) removeOverlay()
                }
            }
        }
    }

    fun stop() {
        collectJob?.cancel()
        collectJob = null
        hideJob?.cancel()
        hideJob = null
        activeRipples.clear()
        removeOverlay()
        scope.cancel()
    }

    private fun ensureAttached(): View? {
        overlayView?.let { return it }
        val a11ySvc = ScreenAccessibility.instance.value
        val hostContext: Context
        val windowType: Int
        if (a11ySvc != null) {
            hostContext = a11ySvc
            windowType = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else if (Settings.canDrawOverlays(app)) {
            hostContext = app
            windowType = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            return null
        }
        val wm = hostContext.getSystemService(WindowManager::class.java) ?: return null
        val lifecycleOwner = RippleOverlayOwner()
        val view = androidx.compose.ui.platform.ComposeView(hostContext).apply {
            setViewTreeLifecycleOwner(lifecycleOwner)
            setViewTreeViewModelStoreOwner(lifecycleOwner)
            setViewTreeSavedStateRegistryOwner(lifecycleOwner)
            setContent {
                MikaTheme {
                    TouchRippleCanvas(
                        ripples = activeRipples,
                        minRadiusDp = 6f,
                        maxRadiusDp = 38f,
                        modifier = Modifier.fillMaxSize(),
                        onAllExpired = {
                            if (activeRipples.isEmpty()) removeOverlay()
                        },
                    )
                }
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        return runCatching {
            lifecycleOwner.moveTo(Lifecycle.State.RESUMED)
            view.bindWindowPacing(wm, params, PacingWorkload.AMBIENT)
            wm.addView(view, params)
            overlayView = view
            overlayWm = wm
            owner = lifecycleOwner
            view
        }.getOrElse {
            lifecycleOwner.moveTo(Lifecycle.State.DESTROYED)
            null
        }
    }

    private fun removeOverlay() {
        val cleanup = {
            val v = overlayView
            if (v != null) {
                overlayView = null
                val wm = overlayWm
                overlayWm = null
                val o = owner
                owner = null
                runCatching { wm?.removeViewImmediate(v) }
                o?.moveTo(Lifecycle.State.DESTROYED)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) cleanup() else mainHandler.post(cleanup)
    }

    private class RippleOverlayOwner : LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {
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

/** 轻量并发涟漪层：可用于全屏叠加，也可直接叠加在虚拟屏画中画预览框内。 */
@Composable
fun TouchRippleLayer(
    filterDisplayId: (Int) -> Boolean,
    modifier: Modifier = Modifier,
    minRadiusDp: Float = 6f,
    maxRadiusDp: Float = 38f,
) {
    val ripples = remember { mutableStateListOf<ActiveTouchRipple>() }
    LaunchedEffect(filterDisplayId) {
        TouchRippleBus.events.collect { event ->
            if (!filterDisplayId(event.displayId)) return@collect
            val now = System.nanoTime()
            ripples.removeAll { now - it.startNanos >= TOUCH_RIPPLE_DURATION_NANOS }
            while (ripples.size >= MAX_CONCURRENT_RIPPLES) {
                ripples.removeAt(0)
            }
            ripples += ActiveTouchRipple(event, now)
        }
    }
    if (ripples.isNotEmpty()) {
        TouchRippleCanvas(
            ripples = ripples,
            minRadiusDp = minRadiusDp,
            maxRadiusDp = maxRadiusDp,
            modifier = modifier,
        )
    }
}

@Composable
internal fun TouchRippleCanvas(
    ripples: MutableList<ActiveTouchRipple>,
    minRadiusDp: Float,
    maxRadiusDp: Float,
    modifier: Modifier = Modifier,
    onAllExpired: () -> Unit = {},
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var lifecycleStarted by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, _ ->
            lifecycleStarted = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val frameNanos = remember { mutableLongStateOf(System.nanoTime()) }
    val hasRipples = ripples.isNotEmpty()

    LaunchedEffect(hasRipples, lifecycleStarted) {
        if (!hasRipples || !lifecycleStarted) return@LaunchedEffect
        var lastRenderNanos = 0L
        while (ripples.isNotEmpty()) {
            withFrameNanos { now ->
                if (!FramePacing.shouldStepFrame(now, lastRenderNanos)) return@withFrameNanos
                lastRenderNanos = now
                frameNanos.longValue = now
                var i = ripples.lastIndex
                while (i >= 0) {
                    if (now - ripples[i].startNanos >= TOUCH_RIPPLE_DURATION_NANOS) {
                        ripples.removeAt(i)
                    }
                    i--
                }
            }
        }
        onAllExpired()
    }

    val coreColor = Color(0xFF38BDF8)
    val glowColor = Color(0xFF60A5FA)
    val highlightWhite = Color.White

    Canvas(modifier = modifier.testTag("touch-ripple-canvas")) {
        val now = frameNanos.longValue
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        val densityPx = density
        val count = ripples.size
        for (i in 0 until count) {
            val item = ripples[i]
            val e = item.event
            val progress = ((now - item.startNanos).toFloat() / TOUCH_RIPPLE_DURATION_NANOS).coerceIn(0f, 1f)
            val cx = e.xPx * (w / e.screenWidth.toFloat())
            val cy = e.yPx * (h / e.screenHeight.toFloat())
            val center = Offset(cx, cy)

            val outerRadius = TouchRippleMath.ringRadiusDp(progress, minRadiusDp, maxRadiusDp) * densityPx
            val outerAlpha = TouchRippleMath.ringAlpha(progress)
            val strokePx = ((3.0f - 1.8f * progress).coerceAtLeast(1f)) * densityPx

            // 外圈柔和光晕 + 锐利主涟漪
            drawCircle(
                color = glowColor.copy(alpha = outerAlpha * 0.28f),
                radius = outerRadius + 2.5f * densityPx,
                center = center,
                style = Stroke(width = strokePx * 2.1f),
            )
            drawCircle(
                color = coreColor.copy(alpha = outerAlpha),
                radius = outerRadius,
                center = center,
                style = Stroke(width = strokePx),
            )

            // 中心高亮圆点：先弹性放大至 ~1.15f，再于尾声淡出
            val dotScale = TouchRippleMath.dotScale(progress)
            val dotAlpha = if (progress <= 0.65f) 0.94f else ((1f - progress) / 0.35f).coerceIn(0f, 1f) * 0.94f
            if (dotAlpha > 0.01f) {
                val baseDotRadius = minRadiusDp * 0.85f * dotScale * densityPx
                drawCircle(
                    color = coreColor.copy(alpha = dotAlpha * 0.42f),
                    radius = baseDotRadius * 1.45f,
                    center = center,
                )
                drawCircle(
                    color = highlightWhite.copy(alpha = dotAlpha),
                    radius = baseDotRadius * 0.72f,
                    center = center,
                )
            }
        }
    }
}
