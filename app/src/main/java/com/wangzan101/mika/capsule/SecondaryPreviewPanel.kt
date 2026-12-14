package com.wangzan101.mika.capsule

import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.wangzan101.mika.cloud.SecondarySession
import com.wangzan101.mika.ui.theme.MikaTheme
import kotlin.math.abs

@Composable
internal fun SecondaryIndicator(motion: State<Float>?) {
    val active by SecondarySession.active.collectAsState()
    if (!active) return
    Canvas(Modifier.size(16.dp).semantics { contentDescription = "副屏运行中" }) {
        val t = motion?.let { 1f - abs(2f * it.value - 1f) } ?: .5f
        drawCircle(IslandInk.cyan.copy(.15f + .12f*t), (5f + 2f*t).dp.toPx())
        drawCircle(IslandInk.cyan, 3.dp.toPx())
    }
}

/** A fold revokes the binding in the input callback itself, rather than waiting
 * for the end of a size animation or a delayed SurfaceDestroyed callback. */
private class PreviewBinding : SurfaceHolder.Callback {
    private var active = true
    private var bound: Surface? = null
    override fun surfaceCreated(holder: SurfaceHolder) = Unit
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (!active) return
        val next = holder.surface
        if (width <= 0 || height <= 0 || !next.isValid) {
            detach()
            return
        }
        if (bound !== next) detach()
        bound = next
        SecondarySession.bindPreview(next)
    }
    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (bound === holder.surface) detach()
    }
    fun close() {
        active = false
        detach()
    }
    private fun detach() {
        bound?.let { SecondarySession.unbindPreview(it) }
        bound = null
    }
}

/** Never attach a view by default. Leaving the expanded island removes the secure surface. */
@Composable
internal fun SecondaryPreviewPanel(motion: State<Float>?) {
    val active by SecondarySession.active.collectAsState()
    if (!active) return
    val displayId by ControlBorder.edgeGlowRegistry().activeDisplay.collectAsState()
    // Render inside the secure preview only. A second window on the VD would
    // contaminate its single-window proof; folding must not keep a renderer alive.
    val rim = displayId?.takeIf { it > 0 } ?: return
    var binding by remember(rim) { mutableStateOf<PreviewBinding?>(null) }
    val preview = binding
    val reduced = MikaTheme.reduceMotion
    val container = Modifier.fillMaxWidth()
    Column(if (reduced) container else container.animateContentSize(spring(.91f, 780f))) {
        if (preview != null) {
            DisposableEffect(preview) { onDispose { preview.close() } }
            val shape = RoundedCornerShape(14.dp)
            Box(Modifier.fillMaxWidth().height(180.dp).clip(shape).drawWithContent {
                drawContent()
                if (!ControlBorder.edgeGlowRegistry().isGlowActive(rim)) return@drawWithContent
                val x = (if (reduced) .5f else motion?.value ?: .5f) * size.width
                val line = Brush.linearGradient(listOf(IslandInk.cyan.copy(.38f), Color.White.copy(.76f),
                    IslandInk.cyan.copy(.38f)), Offset(x - size.width, 0f), Offset(x + size.width, size.height))
                val stroke = 1.25.dp.toPx()
                inset(stroke / 2) {
                    val radius = 14.dp.toPx() - stroke / 2
                    drawRoundRect(line, cornerRadius = CornerRadius(radius), style = Stroke(stroke))
                }
            }) {
                AndroidView(factory = { ctx ->
                    SurfaceView(ctx).apply {
                        setSecure(true)
                        isFocusable = false
                        isClickable = false
                        holder.addCallback(preview)
                    }
                }, modifier = Modifier.fillMaxSize())
            }
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (preview != null) "仅显示已核验页面" else "副屏运行中", Modifier.weight(1f),
                color = IslandInk.faint, fontSize = 12.sp)
            Text(if (preview != null) "收起" else "实时看副屏",
                Modifier.clickable {
                    if (preview == null) binding = PreviewBinding()
                    else { preview.close(); binding = null }
                }.padding(horizontal = 9.dp, vertical = 9.dp),
                color = IslandInk.cyan, fontSize = 13.sp)
            Text("切主屏", Modifier.clickable { SecondarySession.requestPrimary() }
                .padding(horizontal = 9.dp, vertical = 9.dp), color = IslandInk.white, fontSize = 13.sp)
        }
    }
}

/** v4.4 C07-2: deterministic preview lifecycle. Default hidden (zero copy / zero
 * polling) while the secondary task keeps running; expand binds the real Surface;
 * collapse unbinds immediately without stopping the task; stop releases everything. */
internal class SecondaryPreviewLifecycle {
    var taskRunning: Boolean = false; private set
    var previewVisible: Boolean = false; private set
    var surfaceAttached: Boolean = false; private set
    var pollingActive: Boolean = false; private set
    var virtualDisplayAllocated: Boolean = false; private set

    fun onTaskStarted() {
        taskRunning = true
        virtualDisplayAllocated = true
        previewVisible = false
        surfaceAttached = false
        pollingActive = false
    }

    fun onExpandPreview() {
        if (!taskRunning) return
        previewVisible = true
        surfaceAttached = true
        pollingActive = false
    }

    fun onCollapsePreview() {
        previewVisible = false
        surfaceAttached = false
        pollingActive = false
    }

    fun onTaskStopped() {
        previewVisible = false
        surfaceAttached = false
        pollingActive = false
        taskRunning = false
        virtualDisplayAllocated = false
    }
}
