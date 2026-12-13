package com.wangzan101.mika.capsule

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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.wangzan101.mika.cloud.SecondarySession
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

/** Never attach a view by default. Leaving the expanded island removes the secure surface. */
@Composable
internal fun SecondaryPreviewPanel(motion: State<Float>?) {
    val active by SecondarySession.active.collectAsState()
    if (!active) return
    var open by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().animateContentSize(spring(.86f, 450f))) {
        if (open) {
            val shape = RoundedCornerShape(14.dp)
            Box(Modifier.fillMaxWidth().height(180.dp).clip(shape).drawWithContent {
                drawContent()
                val x = (motion?.value ?: .5f) * size.width
                val line = Brush.linearGradient(listOf(IslandInk.cyan.copy(.38f), Color.White.copy(.76f),
                    IslandInk.cyan.copy(.38f)), Offset(x - size.width, 0f), Offset(x + size.width, size.height))
                drawRoundRect(line, cornerRadius = CornerRadius(14.dp.toPx()), style = Stroke(1.25.dp.toPx()))
            }) {
                AndroidView(factory = { ctx ->
                    SurfaceView(ctx).apply {
                        setSecure(true)
                        isFocusable = false
                        isClickable = false
                        holder.addCallback(object : SurfaceHolder.Callback {
                            override fun surfaceCreated(holder: SurfaceHolder) = Unit
                            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                                if (width > 0 && height > 0) SecondarySession.bindPreview(holder.surface)
                            }
                            override fun surfaceDestroyed(holder: SurfaceHolder) {
                                SecondarySession.unbindPreview(holder.surface)
                            }
                        })
                    }
                }, modifier = Modifier.fillMaxSize())
            }
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (open) "仅显示已核验页面" else "副屏运行中", Modifier.weight(1f),
                color = IslandInk.faint, fontSize = 12.sp)
            Text(if (open) "收起" else "实时看副屏",
                Modifier.clickable { open = !open }.padding(horizontal = 9.dp, vertical = 9.dp),
                color = IslandInk.cyan, fontSize = 13.sp)
            Text("切主屏", Modifier.clickable { SecondarySession.requestPrimary() }
                .padding(horizontal = 9.dp, vertical = 9.dp), color = IslandInk.white, fontSize = 13.sp)
        }
    }
}
