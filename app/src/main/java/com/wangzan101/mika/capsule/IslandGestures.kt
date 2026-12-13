package com.wangzan101.mika.capsule

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wangzan101.mika.cloud.InputModePill
import com.wangzan101.mika.ui.theme.MikaIcons
import kotlin.math.abs

/** Only a real single-finger hold followed by release can send. Consumed
 * taps (e.g. Stop), drag-away, cancellation and a detached view cannot. */
@Composable
internal fun Modifier.islandPress(
    tools: IslandTools,
    label: String,
    onTap: () -> Unit,
    allowVoice: Boolean = true,
    insert: ((String) -> Unit)? = null,
): Modifier {
    if (!allowVoice || !tools.voiceEnabled)
        return clickable(role = Role.Button, onClickLabel = label, onClick = onTap)
    val click by rememberUpdatedState(onTap)
    val into by rememberUpdatedState(insert)
    val keyboard = LocalSoftwareKeyboardController.current
    return semantics {
        role = Role.Button
        onClick(label) { click(); true }
    }.pointerInput(tools) {
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            val tap = withTimeoutOrNull<Boolean>(viewConfiguration.longPressTimeoutMillis) {
                var done: Boolean? = null
                while (done == null) {
                    val event = awaitPointerEvent()
                    val finger = event.changes.singleOrNull { it.id == down.id }
                    done = when {
                        finger == null || finger.isConsumed || event.changes.size != 1 -> false
                        (finger.position - down.position).getDistance() > viewConfiguration.touchSlop -> false
                        !finger.pressed -> { finger.consume(); true }
                        else -> null
                    }
                }
                done
            }
            if (tap != null) {
                if (tap) click()
                return@awaitEachGesture
            }
            if (tools.listening) return@awaitEachGesture
            keyboard?.hide()
            tools.beginVoice(into)
            var released = false
            try {
                while (tools.listening) {
                    val finger = awaitPointerEvent().changes.singleOrNull() ?: break
                    if (finger.id != down.id || finger.isConsumed) break
                    val delta = finger.position - down.position
                    if (delta.y < -28.dp.toPx() || delta.y > 100.dp.toPx() || abs(delta.x) > 116.dp.toPx()) break
                    finger.consume()
                    if (!finger.pressed) { released = true; break }
                }
            } finally {
                tools.endVoice(released)
            }
        }
    }
}

@Composable
internal fun IslandWave(tools: IslandTools) {
    if (tools.listening) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 9.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Canvas(Modifier.width(42.dp).height(24.dp)) {
                val bars = tools.waveform
                val pitch = size.width / 4
                repeat(4) { i ->
                    val level = bars.getOrNull(i - 4 + bars.size) ?: 0f
                    val half = (size.height * .42f * level).coerceAtLeast(1.dp.toPx())
                    val x = pitch * (i + .5f)
                    drawLine(IslandInk.cyan, Offset(x, center.y - half), Offset(x, center.y + half),
                        strokeWidth = minOf(3.dp.toPx(), pitch * .6f), cap = StrokeCap.Round)
                }
            }
            Text(tools.transcript.ifBlank { if (tools.releasing) "正在识别…" else "请说话…" },
                color = IslandInk.white, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (!tools.releasing) Text(
                if (tools.dictating) "松手填入 · 上滑取消" else "松手发送 · 上滑取消",
                color = IslandInk.faint, fontSize = 12.sp,
            )
        }
    } else if (tools.notice.isNotBlank()) {
        Text(tools.notice, Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            color = IslandInk.gold, fontSize = 13.sp, lineHeight = 18.sp)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun IslandAskButton(tools: IslandTools, modifier: Modifier = Modifier, hint: Boolean = false) {
    val selection by tools.plans.selection.collectAsState()
    if (!selection.mode.permitsDevice) return
    val keyboard = LocalSoftwareKeyboardController.current
    Row(modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(14.dp)).background(Color.White.copy(.09f))
        .combinedClickable(
            role = Role.Button, onClickLabel = "整屏预览", onLongClickLabel = "框选区域",
            onClick = { keyboard?.hide(); tools.beginQuestion(false) },
            onLongClick = { keyboard?.hide(); tools.beginQuestion(true) },
        ).padding(horizontal = 6.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        Icon(MikaIcons.Camera, null, Modifier.size(17.dp), tint = IslandInk.blue)
        Spacer(Modifier.width(4.dp))
        Text(if (hint) "问这一屏 · 长按框选" else "问这一屏", color = IslandInk.white, fontSize = 12.sp)
    }
}

@Composable
internal fun IslandIdle(
    tools: IslandTools, geometry: IslandGeometry, expanded: Boolean,
    onExpand: () -> Unit, onMain: () -> Unit, onClose: () -> Unit,
) {
    val panel = expanded || tools.typing || tools.listening || tools.notice.isNotBlank()
    val next by tools.ready.collectAsState()
    val width = if (panel) 386f else 160f + geometry.cameraGap
    Column(Modifier.heightIn(max = geometry.maxHeight.dp).islandGlass(IslandInk.blue, compact = !panel)
        .islandSpring(panel, voice = tools.listening).width(minOf(geometry.available, width).dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 44.dp)
            .islandPress(tools, if (expanded) "收起" else "展开 Mika",
                if (tools.typing) onClose else onExpand, allowVoice = !tools.typing)
            .padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                IslandPulse(IslandInk.blue, null)
                Text("Mika", color = IslandInk.white, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            }
            Spacer(Modifier.width(geometry.cameraGap.dp))
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End) {
                Text(when {
                    tools.typing -> "取消"
                    tools.listening -> "本机听写"
                    expanded -> "收起"
                    next -> "下一件"
                    else -> "点我即用"
                }, color = IslandInk.silver, fontSize = 12.sp, maxLines = 1)
            }
        }
        IslandWave(tools)
        if (expanded) Column(Modifier.fillMaxWidth().weight(1f, fill = false)
            .verticalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            InputModePill(tools.plans, dark = true, modifier = Modifier.align(Alignment.CenterHorizontally))
            if (tools.typing) {
                IslandEditor(tools, onSend = tools::start, mode = EditorMode.New)
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    IslandAskButton(tools, Modifier.weight(1.35f))
                    if (tools.voiceEnabled) {
                        Column(Modifier.weight(1f).heightIn(min = 44.dp).clip(RoundedCornerShape(14.dp))
                            .background(Color.White.copy(.09f)).semantics { contentDescription = "长按说话" }
                            .islandPress(tools, "打开文字输入", tools::startTyping),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center) {
                            Icon(MikaIcons.Mic, null, Modifier.size(16.dp), tint = IslandInk.blue)
                            Text("按住说", fontSize = 12.sp, color = IslandInk.white)
                        }
                    }
                    IslandButton("打字", Modifier.weight(1f), icon = MikaIcons.Keyboard, onClick = tools::startTyping)
                    IslandButton("回 Mika", Modifier.weight(1f), icon = MikaIcons.Home, onClick = onMain)
                }
                val selection by tools.plans.selection.collectAsState()
                if (selection.mode.permitsDevice) Text("长按「问这一屏」框选区域", color = IslandInk.faint, fontSize = 12.sp)
                if (next) IslandButton("启动下一件", Modifier.fillMaxWidth(), tint = IslandInk.mint, onClick = tools::startNext)
            }
        }
    }
}
