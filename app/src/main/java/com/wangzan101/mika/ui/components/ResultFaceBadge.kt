package com.wangzan101.mika.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * 纯 Jetpack Compose 矢量表情微动效组件（零外部动画资源包）：
 * - [success] = true：微笑矢量图标；[success] = false：轻蹙眉/失落矢量哭脸图标；
 * - 使用 [Spring.DampingRatioMediumBouncy] + [Spring.StiffnessMediumLow] 实现 `0f -> ~1.15f -> 1.0f` 弹性放大与淡入（约 350ms）。
 */
@Composable
fun ResultFaceBadge(
    success: Boolean,
    modifier: Modifier = Modifier,
    size: Dp = 20.dp,
    tint: Color = if (success) Color.White else Color(0xFFE5484D),
    fillColor: Color = tint.copy(alpha = 0.16f),
    animKey: Any? = success,
    reduceMotion: Boolean = false,
) {
    val scale = remember(animKey) { Animatable(if (reduceMotion) 1f else 0f) }
    val alpha = remember(animKey) { Animatable(if (reduceMotion) 1f else 0f) }

    LaunchedEffect(animKey, reduceMotion) {
        if (reduceMotion) {
            scale.snapTo(1f)
            alpha.snapTo(1f)
        } else {
            scale.snapTo(0f)
            alpha.snapTo(0f)
            launch {
                alpha.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = 220),
                )
            }
            scale.animateTo(
                targetValue = 1f,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioMediumBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
            )
        }
    }

    Canvas(
        modifier = modifier
            .size(size)
            .testTag(if (success) "result-face-smile" else "result-face-sad")
            .graphicsLayer {
                val s = scale.value
                scaleX = s
                scaleY = s
                this.alpha = alpha.value
            },
    ) {
        val w = this.size.width
        val h = this.size.height
        val radius = minOf(w, h) * 0.45f
        val stroke = (minOf(w, h) * 0.095f).coerceAtLeast(1.4f)
        val cx = w * 0.5f
        val cy = h * 0.5f

        drawCircle(
            color = fillColor,
            radius = radius,
            center = Offset(cx, cy),
        )
        drawCircle(
            color = tint,
            radius = radius,
            center = Offset(cx, cy),
            style = Stroke(width = stroke),
        )

        val eyeRadius = stroke * 0.62f
        val eyeY = cy - radius * 0.16f
        val eyeDx = radius * 0.34f
        drawCircle(color = tint, radius = eyeRadius, center = Offset(cx - eyeDx, eyeY))
        drawCircle(color = tint, radius = eyeRadius, center = Offset(cx + eyeDx, eyeY))

        val mouthW = radius * 0.72f
        val mouthH = radius * 0.48f
        if (success) {
            drawArc(
                color = tint,
                startAngle = 20f,
                sweepAngle = 140f,
                useCenter = false,
                topLeft = Offset(cx - mouthW * 0.5f, cy - mouthH * 0.25f),
                size = Size(mouthW, mouthH),
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
        } else {
            drawArc(
                color = tint,
                startAngle = 200f,
                sweepAngle = 140f,
                useCenter = false,
                topLeft = Offset(cx - mouthW * 0.5f, cy + mouthH * 0.22f),
                size = Size(mouthW, mouthH),
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
            // 右眼角微泪滴点缀
            drawCircle(
                color = tint.copy(alpha = 0.85f),
                radius = eyeRadius * 0.72f,
                center = Offset(cx + eyeDx + stroke * 0.2f, eyeY + radius * 0.30f),
            )
        }
    }
}
