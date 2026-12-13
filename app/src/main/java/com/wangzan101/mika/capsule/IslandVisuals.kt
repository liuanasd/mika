package com.wangzan101.mika.capsule

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.CornerRadius
import com.wangzan101.mika.ui.components.ambientPhase
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wangzan101.mika.ui.theme.MikaTheme
import kotlin.math.abs

internal object IslandInk {
    val blue = Color(0xff73b9ff)
    val cyan = Color(0xff53dffb)
    val white = Color(0xfff5f8ff)
    val faint = Color(0xffb7c1d0)
    val coral = Color(0xffff8185)
    val gold = Color(0xffffca6f)
    val mint = Color(0xff64efb1)
    val silver = Color(0xffd1d9e6)
}

/** One clock for this small surface, observed only in the draw pass. No frames while held. */
@Composable
internal fun islandMotion(running: Boolean): State<Float>? = ambientPhase(running)

/** Animated size keeps its current velocity when the user changes direction.
 * Blur belongs to our layer only, never to the app below the island. */
@Composable
internal fun Modifier.islandSpring(open: Boolean, ambient: Boolean = false, voice: Boolean = false): Modifier {
    val surface = islandFrameRate(open, ambient, voice)
    if (MikaTheme.reduceMotion) return surface
    val phase = animateFloatAsState(if (open) 1f else 0f,
        spring(dampingRatio = .91f, stiffness = 780f), label = "island-shape")
    return surface.graphicsLayer {
        val crossing = (1f - abs(phase.value * 2f - 1f)).coerceIn(0f, 1f)
        alpha = 1f - .09f * crossing
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            val blur = 1.1.dp.toPx() * crossing
            renderEffect = if (blur > .25f) BlurEffect(blur, blur, TileMode.Decal) else null
        }
    }.animateContentSize(spring(dampingRatio = .94f, stiffness = 830f), alignment = Alignment.TopCenter)
}

/** Translucent matte layers, without sampling, copying or blurring private windows. */
internal fun Modifier.islandGlass(accent: Color, compact: Boolean, phase: State<Float>? = null): Modifier {
    val shape = RoundedCornerShape(if (compact) 26.dp else 23.dp)
    return clip(shape)
        .background(Brush.verticalGradient(listOf(Color(0xf5141921), Color(0xf5090c11))))
        .background(Brush.linearGradient(listOf(accent.copy(.075f), Color.Transparent, accent.copy(.045f))))
        .border(1.dp, Brush.linearGradient(listOf(
            accent.copy(if (compact) .31f else .49f), Color.White.copy(.12f), accent.copy(.34f)
        )), shape)
        .then(if (phase == null) Modifier else Modifier.drawWithCache {
            val radius = (if (compact) 26.dp else 23.dp).toPx()
            val stroke = Stroke(1.4.dp.toPx())
            onDrawBehind {
                val strength = .10f + .2f * (1f - abs(phase.value * 2f - 1f))
                drawRoundRect(accent.copy(alpha = strength), cornerRadius = CornerRadius(radius, radius), style = stroke)
            }
        })
}

@Composable
internal fun IslandPulse(tone: Color, motion: State<Float>?, paired: Boolean = false) {
    Canvas(Modifier.size(19.dp)) {
        val pulse = motion?.let { 1f - abs(it.value * 2f - 1f) } ?: .5f
        drawCircle(tone.copy(alpha = .24f - .13f * pulse), (6f + 3f * pulse).dp.toPx())
        if (!paired) drawCircle(tone, (3.5f + pulse * .6f).dp.toPx())
        else {
            val angle = (motion?.value ?: 0f) * 2f * kotlin.math.PI.toFloat()
            val offset = Offset(kotlin.math.cos(angle), kotlin.math.sin(angle)) * 4.6.dp.toPx()
            drawCircle(tone, 2.6.dp.toPx(), center + offset)
            drawCircle(IslandInk.silver, 2.3.dp.toPx(), center - offset)
        }
    }
}

/** Shimmer is masked to glyphs, never an opaque white stripe over the card. */
internal fun Modifier.islandSweep(motion: State<Float>?, ink: Color, text: Boolean): Modifier {
    if (motion == null) return this
    val layer = if (text) graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen } else this
    return layer.drawWithCache {
        val width = size.width.coerceAtLeast(1f)
        val flare = Brush.horizontalGradient(
            listOf(ink.copy(alpha = 0f), ink, ink.copy(alpha = 0f)), width * .26f, width * .74f
        )
        onDrawWithContent {
            drawContent()
            translate(left = (motion.value * 1.5f - .75f) * width) {
                drawRect(flare, blendMode = if (text) BlendMode.SrcAtop else BlendMode.SrcOver)
            }
        }
    }
}

@Composable
internal fun IslandLight(tone: Color, motion: State<Float>?) {
    Spacer(Modifier.fillMaxWidth().height(2.dp).clip(RoundedCornerShape(1.dp))
        .background(tone.copy(alpha = .25f))
        .islandSweep(motion, tone, text = false))
}

@Composable
internal fun IslandButton(
    title: String,
    modifier: Modifier = Modifier,
    tint: Color = IslandInk.white,
    icon: ImageVector? = null,
    fill: Color = Color.White.copy(alpha = .09f),
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier.heightIn(min = 44.dp).clip(shape).background(fill)
            .border(.75.dp, tint.copy(alpha = .24f), shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 3.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (icon != null) Icon(icon, null, Modifier.size(17.dp), tint = tint)
        Text(title, color = tint, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center,
            fontSize = 12.sp, lineHeight = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
