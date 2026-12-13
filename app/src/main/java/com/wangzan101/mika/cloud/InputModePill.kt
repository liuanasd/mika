package com.wangzan101.mika.cloud

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Both surfaces observe the live controller, never separate remembered choices. */
@Composable
internal fun InputModePill(controller: V2PlanController, dark: Boolean, modifier: Modifier = Modifier) {
    val selected by controller.selection.collectAsState()
    val track = if (dark) Color.White.copy(.08f) else Color(0xfff2f4f7)
    val ink = if (dark) Color(0xffbfc8d9) else Color(0xff596273)
    val primary = if (dark) Color(0xffd8edff) else Color(0xff205bcd)
    val fill = if (dark) Color(0xff29425f) else Color.White
    Row(modifier.selectableGroup().clip(CircleShape).background(track).padding(3.dp)) {
        InputMode.entries.forEach { mode ->
            val on = selected.mode == mode
            Text(mode.label, color = if (on) primary else ink, maxLines = 1, fontSize = 13.sp,
                lineHeight = 18.sp, textAlign = TextAlign.Center,
                fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                modifier = Modifier.sizeIn(minWidth = 58.dp).clip(CircleShape)
                    .background(if (on) fill else Color.Transparent)
                    .selectable(selected = on, role = Role.RadioButton) { controller.selectMode(mode) }
                    .padding(horizontal = 10.dp, vertical = 8.dp))
        }
    }
}
