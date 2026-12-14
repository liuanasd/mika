package com.wangzan101.mika.cloud

import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.PowerManager
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.DevPrivacyFence
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.capsule.CapsuleMode
import com.wangzan101.mika.capsule.ControlBorder
import com.wangzan101.mika.capsule.IslandPreferences
import com.wangzan101.mika.core.device.shell.BuiltinShellStatus
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.shell.IMikaShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** A single, revocable lease inside the existing one-engine task. No pairing, authorization,
 * command transport, credentials or launch component may come from the model. */
internal class SecondarySession(
    private val app: MikaApp, private val service: ScreenAccessibility, private val taskId: String,
    private val current: () -> Boolean,
) {
    private data class Route(
        val helper: IMikaShell, val displayId: Int, val output: SecondaryOutput,
        val target: PlanApp, val task: Int,
    )
    private val route = AtomicReference<Route?>()
    private val generation = AtomicLong()
    private val inspecting = SecondaryPolicy.InspectionGate()
    private val revoked = AtomicBoolean()
    private var tried = false
    private var disconnect: Job? = null
    private val death = IBinder.DeathRecipient { handBack() }
    private val power get() = app.getSystemService(PowerManager::class.java)
    private val manager get() = app.getSystemService(DisplayManager::class.java)
    val displayId get() = route.get()?.displayId ?: Display.DEFAULT_DISPLAY
    val running get() = route.get() != null

    private fun authorized(helper: IMikaShell): Boolean = runCatching {
        val control = app.phone.shellControl
        current() && !revoked.get() && app.phone.hub.shell.value === helper &&
            service === ScreenAccessibility.instance.value && !app.appAccess.sensitiveUi &&
            !app.phone.smsLogin.privateLoginActive && helper.asBinder().isBinderAlive &&
            control.status.value == BuiltinShellStatus.Running &&
            SecondaryPolicy.available(IslandPreferences.secondary(app), Build.VERSION.SDK_INT,
                FeatureFlags.get(app).capsuleMode() != CapsuleMode.Off, control.paired || control.shizukuStart,
                control.paused, control.rootStart, helper.identity()?.firstOrNull(),
                power?.isInteractive == true && app.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false)
    }.getOrDefault(false)

    private fun sameTask(r: Route) = runCatching {
        authorized(r.helper) && r.helper.hasDisplay(r.displayId) && r.helper.topTaskId(r.displayId) == r.task &&
            r.helper.displayOfTask(r.task) == r.displayId && r.helper.packageOfTask(r.task) == r.target.pkg &&
            PlanApplications.bind(app, r.target.pkg, r.target.label) == r.target
    }.getOrDefault(false)

    private fun primaryFocus() = service.windowsOn(Display.DEFAULT_DISPLAY).any {
        it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused
    }

    /** Opens a public, non-secure, own-content-only sink only for a pinned explicit launch.
     * A prior helper with no transaction 71, a dead pairing or a refused display takes the
     * ordinary path. After handoff, never retry the same launch on a different display. */
    suspend fun launch(target: PlanApp, handoff: suspend () -> Unit): Boolean {
        if (running) throw PlanHalt("SECONDARY_HANDOFF", "跨屏前已暂停，回主屏后继续。", "HELD")
        if (tried || Build.VERSION.SDK_INT < 34 || !IslandPreferences.secondary(app)) return false
        tried = true
        val helper = app.phone.hub.shell.value ?: run {
            if (DevPrivacyFence.enabled) android.util.Log.i("MikaSideDisplay", "fallback=NO_BOUND_HELPER")
            return false
        }
        if (!authorized(helper) || !runCatching { primaryFocus() }.getOrDefault(false) ||
            !app.packageManager.hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS) ||
            PlanApplications.sensitivePackage(app, target.pkg) || DevPrivacyFence.privateApp(target.pkg)) {
            if (DevPrivacyFence.enabled) android.util.Log.i("MikaSideDisplay", "fallback=UNAVAILABLE")
            return false
        }
        val dm = service.resources.displayMetrics
        val scale = minOf(1f, 720f / minOf(dm.widthPixels, dm.heightPixels),
            1440f / maxOf(dm.widthPixels, dm.heightPixels))
        val sink = runCatching { SecondaryOutput((dm.widthPixels*scale).toInt(), (dm.heightPixels*scale).toInt(),
            (dm.densityDpi*scale).toInt().coerceIn(120,640), ::proof) {
                power?.let { it.isPowerSaveMode || it.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE } != false
            } }.getOrNull() ?: return false
        var id = Display.INVALID_DISPLAY
        var handed = false
        var admitted = false
        var reserved = false
        var observedTask: Int? = null
        try {
            id = helper.createIslandDisplay(sink.surface, sink.width, sink.height, sink.dpi)
            if (id <= Display.DEFAULT_DISPLAY || !authorized(helper) || !primaryFocus() ||
                manager?.getDisplay(id)?.isValid != true || !helper.hasDisplay(id)) return false
            if (PlanApplications.bind(app, target.pkg, target.label) != target)
                throw PlanHalt("APP_CHANGED", "目标应用已变更，未启动。")
            // Keep display 0 dark before the OS sees the launch. Set the
            // flag inside withContext: cancellation may discard its return.
            withContext(Dispatchers.Main.immediate) {
                reserved = ControlBorder.reserveSecondary(id)
            }
            if (!reserved || !authorized(helper)) return false
            handoff()
            handed = true
            val result = helper.startIslandApp(id, target.pkg, target.component.className)
            if (result == 1) {
                handed = false // helper positively declined before am start; no OS launch occurred
                return false
            }
            // A successful command is not evidence that the launch reached this display.
            for (attempt in 0 until 10) {
                if (!authorized(helper)) break
                val task = helper.topTaskId(id)
                if (task > 0 && helper.packageOfTask(task) == target.pkg) {
                    val r = Route(helper, id, sink, target, task)
                    if ((observedTask != null && task != observedTask) || !sameTask(r)) break
                    observedTask = task
                    val windows = service.windowsOn(id)
                    if (hasProtectedWindow(r, windows)) {
                        sink.stop()
                        throw PlanHalt("PROTECTED_SCREEN", "已停止副屏采集，请在主屏亲自处理。", "HELD")
                    }
                    if (primaryFocus() && candidateWindow(r, windows) != null) {
                        if (!owner.compareAndSet(null, this)) break
                        synchronized(route) {
                            route.set(r)
                            admitted = true
                            ControlBorder.registerDisplayGlow(r.displayId, true)
                            visible.value = true
                        }
                        if (DevPrivacyFence.enabled) android.util.Log.i("MikaSideDisplay", "route=SIDE dual_focus=true")
                        try {
                            helper.asBinder().linkToDeath(death, 0)
                            disconnect = app.appScope.launch(Dispatchers.IO) {
                                app.phone.hub.shell.first { it !== helper }
                                if (route.get() === r) handBack()
                            }
                            if (!authorized(helper)) handBack()
                        } catch (_: Exception) { handBack() }
                        return true
                    }
                }
                delay(140)
            }
            // The activity was emitted but the ROM did not grant two independent focuses.
            // Move only this exact task, never type/tap or launch again from a stale plan.
            return true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: PlanHalt) {
            throw e
        } catch (_: Exception) {
            if (handed) throw PlanHalt("SECONDARY_HANDOFF", "已退出副屏，回主屏核对进度。", "HELD")
            return false
        } finally {
            if (!admitted) {
                if (DevPrivacyFence.enabled) android.util.Log.i("MikaSideDisplay",
                    if (handed) "fallback=RECHECK_MAIN" else "fallback=NO_SECONDARY_ISSUE")
                try {
                    if (id > 0) destroy(helper, id, sink, target, handed, observedTask)
                    else sink.close()
                } finally {
                    if (reserved) ControlBorder.releaseSecondary(id)
                }
            }
        }
    }

    /** Geometry is not the security boundary: a password/payment dialog may be smaller
     * than the display and may sit above its parent. Inspect only this task's package,
     * never use a dialog (or another app's window) as a preview or action target. */
    private fun hasProtectedWindow(r: Route, windows: List<AccessibilityWindowInfo>): Boolean =
        windows.any { win ->
            if (win.displayId != r.displayId || win.type != AccessibilityWindowInfo.TYPE_APPLICATION)
                return@any false
            val root = win.root ?: return@any false
            root.windowId == win.id && root.packageName?.toString() == r.target.pkg &&
                SecondaryTree.inspect(root, win.id, r.target.pkg) == SecondaryTree.Verdict.PROTECTED
        }

    private fun candidateWindow(r: Route, windows: List<AccessibilityWindowInfo> =
        service.windowsOn(r.displayId)): AccessibilityWindowInfo? {
        val win = windows.singleOrNull() ?: return null
        if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION || win.displayId != r.displayId ||
            !win.isFocused || win.isInPictureInPictureMode) return null
        if (win.childCount > 0 || win.parent != null) return null
        val bounds = android.graphics.Rect().also(win::getBoundsInScreen)
        val region = android.graphics.Region().also(win::getRegionInScreen)
        if (bounds.isEmpty || !region.isRect || region.bounds != bounds ||
            bounds != android.graphics.Rect(0, 0, r.output.width, r.output.height)) return null
        val root = win.root ?: return null
        return win.takeIf { root.windowId == win.id && root.packageName?.toString() == r.target.pkg }
    }

    fun verifyWindow(win: AccessibilityWindowInfo) {
        val r = route.get() ?: return
        val bound = sameTask(r)
        val windows = if (bound) service.windowsOn(r.displayId) else emptyList()
        val candidate = if (bound) candidateWindow(r, windows) else null
        if (candidate?.id != win.id && hasProtectedWindow(r, windows)) {
            revoke()
            throw PlanHalt("PROTECTED_SCREEN", "已停止副屏采集，请在主屏亲自处理。", "HELD")
        }
        if (!bound || !primaryFocus() || win.displayId != r.displayId || candidate?.id != win.id) {
            revoke()
            throw PlanHalt("SECONDARY_HANDOFF", "副屏已不可用，已暂停，请在主屏核对。", "HELD")
        }
        val root = win.root ?: run {
            revoke()
            throw PlanHalt("SECONDARY_HANDOFF", "无法确认副屏，已暂停。", "HELD")
        }
        if (SecondaryTree.inspect(root, win.id, r.target.pkg) == SecondaryTree.Verdict.PROTECTED) {
            revoke()
            throw PlanHalt("PROTECTED_SCREEN", "已停止副屏采集，请在主屏亲自处理。", "HELD")
        }
    }

    fun metrics(): DisplayMetrics {
        val r = route.get() ?: return service.resources.displayMetrics
        val display = manager?.getDisplay(r.displayId)?.takeIf { it.isValid }
            ?: throw PlanHalt("SECONDARY_HANDOFF", "副屏已断开，回主屏后继续。", "HELD")
        return app.createDisplayContext(display).resources.displayMetrics
    }

    /** v4.4 C07-1: hard block — a secondary action whose target display differs from
     * the bound display (or falls back to main display 0) is rejected, never injected. */
    private fun assertDisplayIsolation(expectedDisplayId: Int, actionDisplayId: Int) {
        if (!SecondaryGuard.verifyActionDisplay(expectedDisplayId, actionDisplayId)) {
            revoke()
            throw PlanHalt("DISPLAY_ISOLATION_VIOLATION", "副屏动作目标屏幕不一致，已拦截，未注入主屏。", "HELD")
        }
    }

    /** Only query the already-authorized helper. Accessibility window IDs are NOT
     * Android task IDs. Unknown task, lock, display or helper state means no recovery. */
    fun backFocus(target: PlanApp, display: Int): ProtectedBack.Focus? {
        if (Build.VERSION.SDK_INT < 34 || display != displayId || !current() ||
            service !== ScreenAccessibility.instance.value || app.appAccess.sensitiveUi ||
            app.phone.smsLogin.privateLoginActive || power?.isInteractive != true ||
            app.getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false) return null
        val helper = app.phone.hub.shell.value ?: return null
        val control = app.phone.shellControl
        val generation = ScreenAccessibility.windowGeneration()
        val event = ScreenAccessibility.lastEventUptimeMs(display)
        val touches = ScreenAccessibility.mainInteractionCount()
        if (control.status.value != BuiltinShellStatus.Running || control.paused || control.rootStart ||
            !(control.paired || control.shizukuStart) || helper.identity()?.firstOrNull() != 2000 ||
            PlanApplications.bind(app, target.pkg, target.label) != target) return null
        val task = helper.topTaskId(display)
        if (task <= 0 || helper.packageOfTask(task) != target.pkg || helper.displayOfTask(task) != display) return null
        val active = route.get()
        if (display != Display.DEFAULT_DISPLAY && (active == null || active.displayId != display ||
                active.task != task || active.target != target || !sameTask(active) || !primaryFocus())) return null
        val all = service.windowsOnAllDisplays
        // A global BACK has no display selector. Require unambiguous primary focus.
        if (display == Display.DEFAULT_DISPLAY && (active != null || all.size() != 1)) return null
        val windows = all[display] ?: return null
        val win = windows.singleOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION } ?: return null
        if (!win.isFocused || win.displayId != display || win.isInPictureInPictureMode ||
            (display == Display.DEFAULT_DISPLAY && !win.isActive) || win.parent != null || win.childCount != 0 ||
            windows.any { it.id != win.id && (it.isFocused || it.isActive ||
                it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) }) return null
        // No child prefetch, labels, screenshots or OCR for a focus probe.
        val root = win.getRoot(0) ?: return null
        if (root.windowId != win.id || root.packageName?.toString() != target.pkg || root.isPassword ||
            root.isAccessibilityDataSensitive || displayId != display || route.get() !== active ||
            helper !== app.phone.hub.shell.value || helper.topTaskId(display) != task ||
            generation != ScreenAccessibility.windowGeneration() || event != ScreenAccessibility.lastEventUptimeMs(display) ||
            touches != ScreenAccessibility.mainInteractionCount() || !current()) return null
        return ProtectedBack.Focus(display, task, target.pkg, win.id, generation, event, touches, helper)
    }

    fun back(expectedWindow: Int, expectedDisplay: Int, fresh: () -> Boolean = { true }): Boolean {
        fun hold(): Nothing {
            revoke()
            throw PlanHalt("SECONDARY_HANDOFF", "副屏返回无法核验，已暂停，请在主屏核对。", "HELD")
        }
        val r = route.get() ?: hold()
        try {
            @Suppress("DEPRECATION")
            val uid = app.packageManager.getApplicationInfo(r.target.pkg, 0).uid
            if (r.displayId != expectedDisplay) hold()
            val win = candidateWindow(r)?.takeIf { it.id == expectedWindow } ?: hold()
            // v4.4 C07-1: a secondary action must never leak to the main display.
            assertDisplayIsolation(r.displayId, win.displayId)
            verifyWindow(win)
            if (route.get() !== r || !authorized(r.helper) || !fresh() ||
                !r.helper.backIslandApp(r.displayId, r.task, r.target.pkg, uid)) hold()
            return true
        } catch (e: PlanHalt) {
            revoke()
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            // Old helper, dead Binder, rejected key or unknown delivery: never retry elsewhere.
            hold()
        }
    }

    fun action() { route.get()?.output?.action() }

    /** Handoff and stop revoke the preview before the independent task coroutine unwinds. */
    fun revoke() {
        val active = synchronized(route) {
            val r = route.get() ?: return
            revoked.set(true)
            generation.incrementAndGet()
            ControlBorder.registerDisplayGlow(r.displayId, false)
            r
        }
        active.output.stop()
    }

    private fun handBack(securityHold: Boolean = false) {
        if (!running || revoked.get()) return
        revoke()
        app.cloud.plans.pause(taskId, securityHold)
    }

    private fun proof(): SecondaryPolicy.Proof? {
        val r = route.get() ?: return null
        val before = generation.get()
        if (!sameTask(r)) {
            if (route.get() === r && !revoked.get()) handBack()
            return null
        }
        val windows = service.windowsOn(r.displayId)
        val win = candidateWindow(r, windows) ?: run {
            // Closed or transitioning previews must not suppress S1/S2 detection.
            if (hasProtectedWindow(r, windows)) handBack(securityHold = true)
            return null
        }
        val root = win.root ?: return null
        val safe = SecondaryTree.inspect(root, win.id, r.target.pkg)
        if (safe == SecondaryTree.Verdict.PROTECTED) { handBack(securityHold = true); return null }
        if (!app.appAccess.current().canShare(r.target.pkg) ||
            route.get() !== r || before != generation.get() || revoked.get()) return null
        return SecondaryPolicy.Proof(r.displayId, r.task, win.id, before, win.isFocused,
            primaryFocus(), exclusive = true, bound = true, publicTree = safe == SecondaryTree.Verdict.PUBLIC)
    }

    private fun event(id: Int, type: Int, password: Boolean) {
        val r = route.get() ?: return
        if (id != r.displayId && id != Display.INVALID_DISPLAY) return
        if (revoked.get()) return
        if (password || type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_VIEW_SCROLLED || type == AccessibilityEvent.TYPE_VIEW_FOCUSED ||
            type == AccessibilityEvent.TYPE_WINDOWS_CHANGED || type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
            generation.incrementAndGet()
            r.output.clear()
            if (password) { handBack(securityHold = true); return }
            if (inspecting.request()) app.appScope.launch(Dispatchers.IO) {
                do {
                    if (route.get() !== r || revoked.get()) return@launch
                    runCatching { proof() }.onFailure { handBack() }
                    if (!inspecting.next()) return@launch
                    delay(80)
                } while (true)
            }
        }
    }

    private fun destroy(helper: IMikaShell, id: Int, output: SecondaryOutput, target: PlanApp,
                        move: Boolean, task: Int?) {
        output.stop()
        try {
            if (move) {
                val result = SecondaryPolicy.handoff(id, task, topForTarget = { display ->
                    if (display != Display.DEFAULT_DISPLAY && !helper.hasDisplay(display)) null
                    else helper.topTaskId(display).takeIf { top ->
                        top == task && helper.displayOfTask(top) == display &&
                            helper.packageOfTask(top) == target.pkg &&
                            PlanApplications.bind(app, target.pkg, target.label) == target
                    }
                }, move = { helper.moveTask(it, Display.DEFAULT_DISPLAY) })
                if (DevPrivacyFence.enabled) android.util.Log.i("MikaSideDisplay", "transfer=$result")
            }
        } finally {
            runCatching { helper.releaseDisplay(id) }
            output.close()
        }
    }

    fun finish(handoff: Boolean) {
        revoke()
        val r = route.getAndSet(null) ?: return
        disconnect?.cancel()
        disconnect = null
        runCatching { r.helper.asBinder().unlinkToDeath(death, 0) }
        if (owner.compareAndSet(this, null)) visible.value = false
        try {
            destroy(r.helper, r.displayId, r.output, r.target, handoff, r.task)
        } finally {
            ControlBorder.releaseSecondary(r.displayId, app.cloud.plans.progress.value?.takeIf {
                it.taskId == taskId && it.running
            })
        }
        if (DevPrivacyFence.enabled) android.util.Log.i("MikaSideDisplay", "route_closed handoff_requested=$handoff")
    }

    companion object {
        private val owner = AtomicReference<SecondarySession?>()
        private val visible = MutableStateFlow(false)
        val active = visible.asStateFlow()
        fun requestPrimary() { owner.get()?.handBack() }
        fun changed(id: Int, type: Int, password: Boolean) { owner.get()?.event(id, type, password) }

        fun bindPreview(surface: Surface) {
            val session = owner.get() ?: return
            val r = session.route.get() ?: return
            r.output.attach(surface) { dest ->
                session.route.get() === r && session.sameTask(r) &&
                    r.helper.resizeDisplay(r.displayId, dest, r.output.width, r.output.height, r.output.dpi)
            }
        }

        fun unbindPreview(surface: Surface) { owner.get()?.route?.get()?.output?.detach(surface) }
    }
}

/** v4.4 C07-1: honest secondary-display support probe + hard cross-screen isolation.
 * Unsupported devices are reported truthfully (never faked) with a main-screen fallback. */
internal sealed interface SecondarySupportResult {
    data object Supported : SecondarySupportResult
    data class Unsupported(val code: String, val fallbackHint: String) : SecondarySupportResult
}

internal object SecondaryGuard {
    fun checkSupport(sdkInt: Int, helperReady: Boolean): SecondarySupportResult {
        if (sdkInt < 30) {
            return SecondarySupportResult.Unsupported("SDK_TOO_OLD", "当前 Android 版本不支持独立虚拟副屏，可切换为主屏执行。")
        }
        if (!helperReady) {
            return SecondarySupportResult.Unsupported("SHELL_HELPER_UNAVAILABLE", "未启用副屏执行通道，请完成无线调试授权或切换为主屏执行。")
        }
        return SecondarySupportResult.Supported
    }

    fun verifyActionDisplay(boundDisplayId: Int, actionDisplayId: Int): Boolean =
        boundDisplayId > 0 && boundDisplayId == actionDisplayId
}
