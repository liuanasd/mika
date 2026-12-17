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
import com.wangzan101.mika.settings.SafetyPreferences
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
    private val app: MikaApp, private val service: ScreenAccessibility?, private val taskId: String,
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
    private var primaryOnResume = false
    @Volatile var userPrefersMain: Boolean = false
    private val switching = AtomicBoolean(false)
    private var disconnect: Job? = null
    private val death = IBinder.DeathRecipient { handBack() }
    private val power get() = app.getSystemService(PowerManager::class.java)
    private val manager get() = app.getSystemService(DisplayManager::class.java)
    val displayId get() = route.get()?.displayId ?: Display.DEFAULT_DISPLAY
    val running get() = route.get() != null
    fun currentBounds(): android.graphics.Rect? = route.get()?.output?.let { android.graphics.Rect(0, 0, it.width, it.height) }
    fun currentPackage(): String? = route.get()?.target?.pkg
    fun currentTask(): Int = route.get()?.task ?: -1
    suspend fun captureCurrentJpeg(maxBytes: Int = VisualJpeg.MAX_BYTES, preferFresh: Boolean = true): ByteArray? =
        route.get()?.output?.captureJpeg(maxBytes = maxBytes, preferFresh = preferFresh)
    suspend fun captureCurrentResult(maxBytes: Int = VisualJpeg.MAX_BYTES, preferFresh: Boolean = true): SecondaryCaptureResult? =
        route.get()?.output?.captureResult(maxBytes = maxBytes, preferFresh = preferFresh)

    private fun authorized(helper: IMikaShell): Boolean = runCatching {
        val control = app.phone.shellControl
        val a11yOk = service == null || service === ScreenAccessibility.instance.value
        val shellReady = control.status.value == BuiltinShellStatus.Running
        current() && !revoked.get() && app.phone.hub.shell.value === helper &&
            a11yOk && !app.appAccess.sensitiveUi &&
            !app.phone.smsLogin.privateLoginActive && helper.asBinder().isBinderAlive &&
            shellReady &&
            SecondaryPolicy.available(IslandPreferences.secondary(app), Build.VERSION.SDK_INT,
                FeatureFlags.get(app).capsuleMode() != CapsuleMode.Off,
                control.paired || control.shizukuStart || shellReady,
                control.paused, control.rootStart, helper.identity()?.firstOrNull(),
                power?.isInteractive == true && app.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false)
    }.getOrDefault(false)

    private fun sameTask(r: Route) = runCatching {
        authorized(r.helper) && r.helper.hasDisplay(r.displayId) && r.helper.topTaskId(r.displayId) == r.task &&
            r.helper.displayOfTask(r.task) == r.displayId && r.helper.packageOfTask(r.task) == r.target.pkg &&
            PlanApplications.bind(app, r.target.pkg, r.target.label) == r.target
    }.getOrDefault(false)

    private fun primaryFocus(): Boolean {
        val svc = service ?: return true
        return svc.windowsOn(Display.DEFAULT_DISPLAY).any {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused
        }
    }

    /**
     * Zero-Accessibility pure-vision Virtual Secondary Display launch via [IMikaShell].
     * Uses `createDisplay()` (TRUSTED + OWN_FOCUS + STEAL_TOP_FOCUS_DISABLED + Fullscreen +
     * IME_LOCAL + KeepAwake) so the target app runs completely isolated in the background
     * without disturbing the user's main screen (Display 0).
     * Returns `true` if the target app is live on `displayId > 0`, or `false` to fall back
     * smoothly to Display 0 (never leaving the task dead-ended).
     */
    suspend fun launchOnShell(target: PlanApp): Boolean = withContext(Dispatchers.IO) {
        if (userPrefersMain || primaryOnResume || !IslandPreferences.secondary(app)) return@withContext false
        if (!SafetyPreferences.current().allowS1 &&
            (PlanApplications.sensitivePackage(app, target.pkg) || ShellPureVisionScreen.isSensitivePackage(target.pkg))) {
            return@withContext false
        }
        val sdk = Build.VERSION.SDK_INT
        val helper = app.phone.hub.shell.value?.takeIf { sdk >= SecondaryGuard.MIN_SDK && authorized(it) }
            ?: return@withContext false
        val supportsActivities = runCatching {
            app.packageManager.hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS)
        }.getOrDefault(false)
        val support = SecondaryGuard.checkSupport(sdk, helperReady = true,
            supportsActivities = supportsActivities,
            islandEnabled = FeatureFlags.get(app).capsuleMode() != CapsuleMode.Off)
        if (support is SecondarySupportResult.Unsupported) {
            DevTraceLog.i("MikaSideDisplay", "engine=shell_pure_vision fallback=${support.code} pkg=${target.pkg}")
            return@withContext false
        }

        // Reuse existing VirtualDisplay if already active (supports multi-app switching inside the same VD).
        val existing = route.get()
        if (existing != null && existing.helper === helper && runCatching { helper.hasDisplay(existing.displayId) }.getOrDefault(false)) {
            if (existing.target.pkg == target.pkg && sameTask(existing)) {
                return@withContext true
            }
            val rc = runCatching { helper.startApp(existing.displayId, target.pkg) }.getOrDefault(2)
            if (rc == 0) {
                for (attempt in 0 until 18) {
                    if (!authorized(helper)) break
                    val task = runCatching { helper.topTaskId(existing.displayId) }.getOrDefault(-1)
                    if (task > 0 && runCatching { helper.packageOfTask(task) }.getOrNull() == target.pkg) {
                        val updated = existing.copy(target = target, task = task)
                        route.set(updated)
                        existing.output.clear()
                        DevTraceLog.i("MikaSideDisplay", "engine=shell_pure_vision switched display=${existing.displayId} task=$task pkg=${target.pkg}")
                        return@withContext true
                    }
                    delay(180L)
                }
            }
            DevTraceLog.i("MikaSideDisplay", "engine=shell_pure_vision switch_failed rc=$rc pkg=${target.pkg}")
            return@withContext false
        }

        val dm = app.getResources().displayMetrics
        val shortEdge = minOf(dm.widthPixels, dm.heightPixels).coerceAtLeast(720)
        val longEdge = maxOf(dm.widthPixels, dm.heightPixels).coerceAtLeast(1280)
        val scale = minOf(1f, 720f / shortEdge, 1600f / longEdge)
        val vdWidth = ((dm.widthPixels * scale).toInt() and 1.inv()).coerceIn(360, 1080)
        val vdHeight = ((dm.heightPixels * scale).toInt() and 1.inv()).coerceIn(640, 1920)
        val vdDpi = (dm.densityDpi * scale).toInt().coerceIn(160, 480)
        val sink = runCatching {
            SecondaryOutput(vdWidth, vdHeight, vdDpi, { proof() }, captureMode = true) {
                power?.let { it.isPowerSaveMode || it.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE } != false
            }
        }.getOrNull() ?: return@withContext false

        var id = Display.INVALID_DISPLAY
        var admitted = false
        var reserved = false
        try {
            id = runCatching { helper.createDisplay(sink.surface, sink.width, sink.height, sink.dpi) }
                .getOrDefault(Display.INVALID_DISPLAY)
            if (id <= Display.DEFAULT_DISPLAY || !authorized(helper) ||
                manager?.getDisplay(id)?.isValid != true || !helper.hasDisplay(id)) {
                DevTraceLog.i("MikaSideDisplay", "engine=shell_pure_vision createDisplay_failed id=$id")
                return@withContext false
            }
            withContext(Dispatchers.Main.immediate) {
                reserved = ControlBorder.reserveSecondary(id)
            }
            if (!reserved || !authorized(helper)) return@withContext false

            val rc = runCatching { helper.startApp(id, target.pkg) }.getOrDefault(2)
            if (rc != 0) {
                DevTraceLog.i("MikaSideDisplay", "engine=shell_pure_vision startApp_failed display=$id rc=$rc pkg=${target.pkg}")
                return@withContext false
            }
            for (attempt in 0 until 20) {
                if (!authorized(helper)) break
                val task = runCatching { helper.topTaskId(id) }.getOrDefault(-1)
                if (task > 0 && runCatching { helper.packageOfTask(task) }.getOrNull() == target.pkg) {
                    val r = Route(helper, id, sink, target, task)
                    if (!sameTask(r)) break
                    if (!owner.compareAndSet(null, this@SecondarySession)) break
                    synchronized(route) {
                        route.set(r)
                        admitted = true
                        ControlBorder.registerDisplayGlow(r.displayId, true)
                        visible.value = true
                        activeDisplayFlow.value = r.displayId
                    }
                    DevTraceLog.i(
                        "MikaSideDisplay",
                        "engine=shell_pure_vision route=SIDE display=$id task=$task pkg=${target.pkg} size=${sink.width}x${sink.height}@${sink.dpi}dpi",
                    )
                    try {
                        helper.asBinder().linkToDeath(death, 0)
                        disconnect = app.appScope.launch(Dispatchers.IO) {
                            app.phone.hub.shell.first { it !== helper }
                            if (route.get() === r) handBack()
                        }
                        if (!authorized(helper)) handBack()
                    } catch (_: Exception) { handBack() }
                    return@withContext true
                }
                delay(180L)
            }
            DevTraceLog.i("MikaSideDisplay", "engine=shell_pure_vision land_timeout display=$id pkg=${target.pkg}")
            false
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            DevTraceLog.i("MikaSideDisplay", "engine=shell_pure_vision launch_error=${t.javaClass.simpleName}:${t.message}")
            false
        } finally {
            if (!admitted) {
                try {
                    if (id > 0) destroy(helper, id, sink, target, move = false, task = null)
                    else sink.close()
                } finally {
                    if (reserved) ControlBorder.releaseSecondary(id)
                }
            }
        }
    }

    /** A main-screen proposal can be made only after a user-initiated resume.
     * Never turn a failed probe into an implicit launch on display 0. */
    private fun unavailable(problem: SecondarySupportResult.Unsupported): Nothing {
        primaryOnResume = true
        if (DevPrivacyFence.enabled) android.util.Log.i("MikaSideDisplay",
            "fallback=${problem.status} cause=${problem.code}")
        throw problem.hold()
    }

    /** Returning false is reserved for the ordinary, independently checked
     * primary path. No launch is retried after an ambiguous handoff. */
    suspend fun launch(target: PlanApp, source: PlanFrame, proposal: PlanProposal, expires: Long,
                       handoff: suspend () -> Unit): Boolean {
        val active = route.get()
        if (active != null || source.boundDisplay != Display.DEFAULT_DISPLAY) {
            // This is the NEW proposal, before either handoff callback or Android launch.
            // The previous task must still be public, focused and owned on this display.
            val observed = try {
                if (active == null || source.pkg != active.target.pkg || source.version != active.target.version ||
                    proposal.packageName != target.pkg || PlanApplications.sensitivePackage(app, target.pkg) ||
                    DevPrivacyFence.privateApp(target.pkg) || PlanApplications.bind(app, target.pkg, target.label) != target)
                    null
                else proof(notifyLostTask = false)?.takeIf {
                    it.task == active.task && it.display == active.displayId && sameTask(active) &&
                        route.get() === active && it.epoch == generation.get() && !revoked.get() &&
                        source.generation == ScreenAccessibility.windowGeneration() &&
                        android.os.SystemClock.elapsedRealtime() < expires
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { null }
            val halt = SecondaryGuard.nextAppHold(source, proposal, observed)
            // Do not bring the old task over the user's foreground window. Resume
            // consumes a new primary observation/proposal, never this launch.
            if (halt.reason == "NATIVE_HOLD") finish(handoff = false) else revoke()
            throw halt
        }
        if (primaryOnResume || !IslandPreferences.secondary(app)) return false
        if (PlanApplications.sensitivePackage(app, target.pkg) || DevPrivacyFence.privateApp(target.pkg))
            throw PlanHalt("PROTECTED_TARGET", "目标应用涉及私密内容，未开启副屏，请亲自处理。", "HELD")
        val sdk = Build.VERSION.SDK_INT
        val helper = app.phone.hub.shell.value?.takeIf { sdk >= SecondaryGuard.MIN_SDK && authorized(it) }
        val support = SecondaryGuard.checkSupport(sdk, helperReady = helper != null,
            supportsActivities = runCatching {
                app.packageManager.hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS)
            }.getOrNull(),
            islandEnabled = FeatureFlags.get(app).capsuleMode() != CapsuleMode.Off)
        if (support is SecondarySupportResult.Unsupported) unavailable(support)
        checkNotNull(helper)
        if (!runCatching { primaryFocus() }.getOrDefault(false))
            unavailable(SecondaryGuard.noFocus)
        val svc = service ?: return false
        val dm = svc.resources.displayMetrics
        val scale = minOf(1f, 720f / minOf(dm.widthPixels, dm.heightPixels),
            1440f / maxOf(dm.widthPixels, dm.heightPixels))
        val sink = runCatching { SecondaryOutput((dm.widthPixels*scale).toInt(), (dm.heightPixels*scale).toInt(),
            (dm.densityDpi*scale).toInt().coerceIn(120,640), { proof() }, captureMode = true) {
                power?.let { it.isPowerSaveMode || it.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE } != false
            } }.getOrNull() ?: unavailable(SecondaryGuard.noDisplay)
        var id = Display.INVALID_DISPLAY
        var handed = false
        var protectedHandoff = false
        var admitted = false
        var reserved = false
        var observedTask: Int? = null
        try {
            id = helper.createIslandDisplay(sink.surface, sink.width, sink.height, sink.dpi)
            if (id <= Display.DEFAULT_DISPLAY || !authorized(helper) || !primaryFocus() ||
                manager?.getDisplay(id)?.isValid != true || !helper.hasDisplay(id)) unavailable(SecondaryGuard.noDisplay)
            if (PlanApplications.bind(app, target.pkg, target.label) != target)
                throw PlanHalt("APP_CHANGED", "目标应用已变更，未启动。")
            // Keep display 0 dark before the OS sees the launch. Set the
            // flag inside withContext: cancellation may discard its return.
            withContext(Dispatchers.Main.immediate) {
                reserved = ControlBorder.reserveSecondary(id)
            }
            if (!reserved || !authorized(helper)) unavailable(SecondaryGuard.noDisplay)
            handoff()
            // A rejected stale preflight above must not change the next proposal's display.
            primaryOnResume = true
            handed = true
            val result = helper.startIslandApp(id, target.pkg, target.component.className)
            if (result == 1) {
                handed = false // helper positively declined before am start; no OS launch occurred
                unavailable(SecondaryGuard.declined)
            }
            // A successful command is not evidence that the launch reached this display.
            for (attempt in 0 until 10) {
                if (!authorized(helper)) break
                val task = helper.topTaskId(id)
                if (task > 0 && helper.packageOfTask(task) == target.pkg) {
                    val r = Route(helper, id, sink, target, task)
                    if ((observedTask != null && task != observedTask) || !sameTask(r)) break
                    observedTask = task
                    val windows = svc.windowsOn(id)
                    if (hasProtectedWindow(r, windows)) {
                        sink.stop()
                        protectedHandoff = true
                        throw PlanHalt("PROTECTED_SCREEN", "已停止副屏采集，请在主屏亲自处理。", "HELD")
                    }
                    if (primaryFocus() && candidateWindow(r, windows) != null) {
                        if (!owner.compareAndSet(null, this)) break
                        synchronized(route) {
                            route.set(r)
                            admitted = true
                            ControlBorder.registerDisplayGlow(r.displayId, true)
                            visible.value = true
                            activeDisplayFlow.value = r.displayId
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
            // No independent focus proof: neither claim success nor move an
            // unconfirmed launch over the owner's foreground app.
            throw SecondaryGuard.uncertainLaunch()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: PlanHalt) {
            throw e
        } catch (_: Exception) {
            if (handed) throw SecondaryGuard.uncertainLaunch()
            unavailable(SecondaryGuard.noDisplay)
        } finally {
            if (!admitted) {
                try {
                    if (id > 0) destroy(helper, id, sink, target, protectedHandoff, observedTask)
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
        service?.windowsOn(r.displayId).orEmpty()): AccessibilityWindowInfo? {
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
        val svc = service ?: return
        val r = route.get() ?: return
        val bound = sameTask(r)
        val windows = if (bound) svc.windowsOn(r.displayId) else emptyList()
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
        val r = route.get() ?: return (service?.resources ?: app.getResources()).displayMetrics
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
        val svc = service ?: return null
        if (Build.VERSION.SDK_INT < 34 || display != displayId || !current() ||
            svc !== ScreenAccessibility.instance.value || app.appAccess.sensitiveUi ||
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
        val all = svc.windowsOnAllDisplays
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
        primaryOnResume = true
        revoke()
        app.cloud.plans.pause(taskId, securityHold)
    }

    private fun proof(notifyLostTask: Boolean = true): SecondaryPolicy.Proof? {
        val r = route.get() ?: return null
        val before = generation.get()
        if (!sameTask(r)) {
            if (notifyLostTask && route.get() === r && !revoked.get()) handBack()
            return null
        }
        val svc = service
        if (svc == null) {
            // Zero-Accessibility pure-vision Shell mode: verify via live Shell task binding + S1 guard.
            val s1Blocked = !SafetyPreferences.current().allowS1 &&
                (PlanApplications.sensitivePackage(app, r.target.pkg) || ShellPureVisionScreen.isSensitivePackage(r.target.pkg))
            if (s1Blocked) {
                handBack(securityHold = true)
                return null
            }
            if (route.get() !== r || before != generation.get() || revoked.get()) return null
            return SecondaryPolicy.Proof(
                display = r.displayId, task = r.task, window = r.task, epoch = before,
                focused = true, primaryFocused = true, exclusive = true, bound = true, publicTree = true,
            )
        }
        val windows = svc.windowsOn(r.displayId)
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
                        move: Boolean, task: Int?): SecondaryPolicy.Handoff {
        output.stop()
        var handoffResult = SecondaryPolicy.Handoff.NOT_BOUND
        try {
            if (move) {
                handoffResult = SecondaryPolicy.handoff(id, task, topForTarget = { display ->
                    if (display != Display.DEFAULT_DISPLAY && !helper.hasDisplay(display)) null
                    else helper.topTaskId(display).takeIf { top ->
                        top == task && helper.displayOfTask(top) == display &&
                            helper.packageOfTask(top) == target.pkg &&
                            PlanApplications.bind(app, target.pkg, target.label) == target
                    }
                }, move = { helper.moveTask(it, Display.DEFAULT_DISPLAY) })
                if (DevPrivacyFence.enabled) android.util.Log.i("MikaSideDisplay", "transfer=$handoffResult")
            }
        } finally {
            runCatching { helper.releaseDisplay(id) }
            output.close()
        }
        return handoffResult
    }

    /**
     * Dynamically moves the currently running target app from the physical main screen (Display 0)
     * into a live VirtualDisplay (`displayId > 0`) without pausing or interrupting the task,
     * freeing Display 0 for the user to use their phone normally.
     */
    suspend fun switchToSecondary(target: PlanApp): Boolean = withContext(Dispatchers.IO) {
        if (!switching.compareAndSet(false, true)) {
            switchStateFlow.value = DisplaySwitchState.Failed(toSecondary = true, reason = "正在切换屏幕，请稍候")
            return@withContext false
        }
        switchStateFlow.value = DisplaySwitchState.Switching(toSecondary = true)
        var failReason = "副屏切换未就绪"
        try {
            val existing = route.get()
            if (existing != null && runCatching { existing.helper.hasDisplay(existing.displayId) }.getOrDefault(false)) {
                userPrefersMain = false
                primaryOnResume = false
                switchStateFlow.value = DisplaySwitchState.Succeeded(onSecondary = true, displayId = existing.displayId)
                return@withContext true
            }
            if (!SafetyPreferences.current().allowS1 &&
                (PlanApplications.sensitivePackage(app, target.pkg) || ShellPureVisionScreen.isSensitivePackage(target.pkg))) {
                failReason = "敏感应用不允许切入副屏"
                return@withContext false
            }
            userPrefersMain = false
            primaryOnResume = false
            revoked.set(false)
            val sdk = Build.VERSION.SDK_INT
            val helper = app.phone.hub.shell.value?.takeIf { sdk >= SecondaryGuard.MIN_SDK && authorized(it) }
            if (helper == null) {
                failReason = "内置 Shell 通道未就绪"
                return@withContext false
            }
            val supportsActivities = runCatching {
                app.packageManager.hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS)
            }.getOrDefault(false)
            val support = SecondaryGuard.checkSupport(
                sdk, helperReady = true,
                supportsActivities = supportsActivities,
                islandEnabled = FeatureFlags.get(app).capsuleMode() != CapsuleMode.Off,
            )
            if (support is SecondarySupportResult.Unsupported) {
                failReason = "当前设备不支持副屏活动（${support.code}）"
                DevTraceLog.i("MikaSideDisplay", "switchToSecondary unsupported=${support.code} pkg=${target.pkg}")
                return@withContext false
            }

            val dm = app.getResources().displayMetrics
            val shortEdge = minOf(dm.widthPixels, dm.heightPixels).coerceAtLeast(720)
            val longEdge = maxOf(dm.widthPixels, dm.heightPixels).coerceAtLeast(1280)
            val scale = minOf(1f, 720f / shortEdge, 1600f / longEdge)
            val vdWidth = ((dm.widthPixels * scale).toInt() and 1.inv()).coerceIn(360, 1080)
            val vdHeight = ((dm.heightPixels * scale).toInt() and 1.inv()).coerceIn(640, 1920)
            val vdDpi = (dm.densityDpi * scale).toInt().coerceIn(160, 480)
            val sink = runCatching {
                SecondaryOutput(vdWidth, vdHeight, vdDpi, { proof() }, captureMode = true) {
                    power?.let { it.isPowerSaveMode || it.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE } != false
                }
            }.getOrNull()
            if (sink == null) {
                failReason = "创建副屏输出缓冲失败"
                return@withContext false
            }

            var id = Display.INVALID_DISPLAY
            var admitted = false
            var reserved = false
            try {
                id = runCatching { helper.createDisplay(sink.surface, sink.width, sink.height, sink.dpi) }
                    .getOrDefault(Display.INVALID_DISPLAY)
                if (id <= Display.DEFAULT_DISPLAY || !authorized(helper) ||
                    manager?.getDisplay(id)?.isValid != true || !helper.hasDisplay(id)) {
                    failReason = "创建虚拟副屏失败"
                    return@withContext false
                }
                withContext(Dispatchers.Main.immediate) {
                    reserved = ControlBorder.reserveSecondary(id)
                }
                if (!reserved || !authorized(helper)) {
                    failReason = "副屏窗口权限未就绪"
                    return@withContext false
                }

                val mainTask = runCatching { helper.topTaskId(Display.DEFAULT_DISPLAY) }.getOrDefault(-1)
                val mainPkg = if (mainTask > 0) runCatching { helper.packageOfTask(mainTask) }.getOrNull() else null
                val moved = mainTask > 0 && mainPkg == target.pkg &&
                    runCatching { helper.moveTask(mainTask, id) }.getOrDefault(false)
                if (!moved) {
                    val rc = runCatching { helper.startApp(id, target.pkg) }.getOrDefault(2)
                    if (rc != 0) {
                        failReason = "系统拒绝将 ${target.label} 切入副屏（rc=$rc）"
                        DevTraceLog.i("MikaSideDisplay", "switchToSecondary startApp_failed display=$id rc=$rc pkg=${target.pkg}")
                        return@withContext false
                    }
                }
                for (attempt in 0 until 20) {
                    if (!authorized(helper)) break
                    val task = runCatching { helper.topTaskId(id) }.getOrDefault(-1)
                    if (task > 0 && runCatching { helper.packageOfTask(task) }.getOrNull() == target.pkg) {
                        val r = Route(helper, id, sink, target, task)
                        if (!sameTask(r)) break
                        val claimed = owner.compareAndSet(null, this@SecondarySession) || owner.get() === this@SecondarySession
                        if (!claimed) break
                        synchronized(route) {
                            route.set(r)
                            admitted = true
                            ControlBorder.registerDisplayGlow(r.displayId, true)
                            visible.value = true
                            activeDisplayFlow.value = r.displayId
                        }
                        switchStateFlow.value = DisplaySwitchState.Succeeded(onSecondary = true, displayId = id)
                        DevTraceLog.i(
                            "MikaSideDisplay",
                            "switchToSecondary route=SIDE moved=$moved origTask=$mainTask display=$id task=$task pkg=${target.pkg}",
                        )
                        try {
                            helper.asBinder().linkToDeath(death, 0)
                            disconnect = app.appScope.launch(Dispatchers.IO) {
                                app.phone.hub.shell.first { it !== helper }
                                if (route.get() === r) handBack()
                            }
                            if (!authorized(helper)) handBack()
                        } catch (_: Exception) { handBack() }
                        return@withContext true
                    }
                    delay(180L)
                }
                failReason = "等待目标应用落入副屏超时"
                DevTraceLog.i("MikaSideDisplay", "switchToSecondary land_timeout display=$id pkg=${target.pkg}")
                false
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                failReason = "副屏切换异常（${t.javaClass.simpleName}）"
                DevTraceLog.i("MikaSideDisplay", "switchToSecondary error=${t.javaClass.simpleName}:${t.message}")
                false
            } finally {
                if (!admitted) {
                    switchStateFlow.value = DisplaySwitchState.Failed(toSecondary = true, reason = failReason)
                    try {
                        if (id > 0) destroy(helper, id, sink, target, move = false, task = null)
                        else sink.close()
                    } finally {
                        if (reserved) ControlBorder.releaseSecondary(id)
                    }
                }
            }
        } finally {
            if (switchStateFlow.value is DisplaySwitchState.Switching) {
                switchStateFlow.value = DisplaySwitchState.Failed(toSecondary = true, reason = failReason)
            }
            switching.set(false)
        }
    }

    /**
     * Dynamically moves the running target app from the VirtualDisplay back onto the physical
     * main screen (`Display.DEFAULT_DISPLAY` — never Mika's MainActivity) and continues running
     * seamlessly without pausing the task. Confirms handoff before returning `true`.
     */
    suspend fun switchToMainDisplay(): Boolean = withContext(Dispatchers.IO) {
        if (!switching.compareAndSet(false, true)) {
            switchStateFlow.value = DisplaySwitchState.Failed(toSecondary = false, reason = "正在切换屏幕，请稍候")
            return@withContext false
        }
        switchStateFlow.value = DisplaySwitchState.Switching(toSecondary = false)
        try {
            userPrefersMain = true
            primaryOnResume = true
            val r = route.getAndSet(null)
            if (r == null) {
                switchStateFlow.value = DisplaySwitchState.Failed(toSecondary = false, reason = "当前未运行在副屏")
                return@withContext false
            }
            revoked.set(true)
            generation.incrementAndGet()
            ControlBorder.registerDisplayGlow(r.displayId, false)
            disconnect?.cancel()
            disconnect = null
            runCatching { r.helper.asBinder().unlinkToDeath(death, 0) }
            if (owner.compareAndSet(this@SecondarySession, null)) {
                visible.value = false
                activeDisplayFlow.value = null
            }
            var handoffResult = SecondaryPolicy.Handoff.NOT_BOUND
            try {
                handoffResult = destroy(r.helper, r.displayId, r.output, r.target, move = true, task = r.task)
            } finally {
                ControlBorder.releaseSecondary(r.displayId, app.cloud.plans.progress.value?.takeIf {
                    it.taskId == taskId && it.running
                })
                revoked.set(false)
            }
            var postCheckOnMain = false
            if (handoffResult != SecondaryPolicy.Handoff.CONFIRMED) {
                delay(140L)
                postCheckOnMain = runCatching {
                    val top = r.helper.topTaskId(Display.DEFAULT_DISPLAY)
                    top == r.task && r.helper.packageOfTask(top) == r.target.pkg
                }.getOrDefault(false)
            }
            val (confirmed, reason) = DisplaySwitchPolicy.evaluateMainHandoff(handoffResult, postCheckOnMain)
            if (confirmed) {
                switchStateFlow.value = DisplaySwitchState.Succeeded(onSecondary = false, displayId = Display.DEFAULT_DISPLAY)
                DevTraceLog.i("MikaSideDisplay", "switchToMainDisplay route=MAIN confirmed=true handoff=$handoffResult postCheck=$postCheckOnMain task=${r.task} pkg=${r.target.pkg}")
                true
            } else {
                switchStateFlow.value = DisplaySwitchState.Failed(toSecondary = false, reason = reason)
                DevTraceLog.i("MikaSideDisplay", "switchToMainDisplay route=MAIN confirmed=false handoff=$handoffResult task=${r.task} pkg=${r.target.pkg}")
                false
            }
        } finally {
            switching.set(false)
        }
    }

    fun finish(handoff: Boolean) {
        revoke()
        val r = route.getAndSet(null) ?: return
        disconnect?.cancel()
        disconnect = null
        runCatching { r.helper.asBinder().unlinkToDeath(death, 0) }
        if (owner.compareAndSet(this, null)) {
            visible.value = false
            activeDisplayFlow.value = null
        }
        try {
            destroy(r.helper, r.displayId, r.output, r.target, handoff, r.task)
        } finally {
            ControlBorder.releaseSecondary(r.displayId, app.cloud.plans.progress.value?.takeIf {
                it.taskId == taskId && it.running
            })
        }
        if (DevPrivacyFence.enabled) android.util.Log.i("MikaSideDisplay", "route_closed handoff_requested=$handoff")
    }

    internal sealed interface DisplaySwitchState {
        data object Idle : DisplaySwitchState
        data class Switching(val toSecondary: Boolean) : DisplaySwitchState
        data class Succeeded(val onSecondary: Boolean, val displayId: Int) : DisplaySwitchState
        data class Failed(val toSecondary: Boolean, val reason: String) : DisplaySwitchState
    }

    companion object {
        private val owner = AtomicReference<SecondarySession?>()
        private val visible = MutableStateFlow(false)
        private val activeDisplayFlow = MutableStateFlow<Int?>(null)
        private val switchStateFlow = MutableStateFlow<DisplaySwitchState>(DisplaySwitchState.Idle)
        val active = visible.asStateFlow()
        val activeDisplayId = activeDisplayFlow.asStateFlow()
        val switchState = switchStateFlow.asStateFlow()
        internal fun reportPendingSwitch(toSecondary: Boolean) {
            switchStateFlow.value = DisplaySwitchState.Switching(toSecondary = toSecondary)
        }
        internal fun reportSwitchFailed(toSecondary: Boolean, reason: String) {
            switchStateFlow.value = DisplaySwitchState.Failed(toSecondary = toSecondary, reason = reason)
        }
        internal fun clearSwitchState() {
            switchStateFlow.value = DisplaySwitchState.Idle
        }
        internal fun toggleDisplayLabel(onSecondary: Boolean): String = if (onSecondary) "切到主屏" else "切到副屏"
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

/** Pure policy helpers for confirmed main/secondary display transitions (unit-testable). */
internal object DisplaySwitchPolicy {
    fun evaluateMainHandoff(
        handoff: SecondaryPolicy.Handoff,
        postCheckOnMain: Boolean,
    ): Pair<Boolean, String> = when {
        handoff == SecondaryPolicy.Handoff.CONFIRMED || postCheckOnMain -> true to ""
        handoff == SecondaryPolicy.Handoff.NOT_BOUND -> false to "副屏任务已不在绑定状态，未能迁回主屏"
        else -> false to "系统未确认应用已回到主屏，请手动打开目标应用或重试"
    }

    fun evaluateSecondaryPrecheck(
        shellReady: Boolean,
        sensitiveBlocked: Boolean,
        supported: Boolean,
        alreadySwitching: Boolean,
    ): String? = when {
        alreadySwitching -> "正在切换屏幕，请稍候"
        sensitiveBlocked -> "敏感应用不允许切入副屏"
        !shellReady -> "内置 Shell 通道未就绪"
        !supported -> "当前设备不支持副屏活动"
        else -> null
    }
}

/** v4.4 C07-1: honest secondary-display support probe + hard cross-screen isolation.
 * Unsupported devices are reported truthfully (never faked) with a main-screen fallback. */
internal sealed interface SecondarySupportResult {
    data object Supported : SecondarySupportResult
    data class Unsupported(val code: String, val fallbackHint: String) : SecondarySupportResult {
        val status get() = "UNSUPPORTED_SECONDARY_DISPLAY"

        // Only the existing resumable receipt goes over the wire. The local
        // cause and hint are not task content, nor a new authorization grant.
        fun hold() = PlanHalt("NATIVE_HOLD", fallbackHint, "HELD")
    }
}

internal object SecondaryGuard {
    const val MIN_SDK = 34
    private fun unsupported(code: String, hint: String) =
        SecondarySupportResult.Unsupported(code, "${hint}点继续可改用主屏。")
    val noDisplay = unsupported("DISPLAY_UNAVAILABLE", "无法建立独立副屏，已暂停。")
    val declined = unsupported("LAUNCH_DECLINED", "当前应用无法在副屏启动。")
    val noFocus = unsupported("FOCUS_UNCONFIRMED", "无法确认主副屏独立聚焦，已暂停。")
    fun uncertainLaunch() = PlanHalt("SECONDARY_HANDOFF", "副屏启动结果无法核实，未重复启动。请在主屏核对。", "HELD")

    /** Never translate SECONDARY_HANDOFF globally: a spent action, an empty or
     * protected page, a lost route or an unverified launch must remain blocked. */
    fun nextAppHold(source: PlanFrame, proposal: PlanProposal, observed: SecondaryPolicy.Proof?): PlanHalt {
        if (proposal.type != "open_app" || proposal.inBurst || proposal.packageName == source.pkg ||
            source.region != null || source.nativeSource != null || source.foreground != null ||
            source.obscured || source.items.isEmpty() || source.items.any { it.editable || it.protectedParent } ||
            !(source.visualEligible || source.visualGate == VisualGate.CHECKABLE) ||
            observed?.admissible() != true || observed.window != source.window ||
            !verifyActionDisplay(observed.display, source.boundDisplay))
            return PlanHalt("SECONDARY_HANDOFF", "无法核实副屏状态，已暂停。请在主屏核对。", "HELD")
        return PlanHalt("NATIVE_HOLD", "尚未打开下一应用。点继续后会重新查看主屏，再决定下一步。", "HELD")
    }

    /** Supported means it is safe to attempt creation, not that the ROM has
     * already provided an independent display, target task or dual focus. */
    fun checkSupport(sdkInt: Int, helperReady: Boolean, supportsActivities: Boolean? = true,
                     islandEnabled: Boolean = true): SecondarySupportResult = when {
        sdkInt < MIN_SDK -> unsupported("SDK_TOO_OLD", "独立副屏需要 Android 14 或更高版本。")
        supportsActivities == null -> unsupported("ROM_UNCONFIRMED", "无法核实系统的副屏支持情况。")
        !supportsActivities -> unsupported("ROM_UNSUPPORTED", "当前系统不支持在副屏启动应用。")
        !islandEnabled -> unsupported("ISLAND_DISABLED", "灵动岛已关闭，无法使用副屏。")
        !helperReady -> unsupported("SHELL_HELPER_UNAVAILABLE", "未检测到可用且已授权的副屏通道。")
        else -> SecondarySupportResult.Supported
    }

    fun verifyActionDisplay(boundDisplayId: Int, actionDisplayId: Int): Boolean =
        boundDisplayId > 0 && boundDisplayId == actionDisplayId
}
