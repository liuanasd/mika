package com.wangzan101.mika.cap.phone.shell

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent

/** The Binder ABI is retained, but every legacy keyguard actuator is permanently disabled. */
@Suppress("UNUSED_PARAMETER")
internal class DeviceUnlockInput(context: Context, private val inject: (InputEvent) -> Boolean,
    injectTo: (InputEvent, Int) -> Boolean, private val command: (List<String>) -> Boolean) {
    private val power = context.getSystemService(PowerManager::class.java)

    @Suppress("DEPRECATION")
    fun wake(): Boolean {
        // WakeLock + ACQUIRE_CAUSES_WAKEUP 是旧式但兼容的亮屏路;注入 KEYCODE_WAKEUP / input keyevent 224 在部分 ROM 上失效(#618)。
        // 这里只负责「尽力唤醒」，是否真亮屏由 DeviceAccess 读系统状态判断。
        val woken = runCatching {
            power.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "mika:wake").acquire(1_000)
        }.isSuccess
        return woken || key(KeyEvent.KEYCODE_WAKEUP, send = inject) || command(listOf("input", "keyevent", "224"))
    }

    fun dismiss(): Boolean = false
    fun reveal(): Boolean = false
    fun tap(x: Int, y: Int): Boolean = false
    fun enter(kind: Int, bytes: ByteArray, clear: Int = 0): Boolean {
        bytes.fill(0)
        return false
    }

    private fun key(code: Int, meta: Int = 0, send: (InputEvent) -> Boolean): Boolean {
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
            InputDevice.SOURCE_KEYBOARD)
        return send(down) && send(KeyEvent.changeAction(down, KeyEvent.ACTION_UP))
    }

}
