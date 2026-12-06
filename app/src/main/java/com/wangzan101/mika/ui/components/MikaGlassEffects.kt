package com.wangzan101.mika.ui.components

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.ui.theme.MikaShapes
import com.wangzan101.mika.ui.theme.MikaTheme
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource

/**
 * 全局共享的 Haze 实时模糊上下文；在页面根部通过 [hazeGlassSource] 挂载后，
 * 顶部状态提示栏、`/` 快捷菜单及悬浮层均可通过 [mikaFrostedGlass] 复用 GPU 实时背景模糊。
 * Android 10–11（API 29–30）无原生 RenderEffect 时自动平滑降级为半透明高质感磨砂层。
 */
val LocalMikaHazeState = staticCompositionLocalOf<HazeState?> { null }

@Composable
fun rememberMikaHazeState(): HazeState = remember { HazeState() }

fun Modifier.hazeGlassSource(state: HazeState?): Modifier =
    if (state == null) this else this.hazeSource(state = state)

@Composable
fun Modifier.mikaFrostedGlass(
    state: HazeState? = LocalMikaHazeState.current,
    shape: Shape = MikaShapes.Pill,
    tintColor: Color = MikaTheme.colors.surface,
    edgeColor: Color = MikaTheme.colors.glassEdge,
    blurRadius: Dp = 20.dp,
    fallbackAlpha: Float = 0.92f,
): Modifier {
    val c = MikaTheme.colors
    val clipped = this.floatShadow(c, shape).clip(shape)
    return if (state != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val style = HazeStyle(
            backgroundColor = tintColor,
            tint = HazeTint(tintColor.copy(alpha = 0.72f)),
            blurRadius = blurRadius,
        )
        clipped
            .hazeEffect(state = state, style = style)
            .border(0.6.dp, edgeColor, shape)
    } else {
        clipped
            .background(tintColor.copy(alpha = fallbackAlpha), shape)
            .border(0.6.dp, edgeColor, shape)
    }
}
