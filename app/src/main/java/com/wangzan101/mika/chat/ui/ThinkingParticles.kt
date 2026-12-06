package com.wangzan101.mika.chat.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.wangzan101.mika.ui.components.FramePacing
import kotlin.math.PI
import kotlin.math.sin

internal const val THINKING_PARTICLE_POOL_SIZE = 20

/**
 * 固定大小轻量粒子对象（预分配复用，运行帧期间零堆分配 / 零 GC 抖动）。
 */
internal class ThinkingParticle(
    var xNorm: Float,
    var yNorm: Float,
    var vxNorm: Float,
    var vyNorm: Float,
    var radiusDp: Float,
    var peakAlpha: Float,
    var ageSec: Float,
    var lifeSec: Float,
    var phase: Float,
    var colorIndex: Int,
)

internal class ThinkingParticlePool(val size: Int = THINKING_PARTICLE_POOL_SIZE) {
    val items: Array<ThinkingParticle> = Array(size) { index -> createSlot(index) }

    fun step(dtSec: Float) {
        val clampedDt = dtSec.coerceIn(0f, 0.05f)
        for (i in 0 until size) {
            val p = items[i]
            p.ageSec += clampedDt
            if (p.ageSec >= p.lifeSec) {
                resetSlot(p, i)
            } else {
                p.xNorm += p.vxNorm * clampedDt
                p.yNorm += p.vyNorm * clampedDt
                if (p.xNorm < -0.05f) p.xNorm = 1.05f
                else if (p.xNorm > 1.05f) p.xNorm = -0.05f
                if (p.yNorm < -0.1f) {
                    resetSlot(p, i)
                }
            }
        }
    }

    private fun createSlot(index: Int): ThinkingParticle {
        val seed = (index * 37 + 13) % 100
        return ThinkingParticle(
            xNorm = seed / 100f,
            yNorm = ((index * 53 + 7) % 100) / 100f,
            vxNorm = (((index % 5) - 2) * 0.018f),
            vyNorm = -(0.045f + (index % 4) * 0.015f),
            radiusDp = 1.4f + (index % 3) * 0.65f,
            peakAlpha = 0.28f + (index % 4) * 0.10f,
            ageSec = ((index * 17) % 24) / 10f,
            lifeSec = 1.8f + (index % 5) * 0.35f,
            phase = index * 0.7f,
            colorIndex = index % 4,
        )
    }

    private fun resetSlot(p: ThinkingParticle, index: Int) {
        p.ageSec = 0f
        p.xNorm = ((index * 29 + 11) % 96 + 2) / 100f
        p.yNorm = 0.85f + (index % 3) * 0.05f
        p.vxNorm = (((index % 5) - 2) * 0.016f)
        p.vyNorm = -(0.05f + (index % 4) * 0.015f)
    }
}

/**
 * 思考折叠框（`ThinkingDisclosure`）思考中局部粒子微光背景：
 * - 固定 20 颗预分配粒子对象池，帧循环内零对象分配（DrawScope 仅读取单个 frameTick）；
 * - 思考结束（`live = false`）、组件不可见/尺寸归零或退居后台（Lifecycle ON_STOP）时立即终止帧循环。
 */
@Composable
internal fun ThinkingParticlesShimmer(
    active: Boolean,
    darkTheme: Boolean,
    modifier: Modifier = Modifier,
    reduceMotion: Boolean = false,
) {
    var visibleBounds by remember { mutableStateOf(false) }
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

    val shouldRun = WorkingParticleState.shouldAnimateThinking(
        live = active,
        visible = visibleBounds,
        lifecycleStarted = lifecycleStarted,
        reduceMotion = reduceMotion,
    )
    val pool = remember { ThinkingParticlePool(THINKING_PARTICLE_POOL_SIZE) }
    val frameTick = remember { mutableLongStateOf(0L) }
    val palette = remember(darkTheme) {
        if (darkTheme) {
            arrayOf(Color(0xFF38BDF8), Color(0xFF818CF8), Color(0xFFA78BFA), Color(0xFF34D399))
        } else {
            arrayOf(Color(0xFF0284C7), Color(0xFF4F46E5), Color(0xFF7C3AED), Color(0xFF059669))
        }
    }

    LaunchedEffect(shouldRun) {
        if (!shouldRun) return@LaunchedEffect
        var lastRenderNanos = 0L
        while (true) {
            withFrameNanos { nowNanos ->
                if (!FramePacing.shouldStepFrame(nowNanos, lastRenderNanos)) return@withFrameNanos
                val dt = if (lastRenderNanos == 0L) 0.033f else (nowNanos - lastRenderNanos) / 1_000_000_000f
                lastRenderNanos = nowNanos
                pool.step(dt)
                frameTick.longValue = nowNanos
            }
        }
    }

    if (!active) return

    Canvas(
        modifier = modifier
            .testTag("thinking-particles")
            .onGloballyPositioned { coords ->
                val attached = coords.isAttached && coords.size.width > 0 && coords.size.height > 0
                if (visibleBounds != attached) visibleBounds = attached
            },
    ) {
        val tick = frameTick.longValue
        if (tick == 0L && !shouldRun) return@Canvas
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        val densityPx = density
        val items = pool.items
        val poolSize = pool.size
        val twoPi = (PI * 2.0).toFloat()
        for (i in 0 until poolSize) {
            val p = items[i]
            val progress = (p.ageSec / p.lifeSec).coerceIn(0f, 1f)
            val envelope = sin(progress * PI.toFloat())
            val twinkle = 0.72f + 0.28f * sin(p.ageSec * 4.2f + p.phase + (twoPi * 0.05f))
            val alpha = (p.peakAlpha * envelope * twinkle).coerceIn(0f, 0.65f)
            if (alpha <= 0.01f) continue
            val color = palette[p.colorIndex]
            val cx = p.xNorm * w
            val cy = p.yNorm * h
            val r = p.radiusDp * densityPx
            drawCircle(
                color = color.copy(alpha = alpha * 0.26f),
                radius = r * 2.3f,
                center = Offset(cx, cy),
            )
            drawCircle(
                color = color.copy(alpha = alpha),
                radius = r,
                center = Offset(cx, cy),
            )
        }
    }
}
