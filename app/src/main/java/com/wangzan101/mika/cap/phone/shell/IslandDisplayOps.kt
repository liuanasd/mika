package com.wangzan101.mika.cap.phone.shell

import android.content.ComponentName
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import com.wangzan101.mika.cap.phone.shell.ShellService.Companion.TASK_INFO
import com.wangzan101.mika.cap.phone.shell.ShellService.Companion.VIRTUAL_KEYBOARD
import android.view.Display
import android.view.Surface

private const val PREFIX = "mika-island-"

/**
 * Only the already authenticated Binder caller can reach these methods (ShellService.onTransact).
 * This deliberately does not go through the old AgentDisplay flags. No auto-mirroring, trusted
 * display, secure output, always-unlocked group, forced rotation, global setting or wake command.
 */
internal fun ShellService.createIslandOnly(surface: Surface, width: Int, height: Int, dpi: Int): Int {
    if (Process.myUid() != 2000 || Build.VERSION.SDK_INT < 34 || !surface.isValid ||
        width !in 320..1440 || height !in 320..1440 || dpi !in 120..640 ||
        width.toLong() * height > 1_050_000L) return Display.INVALID_DISPLAY
    return synchronized(displays) {
        if (displays.values.any { it.display?.name?.startsWith(PREFIX) == true })
            return@synchronized Display.INVALID_DISPLAY
        val vd = displayManager.createVirtualDisplay(PREFIX + displaySeq.incrementAndGet(),
            width, height, dpi, surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY) ?: return@synchronized Display.INVALID_DISPLAY
        val id = vd.display?.displayId ?: Display.INVALID_DISPLAY
        if (id <= Display.DEFAULT_DISPLAY || id in displays) {
            vd.release()
            return@synchronized Display.INVALID_DISPLAY
        }
        displays[id] = vd
        id
    }
}

internal fun ShellService.launchIslandOnly(id: Int, pkg: String, launcher: String): Int = synchronized(launchLock) {
    if (Process.myUid() != 2000 || id <= Display.DEFAULT_DISPLAY ||
        synchronized(displays) { displays[id]?.display?.name?.startsWith(PREFIX) } != true ||
        pkg.length !in 3..255 || launcher.length !in 1..512) return@synchronized 1
    val pinned = launchIntent(pkg, myUser)?.component ?: return@synchronized 1
    if (pinned != ComponentName(pkg, launcher) ||
        inUseCode(listOf(pkg), id, myUser) { inUseOnMainScreen(pkg, myUser) } != null) return@synchronized 1
    // Never accept shell syntax, data, extras, arbitrary components, users or implicit intents.
    // Do not replay an ambiguous launch on the real screen.
    if (exec("am", "start", "--user", myUser.toString(), "--display", id.toString(), "-a",
            "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-n",
            pinned.flattenToShortString()) == 0) 0 else 2
}

internal fun ShellService.isIslandDisplay(id: Int): Boolean = synchronized(displays) {
    id > Display.DEFAULT_DISPLAY && displays[id]?.display?.name?.startsWith(PREFIX) == true
}

/** A non-targeted key could follow the owner's primary focus. A helper without this
 * transaction is deliberately not allowed to use the older generic key method. */
internal fun ShellService.backIslandOnly(id: Int, taskId: Int, pkg: String, uid: Int): Boolean =
    synchronized(launchLock) {
        val expected = IslandBackPolicy.Binding(id, taskId, pkg, uid)
        IslandBackPolicy.deliver(expected, read = read@{
            if (Process.myUid() != 2000 || Build.VERSION.SDK_INT < 34 ||
                !isIslandDisplay(id) || !hasDisplay(id)) return@read null
            if (context.packageManager.getPackagesForUid(uid)?.singleOrNull() != pkg ||
                inUseCode(listOf(pkg), id, myUser) { inUseOnMainScreen(pkg, myUser) } != null) return@read null
            val actualUid = topTaskUid(id) ?: return@read null
            val top = tasksOn(id).firstOrNull() ?: return@read null
            val activity = TASK_INFO.getField("topActivity").get(top) as? ComponentName ?: return@read null
            if (TASK_INFO.getField("userId").getInt(top) != myUser || !isIslandDisplay(id)) return@read null
            IslandBackPolicy.Binding(TASK_INFO.getField("displayId").getInt(top),
                TASK_INFO.getField("taskId").getInt(top), activity.packageName, actualUid)
        }, targetedPair = { verifiedUid ->
            val now = SystemClock.uptimeMillis()
            val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0, 0,
                VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
            val up = KeyEvent.changeAction(down, KeyEvent.ACTION_UP)
            injectPairTo(down, up, id, verifiedUid) { false }
        })
    }
