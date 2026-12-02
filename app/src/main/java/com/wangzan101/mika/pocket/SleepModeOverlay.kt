package com.wangzan101.mika.pocket

import android.accessibilityservice.AccessibilityService
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wangzan101.mika.browser.ui.findActivity
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.settings.FeatureFlags

/**
 * OLED 纯黑睡眠挂机幕布：
 * - 将窗口亮度压至最低 (0.01f) 并全屏铺纯黑 (#000000)，AMOLED 屏幕近乎零发光、零误触；
 * - 配合虚拟屏保活与 CPU 唤醒锁让 AI 持续后台操作手机 App；
 * - 双击任意位置立即退出睡眠挂机；开启「完活自动锁屏」后任务全部结束自动退出并锁屏息屏。
 */
@Composable
fun SleepModeCurtain(
    activeTaskCount: Int,
    onExit: () -> Unit,
) {
    val context = LocalContext.current
    val flags = remember(context) { FeatureFlags.get(context) }
    var autoLock by remember { mutableStateOf(flags.sleepAutoLock()) }
    var allowScreenOff by remember { mutableStateOf(flags.screenOffVirtualDisplay()) }
    var sawActiveTask by remember { mutableStateOf(activeTaskCount > 0) }

    LaunchedEffect(activeTaskCount, autoLock) {
        if (activeTaskCount > 0) {
            sawActiveTask = true
        } else if (sawActiveTask && autoLock) {
            onExit()
            ScreenAccessibility.instance.value?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
        }
    }

    DisposableEffect(context) {
        val window = context.findActivity()?.window
        val prevBrightness = window?.attributes?.screenBrightness ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        val prevKeepOn = window != null && (window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
        if (window != null) {
            val lp = window.attributes
            lp.screenBrightness = 0.01f
            window.attributes = lp
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            if (window != null) {
                val lp = window.attributes
                lp.screenBrightness = prevBrightness
                window.attributes = lp
                if (!prevKeepOn) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    val dimText = Color(0xFF5A5A5A)
    val dimSub = Color(0xFF3E3E3E)
    val dimPill = Color(0xFF141414)
    val dimPillOn = Color(0xFF1D2922)

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = { onExit() })
            }
            .testTag("sleep-mode-curtain"),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(horizontal = 32.dp),
        ) {
            Text(
                text = if (activeTaskCount > 0) "睡眠挂机运行中 · $activeTaskCount 个任务" else "睡眠挂机待命中",
                color = dimText,
                fontSize = 16.sp,
            )
            Text(
                text = "OLED 纯黑省电防误触 · AI 正在虚拟屏操作手机",
                color = dimSub,
                fontSize = 12.sp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(if (autoLock) dimPillOn else dimPill)
                        .clickable {
                            autoLock = !autoLock
                            flags.setSleepAutoLock(autoLock)
                        }
                        .padding(horizontal = 12.dp, vertical = 7.dp)
                        .testTag("sleep-toggle-autolock"),
                ) {
                    Text(
                        if (autoLock) "完活自动锁屏：开" else "完活自动锁屏：关",
                        color = dimText,
                        fontSize = 12.sp,
                    )
                }
                Box(
                    Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(if (allowScreenOff) dimPillOn else dimPill)
                        .clickable {
                            allowScreenOff = !allowScreenOff
                            flags.setScreenOffVirtualDisplay(allowScreenOff)
                        }
                        .padding(horizontal = 12.dp, vertical = 7.dp)
                        .testTag("sleep-toggle-screenoff"),
                ) {
                    Text(
                        if (allowScreenOff) "息屏虚拟屏直跑：开" else "息屏虚拟屏直跑：关",
                        color = dimText,
                        fontSize = 12.sp,
                    )
                }
            }
            Text(
                text = "双击屏幕退出睡眠挂机",
                color = dimSub,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 18.dp),
            )
        }
    }
}
