package com.wangzan101.mika.chat.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.delay
import nl.dionsegijn.konfetti.compose.KonfettiView
import nl.dionsegijn.konfetti.core.Angle
import nl.dionsegijn.konfetti.core.Party
import nl.dionsegijn.konfetti.core.Position
import nl.dionsegijn.konfetti.core.Rotation
import nl.dionsegijn.konfetti.core.emitter.Emitter
import nl.dionsegijn.konfetti.core.models.Shape
import nl.dionsegijn.konfetti.core.models.Size
import java.util.concurrent.TimeUnit

internal object WorkingParticleState {
    fun isActive(
        composerBusy: Boolean,
        operatingPhone: Boolean,
        hasWorkingExchange: Boolean,
        hasRunningDeskTask: Boolean,
        reduceMotion: Boolean,
        scrolling: Boolean,
    ): Boolean = !reduceMotion && !scrolling && (composerBusy || operatingPhone || hasWorkingExchange || hasRunningDeskTask)
}

/**
 * 主界面任务执行期间的背景极光粒子层：
 * 基于开源 Konfetti Compose 物理粒子引擎（`nl.dionsegijn:konfetti-compose`），
 * 在对话与操作进行中渲染柔和上浮/飘落极光微粒，不拦截任何触摸，列表滚动或系统减弱动效时自动暂停。
 */
@Composable
internal fun WorkingParticlesOverlay(
    active: Boolean,
    darkTheme: Boolean,
    modifier: Modifier = Modifier,
) {
    if (!active) return

    var waveKey by remember { mutableIntStateOf(0) }
    LaunchedEffect(active) {
        while (true) {
            delay(8_500L)
            waveKey++
        }
    }

    val pulse = rememberInfiniteTransition(label = "aura-working-glow")
    val glowAlpha by pulse.animateFloat(
        initialValue = if (darkTheme) 0.05f else 0.04f,
        targetValue = if (darkTheme) 0.13f else 0.10f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2_400, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "glow-alpha",
    )

    val palette = remember(darkTheme) {
        if (darkTheme) {
            listOf(0x8838BDF8.toInt(), 0x88818CF8.toInt(), 0x88A78BFA.toInt(), 0x7734D399.toInt())
        } else {
            listOf(0x660284C7.toInt(), 0x666366F1.toInt(), 0x667C3AED.toInt(), 0x66059669.toInt())
        }
    }

    val parties = remember(waveKey, palette) {
        val bottomAurora = Party(
            speed = 0.4f,
            maxSpeed = 2.8f,
            damping = 0.96f,
            angle = Angle.TOP,
            spread = 70,
            colors = palette,
            shapes = listOf(Shape.Circle),
            size = listOf(Size(4), Size(6)),
            timeToLive = 2_600L,
            fadeOutEnabled = true,
            rotation = Rotation.disabled(),
            position = Position.Relative(0.0, 0.96).between(Position.Relative(1.0, 1.0)),
            emitter = Emitter(duration = 9_000L, TimeUnit.MILLISECONDS).perSecond(14),
        )
        val topStardust = Party(
            speed = 0.3f,
            maxSpeed = 2.0f,
            damping = 0.97f,
            angle = Angle.BOTTOM,
            spread = 80,
            colors = palette,
            shapes = listOf(Shape.Circle),
            size = listOf(Size(4), Size(5)),
            timeToLive = 2_600L,
            fadeOutEnabled = true,
            rotation = Rotation.disabled(),
            position = Position.Relative(0.0, 0.04).between(Position.Relative(1.0, 0.08)),
            emitter = Emitter(duration = 9_000L, TimeUnit.MILLISECONDS).perSecond(8),
        )
        listOf(bottomAurora, topStardust)
    }

    Box(modifier = modifier) {
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to Color(0xFF38BDF8).copy(alpha = glowAlpha),
                        0.28f to Color.Transparent,
                        0.72f to Color.Transparent,
                        1f to Color(0xFF818CF8).copy(alpha = glowAlpha),
                    ),
                ),
        )
        KonfettiView(
            modifier = Modifier
                .fillMaxSize()
                .testTag("working-particles"),
            parties = parties,
        )
    }
}
