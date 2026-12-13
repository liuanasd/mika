package com.wangzan101.mika.cap.phone.shell

import android.content.ComponentName
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Process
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
