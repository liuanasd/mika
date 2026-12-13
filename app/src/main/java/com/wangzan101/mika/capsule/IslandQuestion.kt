package com.wangzan101.mika.capsule

import android.graphics.BitmapFactory
import android.graphics.Rect
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wangzan101.mika.cloud.V33Visual
import com.wangzan101.mika.ui.theme.MikaIcons
import kotlin.math.ceil
import kotlin.math.floor

/** Transparent live selector: no image is requested until a valid physical
 * rectangle is released. A tiny, cancelled or multi-pointer drag never
 * turns into a whole-screen capture. */
@Composable
internal fun IslandSelection(tools: IslandTools, close: () -> Unit) {
    val limits = tools.selectionBounds ?: return
    var origin by remember { mutableStateOf<Offset?>(null) }
    var drag by remember { mutableStateOf<Rect?>(null) }
    Box(Modifier.fillMaxSize()
        .onGloballyPositioned { origin = it.positionOnScreen() }) {
        Canvas(Modifier.fillMaxSize().pointerInput(limits) {
            awaitEachGesture {
                val down = awaitFirstDown()
                down.consume()
                val ref = origin ?: return@awaitEachGesture
                val from = down.position + ref
                if (!from.x.isFinite() || !from.y.isFinite() || !limits.contains(from.x.toInt(), from.y.toInt()))
                    return@awaitEachGesture
                try {
                    while (true) {
                        val point = awaitPointerEvent().changes.singleOrNull() ?: break
                        if (point.id != down.id || point.isConsumed || ref != origin) break
                        val to = point.position + ref
                        if (!to.x.isFinite() || !to.y.isFinite()) break
                        point.consume()
                        // Round inward. Never include pixels outside the selected bounds.
                        val box = Rect(
                            maxOf(limits.left, ceil(minOf(from.x, to.x)).toInt()),
                            maxOf(limits.top, ceil(minOf(from.y, to.y)).toInt()),
                            minOf(limits.right, floor(maxOf(from.x, to.x)).toInt()),
                            minOf(limits.bottom, floor(maxOf(from.y, to.y)).toInt()),
                        )
                        drag = box
                        if (!point.pressed) { tools.select(box); break }
                    }
                } finally { drag = null }
            }
        }) {
            val shade = Color.Black.copy(alpha = .49f)
            val rect = drag
            val ref = origin
            if (rect == null || ref == null || rect.isEmpty) {
                drawRect(shade)
            } else {
                val x = (rect.left - ref.x).coerceIn(0f, size.width)
                val y = (rect.top - ref.y).coerceIn(0f, size.height)
                val right = (rect.right - ref.x).coerceIn(x, size.width)
                val bottom = (rect.bottom - ref.y).coerceIn(y, size.height)
                drawRect(shade, size = Size(size.width, y))
                drawRect(shade, Offset(0f, bottom), Size(size.width, size.height - bottom))
                drawRect(shade, Offset(0f, y), Size(x, bottom - y))
                drawRect(shade, Offset(right, y), Size(size.width - right, bottom - y))
                drawRect(IslandInk.blue, Offset(x, y), Size(right - x, bottom - y), style = Stroke(2.dp.toPx()))
                for (px in listOf(x, right)) for (py in listOf(y, bottom)) {
                    drawCircle(IslandInk.blue, 5.dp.toPx(), Offset(px, py))
                    drawCircle(Color.White, 3.dp.toPx(), Offset(px, py))
                }
            }
        }
        if (drag == null) {
            val inset = with(LocalDensity.current) { limits.top.toDp() }
            Row(Modifier.align(Alignment.TopCenter).padding(top = inset + 8.dp)
                .islandGlass(IslandInk.blue, compact = true).padding(start = 16.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(tools.notice.ifBlank { "拖动框选 · 松手预览" },
                    color = IslandInk.white, fontSize = 14.sp)
                Spacer(Modifier.width(10.dp))
                IslandButton("取消", Modifier.width(60.dp), onClick = close)
            }
        }
    }
}

@Composable
internal fun IslandQuestion(tools: IslandTools, geometry: IslandGeometry, close: () -> Unit) {
    val preview = tools.preview
    val keyboard = LocalSoftwareKeyboardController.current
    Column(Modifier.width(minOf(386f, geometry.available).dp).heightIn(max = geometry.maxHeight.dp)
        .islandGlass(IslandInk.blue, compact = false)
        .islandFrameRate(open = true, ambient = tools.waiting, voice = tools.listening)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 46.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                Icon(MikaIcons.Camera, null, Modifier.size(18.dp), tint = IslandInk.blue)
                Spacer(Modifier.width(5.dp))
                Text("问这一屏", fontWeight = FontWeight.SemiBold, color = IslandInk.white,
                    fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(geometry.cameraGap.dp))
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                IslandButton("关闭", Modifier.width(55.dp)) { keyboard?.hide(); close() }
            }
        }
        IslandWave(tools)
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
            .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp)) {
            when {
                tools.waiting -> {
                    Text("正在核对当前页面…", color = IslandInk.faint, fontSize = 13.sp, lineHeight = 18.sp)
                    IslandLight(IslandInk.blue, islandMotion(true))
                }
                preview != null -> {
                    ScreenPreview(preview)
                    IslandEditor(tools, onSend = tools::submitQuestion, mode = EditorMode.Question)
                }
                tools.answer.isNotEmpty() -> Text(tools.answer, color = IslandInk.white,
                    fontSize = 15.sp, lineHeight = 22.sp)
            }
        }
    }
}

/** Preview is decoded from the very same redacted projection that is eligible
 * for submission. No bitmap of the source surface is ever owned by Compose. */
@Composable
private fun ScreenPreview(result: V33Visual.Result) {
    val thumbnail = remember(result) {
        result.image?.let { bytes ->
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = 4 })
        }
    }
    DisposableEffect(thumbnail) { onDispose { thumbnail?.recycle() } }
    Row(Modifier.fillMaxWidth().background(Color.White.copy(.08f), RoundedCornerShape(13.dp)).padding(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (thumbnail != null) {
            Image(thumbnail.asImageBitmap(), "脱敏画面预览", Modifier.size(width = 72.dp, height = 78.dp))
            Spacer(Modifier.width(10.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(if (thumbnail == null) "本机识别 · 文字预览" else "脱敏预览 · 仅用于本次提问",
                color = IslandInk.blue, fontSize = 12.sp)
            Text(result.lines.take(8).joinToString(" · ") { it.text }, color = IslandInk.white, fontSize = 13.sp,
                lineHeight = 18.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
    }
}
