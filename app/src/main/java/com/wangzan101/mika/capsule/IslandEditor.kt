package com.wangzan101.mika.capsule

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wangzan101.mika.core.cloud.CloudApi
import com.wangzan101.mika.ui.theme.MikaIcons

internal enum class EditorMode { Steer, New, Question }

/** Draft is volatile, scoped to the live task/revision by the caller. No Activity launch.
 * Dictation and chips edit the same draft; only an explicit Send requests a revision. */
@Composable
internal fun IslandEditor(
    tools: IslandTools, onSend: (String) -> Boolean,
    onQueue: ((String) -> Boolean)? = null, mode: EditorMode = EditorMode.Steer,
) {
    var next by remember { mutableStateOf(false) }
    val hint = when {
        mode == EditorMode.Question -> "关于这一屏，想问什么？"
        mode == EditorMode.New -> "有什么我能帮你的？"
        next -> "当前任务完成后，要做什么？"
        else -> "随时补充一句或改变方向…"
    }
    val action = when {
        mode == EditorMode.Question -> "发送提问"
        mode == EditorMode.New -> "发送"
        next -> "加入队列"
        else -> "发送转向"
    }
    var draft by remember { mutableStateOf(TextFieldValue()) }
    var notice by remember { mutableStateOf("") }
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    fun insert(text: String) {
        val combined = listOf(draft.text.trimEnd(), text).filter(String::isNotBlank).joinToString("，")
        draft = TextFieldValue(combined, TextRange(combined.length))
        notice = ""
        focus.requestFocus()
    }
    fun submit() {
        val text = draft.text.trim()
        if (!tools.listening && CloudApi.validIntent(text) &&
            (if (next) onQueue?.invoke(text) == true else onSend(text))) {
            keyboard?.hide()
        } else {
            notice = if (next) "未排入，请检查队列或当前任务状态。" else "未发送，请检查文字或当前任务状态。"
        }
    }

    if (onQueue != null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("交给当前任务（转向）", "排下一件事（排队）").forEachIndexed { index, title ->
            val selected = next == (index == 1)
            IslandButton(title, Modifier.weight(1f),
                tint = if (selected) IslandInk.blue else IslandInk.silver,
                fill = if (selected) IslandInk.blue.copy(.17f) else Color.White.copy(.06f)) {
                if (!tools.listening) { next = index == 1; notice = "" }
            }
        }
    }
    val shape = RoundedCornerShape(15.dp)
    Column(Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(
        Color.White.copy(.125f), Color.White.copy(.07f)
    )), shape).border(1.dp, IslandInk.blue.copy(.48f), shape).padding(8.dp)) {
        BasicTextField(
            value = draft,
            onValueChange = { draft = it; notice = "" },
            modifier = Modifier.fillMaxWidth().focusRequester(focus)
                .semantics { contentDescription = hint }.padding(4.dp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { submit() }),
            textStyle = TextStyle(color = Color.White, fontSize = 15.sp, lineHeight = 20.sp),
            cursorBrush = SolidColor(IslandInk.blue),
            maxLines = 3,
            decorationBox = { field ->
                Box(Modifier.fillMaxWidth()) {
                    if (draft.text.isEmpty()) {
                        Text(hint, color = IslandInk.faint, fontSize = 14.sp)
                    }
                    field()
                }
            },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically) {
            if (mode != EditorMode.Question) {
                IslandAskButton(tools)
                Spacer(Modifier.weight(1f))
            }
            if (tools.voiceEnabled) Box(Modifier.size(46.dp)
                .semantics { contentDescription = "长按本机听写" }
                .islandPress(tools, "长按听写", { notice = "长按说话，松手填入" }, insert = ::insert),
                contentAlignment = Alignment.Center) {
                Icon(MikaIcons.Mic, null, Modifier.size(20.dp), tint = IslandInk.white)
            }
            IslandButton(action, Modifier.widthIn(min = 84.dp), fill = Color(0xff286fee), onClick = ::submit)
        }
    }
    if (notice.isNotBlank()) Text(notice, color = IslandInk.gold, fontSize = 12.sp, lineHeight = 17.sp)
    if (mode == EditorMode.Steer && !next) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("只看不改", "换个路径", "先查一下").forEach { phrase ->
            IslandButton(phrase, Modifier.weight(1f)) { insert(phrase) }
        }
    }
    LaunchedEffect(focus) {
        withFrameNanos { }
        focus.requestFocus()
        keyboard?.show()
    }
}
