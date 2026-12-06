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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.wangzan101.mika.ui.components.FramePacing
import kotlin.math.PI
import kotlin.math.sin

internal object WorkingParticleState {
    fun isActive(
        composerBusy: Boolean,
        operatingPhone: Boolean,
        hasWorkingExchange: Boolean,
        hasRunningDeskTask: Boolean,
        reduceMotion: Boolean,
        scrolling: Boolean,
    ): Boolean = !reduceMotion && !scrolling && (composerBusy || operatingPhone || hasWorkingExchange || hasRunningDeskTask)

    fun shouldAnimateThinking(
        live: Boolean,
        visible: Boolean,
        lifecycleStarted: Boolean,
        reduceMotion: Boolean,
    ): Boolean = live && visible && lifecycleStarted && !reduceMotion
}

private class AuroraParticle(
    var xNorm: Float,
    var yNorm: Float,
    var vxNorm: Float,
    var vyNorm: Float,
    var radiusDp: Float,
    var peakAlpha: Float,
    var ageSec: Float,
    var lifeSec: Float,
    var colorIndex: Int,
    var fromTop: Boolean,
)

private class AuroraParticlePool(val count: Int = 28) {
    val items: Array<AuroraParticle> = Array(count) { i ->
        val fromTop = i % 3 == 0
        AuroraParticle(
            xNorm = ((i * 31 + 9) % 96 + 2) / 100f,
            yNorm = if (fromTop) ((i * 19) % 35) / 100f else (65 + ((i * 23) % 34)) / 100f,
            vxNorm = ((i % 5) - 2) * 0.012f,
            vyNorm = if (fromTop) (0.025f + (i % 4) * 0.01f) else -(0.032f + (i % 4) * 0.012f),
            radiusDp = 2.0f + (i % 3) * 0.9f,
            peakAlpha = 0.24f + (i % 4) * 0.08f,
            ageSec = ((i * 29) % 24) / 10f,
            lifeSec = 2.4f + (i % 5) * 0.35f,
            colorIndex = i % 4,
            fromTop = fromTop,
        )
    }

    fun step(dtSec: Float) {
        val dt = dtSec.coerceIn(0f, 0.08f)
        for (i in 0 until count) {
            val p = items[i]
            p.ageSec += dt
            if (p.ageSec >= p.lifeSec) {
                p.ageSec = 0f
                p.xNorm = ((i * 41 + 7) % 96 + 2) / 100f
                p.yNorm = if (p.fromTop) 0.03f + (i % 3) * 0.02f else 0.94f - (i % 3) * 0.02f
            } else {
                p.xNorm = (p.xNorm + p.vxNorm * dt).let { x ->
                    when {
                        x < -0.04f -> 1.04f
                        x > 1.04f -> -0.04f
                        else -> x
                    }
                }
                p.yNorm += p.vyNorm * dt
            }
        }
    }
}

/**
 * 主界面任务执行期间的背景极光粒子层：
 * 固定 28 颗轻量预分配粒子对象池 + 30fps（`>= 33ms` 帧间隔）节流绘制，
 * 组件隐藏、滚动或退后台（Lifecycle `ON_STOP`）时立即停止帧调度，杜绝满帧掉帧与 GC 抖动。
 */
@Composable
internal fun WorkingParticlesOverlay(
    active: Boolean,
    darkTheme: Boolean,
    modifier: Modifier = Modifier,
) {
    if (!active) return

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

    val shouldRun = active && lifecycleStarted
    val pool = remember { AuroraParticlePool(28) }
    val frameTick = remember { mutableLongStateOf(0L) }
    val phaseSec = remember { androidx.compose.runtime.mutableFloatStateOf(0f) }

    LaunchedEffect(shouldRun) {
        if (!shouldRun) return@LaunchedEffect
        var lastRenderNanos = 0L
        while (true) {
            withFrameNanos { nowNanos ->
                if (!FramePacing.shouldStepFrame(nowNanos, lastRenderNanos)) return@withFrameNanos
                val dt = if (lastRenderNanos == 0L) 0.033f else (nowNanos - lastRenderNanos) / 1_000_000_000f
                lastRenderNanos = nowNanos
                pool.step(dt)
                phaseSec.floatValue += dt
                frameTick.longValue = nowNanos
            }
        }
    }

    val palette = remember(darkTheme) {
        if (darkTheme) {
            arrayOf(Color(0xFF38BDF8), Color(0xFF818CF8), Color(0xFFA78BFA), Color(0xFF34D399))
        } else {
            arrayOf(Color(0xFF0284C7), Color(0xFF6366F1), Color(0xFF7C3AED), Color(0xFF059669))
        }
    }
    val topBase = remember { Color(0xFF38BDF8) }
    val bottomBase = remember { Color(0xFF818CF8) }

    Canvas(modifier = modifier.testTag("working-particles")) {
        @Suppress("UNUSED_VARIABLE")
        val tick = frameTick.longValue
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas

        val t = phaseSec.floatValue
        val baseMin = if (darkTheme) 0.05f else 0.04f
        val baseMax = if (darkTheme) 0.13f else 0.10f
        val glowAlpha = baseMin + (baseMax - baseMin) * (0.5f + 0.5f * sin(t * 2.6f))
        drawRect(
            brush = Brush.verticalGradient(
                0f to topBase.copy(alpha = glowAlpha),
                0.28f to Color.Transparent,
                0.72f to Color.Transparent,
                1f to bottomBase.copy(alpha = glowAlpha),
            ),
        )

        val densityPx = density
        val items = pool.items
        val pi = PI.toFloat()
        for (i in 0 until pool.count) {
            val p = items[i]
            val progress = (p.ageSec / p.lifeSec).coerceIn(0f, 1f)
            val alpha = p.peakAlpha * sin(progress * pi)
            if (alpha <= 0.01f) continue
            val col = palette[p.colorIndex]
            val cx = p.xNorm * w
            val cy = p.yNorm * h
            val r = p.radiusDp * densityPx
            drawCircle(color = col.copy(alpha = alpha * 0.25f), radius = r * 2.1f, center = Offset(cx, cy))
            drawCircle(color = col.copy(alpha = alpha), radius = r, center = Offset(cx, cy))
        }
    }
}
