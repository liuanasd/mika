package com.wangzan101.mika.cloud

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.voice.MikaHoldToTalk

private val Ink = Color(0xff12161e)
private val Grey = Color(0xff586477)
private val Blue = Color(0xff245dec)
private val SoftBlue = Color(0xffeaf0ff)
private val Round = RoundedCornerShape(24.dp)
private val Examples = listOf("看看手机还剩多少存储", "帮我关掉自动旋转", "去文件管理新建空文件夹")

@Composable
internal fun CanvasTopBar(
    title: String?, ready: Boolean, onMenu: () -> Unit, onStatus: () -> Unit, onNew: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().heightIn(min = 58.dp).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onMenu) { Icon(MikaIcons.Menu, "打开侧边栏", tint = Ink, modifier = Modifier.size(26.dp)) }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            if (title != null) {
                Text(title, Modifier.clip(Round).clickable(role = Role.Button, onClickLabel = "任务详情", onClick = onStatus)
                    .padding(horizontal = 10.dp, vertical = 12.dp),
                    fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Ink,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else {
                val color = if (ready) Color(0xff14804a) else Color(0xff9d5307)
                Row(Modifier.clip(Round).clickable(role = Role.Button, onClickLabel = "查看权限", onClick = onStatus)
                    .padding(vertical = 9.dp).background(color.copy(alpha = .08f), Round)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.size(7.dp).background(color, CircleShape))
                    Spacer(Modifier.width(7.dp))
                    Text(if (ready) "已就绪" else "去开启权限", fontSize = 13.sp,
                        lineHeight = 17.sp, fontWeight = FontWeight.Medium, color = color)
                }
            }
        }
        IconButton(onClick = onNew) {
            Icon(MikaIcons.Plus, "新建任务", tint = Ink,
                modifier = Modifier.size(21.dp).border(1.6.dp, Ink, RoundedCornerShape(5.dp)))
        }
    }
}

@Composable
internal fun CanvasWelcome(enabled: Boolean, onWish: (String) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 22.dp)) {
        val titleSize = when {
            maxWidth < 306.dp -> 25.sp
            maxWidth < 350.dp -> 29.sp
            else -> 33.sp
        }
        val topGap = maxHeight * .19f
        // A scrollable empty state keeps all suggestions reachable above a raised keyboard.
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(topGap))
            Column(Modifier.widthIn(max = 440.dp).fillMaxWidth()) {
                Text("有什么我能帮你的？", color = Ink, fontWeight = FontWeight.Bold, fontSize = titleSize,
                    lineHeight = titleSize * 1.32f, modifier = Modifier.align(Alignment.CenterHorizontally))
                Spacer(Modifier.height(32.dp))
                Examples.forEach { example ->
                    Text(example, color = Ink, fontSize = 16.sp, lineHeight = 22.sp,
                        modifier = Modifier.padding(bottom = 12.dp).clip(Round).background(Color(0xfff3f4f7))
                            .clickable(enabled = enabled, role = Role.Button) { onWish(example) }
                            .padding(horizontal = 17.dp, vertical = 13.dp))
                }
            }
        }
    }
}

@Composable
internal fun CanvasComposer(
    draft: String, editing: Boolean, active: Boolean, stoppable: Boolean, sending: Boolean, canSubmit: Boolean,
    onChange: (String) -> Unit, onUnavailable: () -> Unit, onStop: () -> Unit, onSubmit: () -> Unit,
) {
    val shape = RoundedCornerShape(30.dp)
    val outline = Color(0xffcfddfd)
    Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 14.dp)
        .fillMaxWidth().shadow(9.dp, shape, ambientColor = outline, spotColor = outline)
        .background(Color(0xfffbfcff), shape).border(1.dp, outline, shape)
        .padding(start = 18.dp, end = 5.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically) {
        BasicTextField(draft, onChange, Modifier.weight(1f).heightIn(min = 40.dp).semantics {
            contentDescription = if (active) "补充指令" else "任务要求"
        }, singleLine = true, enabled = editing, textStyle = TextStyle(color = Ink, fontSize = 16.sp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { if (canSubmit) onSubmit() }),
            cursorBrush = SolidColor(Blue), decorationBox = { inner ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (draft.isEmpty()) Text(when {
                        sending -> "正在提交…"
                        active && !editing -> "请查看任务状态"
                        active -> "随时补充一句或改变方向…"
                        else -> "发消息或按住说话…"
                    }, color = Grey, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    inner()
                }
            })
        if (active) {
            IconButton(onClick = onStop, enabled = stoppable) {
                Icon(MikaIcons.Stop, "停止", tint = if (stoppable) Color(0xffdf414e) else Grey,
                    modifier = Modifier.size(36.dp).background(Color(0xffffeef1), CircleShape).padding(4.dp))
            }
        } else {
            MikaHoldToTalk(onText = { onChange(draft + it) }, enabled = editing, tint = Ink,
                requestPermission = true, onUnavailable = onUnavailable)
        }
        IconButton(onClick = onSubmit, enabled = canSubmit, modifier = Modifier.semantics {
            contentDescription = if (active) "发送转向" else "发送"
        }) {
            val colors = if (canSubmit) listOf(Color(0xff579aff), Blue)
                else listOf(Color(0xff96beff), Color(0xff608ff7))
            Canvas(Modifier.size(40.dp).background(Brush.linearGradient(colors), CircleShape).padding(9.dp)) {
                val w = size.width
                val h = size.height
                drawPath(Path().apply {
                    moveTo(.02f * w, .36f * h)
                    lineTo(.97f * w, .09f * h)
                    lineTo(.64f * w, .94f * h)
                    lineTo(.46f * w, .59f * h)
                    lineTo(.81f * w, .24f * h)
                    lineTo(.37f * w, .50f * h)
                    close()
                }, Color.White)
            }
        }
    }
}

@Composable
internal fun CanvasDrawer(onNew: () -> Unit, onSettings: () -> Unit, content: LazyListScope.() -> Unit) {
    Column(Modifier.fillMaxHeight().fillMaxWidth(.75f).background(Color(0xfffafbfc))
        .safeDrawingPadding().padding(horizontal = 16.dp)) {
        Text("Mika", color = Ink, fontSize = 33.sp, lineHeight = 42.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(start = 5.dp, top = 23.dp, bottom = 16.dp))
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(SoftBlue)
            .clickable(role = Role.Button, onClick = onNew).padding(vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
            Icon(MikaIcons.Plus, null, tint = Blue, modifier = Modifier.size(21.dp))
            Spacer(Modifier.width(6.dp))
            Text("新建任务", color = Blue, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        }
        Text("最近", color = Grey, fontSize = 14.sp, modifier = Modifier.padding(start = 8.dp, top = 22.dp, bottom = 8.dp))
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), content = content)
        HorizontalDivider(color = Color(0xffe8ebef))
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClick = onSettings)
            .padding(horizontal = 9.dp, vertical = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(MikaIcons.Shield, null, tint = Grey, modifier = Modifier.size(21.dp))
            Text("权限与设置", color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f).padding(horizontal = 12.dp))
            Icon(MikaIcons.Gear, null, tint = Ink, modifier = Modifier.size(22.dp))
        }
    }
}

@Composable
internal fun CanvasDrawerRow(title: String, current: Boolean = false, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
        .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 9.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(if (current) MikaIcons.Ripple else MikaIcons.Doc, null,
            tint = if (current) Blue else Grey, modifier = Modifier.size(19.dp))
        Text(title, color = if (current) Blue else Ink, fontSize = 16.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 13.dp))
    }
}
