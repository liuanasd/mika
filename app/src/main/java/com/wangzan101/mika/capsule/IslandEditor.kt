package com.wangzan101.mika.capsule

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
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
import com.wangzan101.mika.voice.MikaHoldToTalk

/** Draft is volatile, scoped to the live task/revision by the caller. No Activity launch.
 * Dictation and chips edit the same draft; only an explicit Send requests a revision. */
@Composable
internal fun IslandEditor(onSend: (String) -> Boolean) {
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
        if (CloudApi.validIntent(text) && onSend(text)) {
            keyboard?.hide()
        } else {
            notice = "未发送，请检查文字或当前任务状态。"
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
                .semantics { contentDescription = "追加本次任务的新指令" }.padding(4.dp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { submit() }),
            textStyle = TextStyle(color = Color.White, fontSize = 15.sp, lineHeight = 20.sp),
            cursorBrush = SolidColor(IslandInk.blue),
            maxLines = 3,
            decorationBox = { field ->
                Box(Modifier.fillMaxWidth()) {
                    if (draft.text.isEmpty()) {
                        Text("随时补充一句或改变方向…", color = IslandInk.faint, fontSize = 14.sp)
                    }
                    field()
                }
            },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically) {
            MikaHoldToTalk(
                onText = ::insert, tint = Color.White, requestPermission = false,
                onUnavailable = { notice = "本机听写暂不可用，请在主屏检查语音权限或直接打字。" },
            )
            IslandButton("发送转向", Modifier.widthIn(min = 84.dp), fill = Color(0xff286fee), onClick = ::submit)
        }
    }
    if (notice.isNotBlank()) Text(notice, color = IslandInk.gold, fontSize = 12.sp, lineHeight = 17.sp)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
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
