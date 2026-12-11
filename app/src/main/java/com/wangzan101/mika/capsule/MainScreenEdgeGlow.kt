package com.wangzan101.mika.capsule

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.LifecycleEventObserver
import com.wangzan101.mika.ui.components.FramePacing
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.Stroke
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
import com.wangzan101.mika.ui.theme.MikaTheme
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

internal enum class EdgeGlowStyle { Aurora, Amber }

/**
 * 主屏幕直控模式边缘呼吸流光窗：
 * - 设置 [WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE] 与 [WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE]，完全不拦截任何触摸与点击事件；
 * - Android 13+（API 33+）使用纯 GPU **AGSL `RuntimeShader`** 渲染四边流动极光呼吸光晕（接管等待态切换为柔和琥珀色）；
 * - API 29–32 自动优雅降级为 Compose 渐变描边呼吸动画。
 */
internal class MainScreenEdgeGlowWindow(private val context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val wm = context.getSystemService(WindowManager::class.java)
    private var rootView: View? = null
    private var owner: EdgeGlowOwner? = null
    private var shown = false
    private val styleState = mutableStateOf(EdgeGlowStyle.Aurora)

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) runCatching(action)
        else mainHandler.post { runCatching(action) }
    }

    fun setStyle(style: EdgeGlowStyle) = onMain {
        styleState.value = style
    }

    fun setTemporaryHidden(hidden: Boolean) = onMain {
        rootView?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
    }

    fun setVisible(visible: Boolean) = onMain {
        if (visible == shown) return@onMain
        if (visible) show() else hide()
    }

    private fun show() {
        val manager = wm ?: return
        val holder = EdgeGlowOwner()
        val view = ComposeView(context).apply {
            setViewTreeLifecycleOwner(holder)
            setViewTreeViewModelStoreOwner(holder)
            setViewTreeSavedStateRegistryOwner(holder)
            setContent {
                MikaTheme {
                    EdgeGlowCanvas(style = styleState.value)
                }
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        runCatching {
            holder.moveTo(Lifecycle.State.RESUMED)
            manager.addView(view, params)
            rootView = view
            owner = holder
            shown = true
        }.onFailure {
            holder.moveTo(Lifecycle.State.DESTROYED)
        }
    }

    internal fun checkPreviousWindowDetached(): () -> Boolean {
        val old = rootView
        return { old?.isAttachedToWindow != true }
    }

    fun hide() = onMain {
        val view = rootView ?: return@onMain
        rootView = null
        shown = false
        owner?.moveTo(Lifecycle.State.DESTROYED)
        owner = null
        runCatching { wm?.removeViewImmediate(view) }
    }

    private class EdgeGlowOwner : LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {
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

@Composable
internal fun EdgeGlowCanvas(
    modifier: Modifier = Modifier,
    style: EdgeGlowStyle = EdgeGlowStyle.Aurora,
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

    val phaseState = remember { mutableFloatStateOf(0f) }
    val twoPi = (2.0 * PI).toFloat()
    LaunchedEffect(lifecycleStarted) {
        if (!lifecycleStarted) return@LaunchedEffect
        var lastRenderNanos = 0L
        while (true) {
            withFrameNanos { nowNanos ->
                if (!FramePacing.shouldStepFrame(nowNanos, lastRenderNanos)) return@withFrameNanos
                val dt = if (lastRenderNanos == 0L) 0.033f else ((nowNanos - lastRenderNanos) / 1_000_000_000f).coerceIn(0f, 0.1f)
                lastRenderNanos = nowNanos
                phaseState.floatValue = (phaseState.floatValue + dt * (twoPi / 3.6f)) % twoPi
            }
        }
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        AgslEdgeGlowCanvas({ phaseState.floatValue }, style, modifier)
    } else {
        FallbackEdgeGlowCanvas({ phaseState.floatValue }, style, modifier)
    }
}

@androidx.annotation.RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
private fun AgslEdgeGlowCanvas(phaseProvider: () -> Float, style: EdgeGlowStyle, modifier: Modifier) {
    val shader = rememberRuntimeGlowShader()
    Canvas(modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        val isAmber = style == EdgeGlowStyle.Amber
        shader.setFloatUniform("uResolution", w, h)
        shader.setFloatUniform("uTime", phaseProvider())
        shader.setFloatUniform("uAmber", if (isAmber) 1f else 0f)
        val strokePx = (if (isAmber) 5.dp else 6.dp).toPx()
        val glowPx = (if (isAmber) 16.dp else 18.dp).toPx()
        val brush = ShaderBrush(shader)
        // 外层柔和呼吸光晕
        drawRoundRect(
            brush = brush,
            topLeft = Offset(glowPx / 2f, glowPx / 2f),
            size = Size(w - glowPx, h - glowPx),
            cornerRadius = CornerRadius(24.dp.toPx(), 24.dp.toPx()),
            alpha = if (isAmber) 0.26f else 0.34f,
            style = Stroke(width = glowPx),
        )
        // 内层高饱和流光细边框
        drawRoundRect(
            brush = brush,
            topLeft = Offset(strokePx / 2f, strokePx / 2f),
            size = Size(w - strokePx, h - strokePx),
            cornerRadius = CornerRadius(24.dp.toPx(), 24.dp.toPx()),
            alpha = if (isAmber) 0.72f else 0.88f,
            style = Stroke(width = strokePx),
        )
    }
}

@Composable
private fun FallbackEdgeGlowCanvas(phaseProvider: () -> Float, style: EdgeGlowStyle, modifier: Modifier) {
    Canvas(modifier.fillMaxSize()) {
        val phase = phaseProvider()
        val isAmber = style == EdgeGlowStyle.Amber
        val breath = (if (isAmber) 0.38f else 0.45f) + 0.32f * sin(phase)
        val xShift = 0.5f + 0.5f * cos(phase)
        val brush = Brush.linearGradient(
            colors = if (isAmber) {
                listOf(
                    Color(0xFFF59E0B),
                    Color(0xFFFBBF24),
                    Color(0xFFFB923C),
                    Color(0xFFF59E0B),
                )
            } else {
                listOf(
                    Color(0xFF00D4FF),
                    Color(0xFF4C7BFF),
                    Color(0xFF9C5BFF),
                    Color(0xFF10D8A6),
                )
            },
            start = Offset(xShift * 400f, 0f),
            end = Offset(1080f - xShift * 400f, 2200f),
        )
        val strokePx = 4.dp.toPx()
        drawRoundRect(
            brush = brush,
            topLeft = Offset(strokePx / 2f, strokePx / 2f),
            size = Size((size.width - strokePx).coerceAtLeast(1f), (size.height - strokePx).coerceAtLeast(1f)),
            cornerRadius = CornerRadius(22.dp.toPx(), 22.dp.toPx()),
            alpha = breath.coerceIn(0.25f, 0.85f),
            style = Stroke(width = strokePx),
        )
    }
}

@androidx.annotation.RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
private fun rememberRuntimeGlowShader(): RuntimeShader = androidx.compose.runtime.remember {
    RuntimeShader(AGSL_EDGE_GLOW)
}

private const val AGSL_EDGE_GLOW = """
    uniform float2 uResolution;
    uniform float uTime;
    uniform float uAmber;

    half4 main(float2 fragCoord) {
        float2 uv = fragCoord / max(uResolution, float2(1.0, 1.0));
        float angle = atan(uv.y - 0.5, uv.x - 0.5);
        float wave = 0.5 + 0.5 * sin(angle * 2.0 + uTime);
        float pulse = 0.72 + 0.28 * sin(uTime * 1.5);
        half3 cyan = half3(0.06, 0.84, 0.96);
        half3 blue = half3(0.32, 0.48, 1.0);
        half3 emerald = half3(0.10, 0.88, 0.65);
        half3 c1 = mix(cyan, blue, half(wave));
        half3 aurora = mix(c1, emerald, half(0.5 + 0.5 * cos(angle * 3.0 - uTime)));

        half3 amber1 = half3(0.96, 0.62, 0.04);
        half3 amber2 = half3(0.99, 0.78, 0.22);
        half3 amber3 = half3(0.98, 0.54, 0.16);
        half3 a1 = mix(amber1, amber2, half(wave));
        half3 amber = mix(a1, amber3, half(0.5 + 0.5 * cos(angle * 2.0 - uTime)));

        half3 col = mix(aurora, amber, half(clamp(uAmber, 0.0, 1.0)));
        return half4(col * half(pulse), 1.0);
    }
"""
