package com.wangzan101.mika.cloud

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.wangzan101.mika.ui.theme.MikaTheme

/** Same appearance (including system and user overrides) as the Activity. */
internal class CanvasColors(val dark: Boolean) {
    val surface = if (dark) Color(0xff111318) else Color(0xffffffff)
    val panel = if (dark) Color(0xff191c23) else Color(0xfffafbfc)
    val ink = if (dark) Color(0xfff1f4fa) else Color(0xff171c25)
    val muted = if (dark) Color(0xffb7c2d2) else Color(0xff586477)
    val divider = if (dark) Color(0xff333b49) else Color(0xffe4e9f0)
    val bubble = if (dark) Color(0xff282c35) else Color(0xfff0f2f6)
    val mist = if (dark) Color(0xff1e222b) else Color(0xfff5f6fa)
    val icon = if (dark) Color(0xff2e394c) else Color(0xffe2ebfb)
    val soft = if (dark) Color(0xff20355b) else Color(0xffeaf0ff)
    val link = if (dark) Color(0xff97baff) else Color(0xff245dec)
    val green = if (dark) Color(0xff76d9a4) else Color(0xff186642)
    val amber = if (dark) Color(0xffffc871) else Color(0xff975004)
    val stroke = if (dark) Color(0xff4d5a70) else Color(0xffd6dfef)
}

private val Day = CanvasColors(false)
private val Night = CanvasColors(true)
internal val canvasColors: CanvasColors @Composable get() = if (MikaTheme.colors.isDark) Night else Day
