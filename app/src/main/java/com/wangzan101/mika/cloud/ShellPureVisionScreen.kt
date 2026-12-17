package com.wangzan101.mika.cloud

import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.WindowManager
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.TouchRoutePolicy
import com.wangzan101.mika.settings.SafetyPreferences
import com.wangzan101.mika.shell.IMikaShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Unified screen perception & execution interface implemented by both:
 * 1. [ShellPureVisionScreen] — Open-AutoGLM / UI-TARS / scrcpy style Zero-Accessibility
 *    pure-vision driver backed solely by [IMikaShell] (`captureMainScreen` + `injectMainStroke`).
 * 2. [V2PlanScreen] — traditional Accessibility + L2 hybrid driver.
 */
internal interface PlanScreenDriver {
    suspend fun stable(
        launched: String? = null,
        repeatFrame: Boolean = true,
        detour: ProtectedBack.Probe? = null,
        ready: (PlanFrame) -> Boolean = { true },
    ): PlanFrame

    suspend fun observe(
        frame: PlanFrame,
        force: Boolean,
        wantImage: Boolean,
        rebind: Boolean = false,
        refreshAllowed: (() -> Boolean)? = null,
        settleAfterAction: Boolean = false,
    ): V33Observation

    suspend fun afterVisual(
        prior: PlanFrame,
        fresh: PlanFrame,
        settleAllowed: (() -> Boolean)? = null,
    ): PlanFrame

    suspend fun act(
        frame: PlanFrame,
        proposal: PlanProposal,
        expires: Long,
        reserve: () -> Unit,
        handoff: () -> Unit,
        route: (String) -> Unit,
    ): Boolean
}

/**
 * Zero-Accessibility pure-vision screen driver modeled after Open-AutoGLM, UI-TARS,
 * and Genymobile scrcpy:
 * - Zero `AccessibilityService` required (user can keep system Accessibility completely OFF).
 * - Screen capture via `IMikaShell.captureMainScreen()` (native `screencap`, no A11y screenshot).
 * - All gestures via `IMikaShell.injectMainStroke()` (`InputManager.injectInputEvent` with
 *   humanized Gaussian jitter, Bézier ease-in-out curve, and organic pressure/size envelope,
 *   carrying NO `MotionEvent.FLAG_IS_ACCESSIBILITY_EVENT`).
 */
internal class ShellPureVisionScreen(
    private val app: MikaApp,
    private val targets: List<PlanApp>,
    private val goal: String,
    private val current: () -> Boolean,
    private val captureAudit: (String) -> Unit = {},
    private val secondary: SecondarySession? = null,
    private val taskId: String = "",
) : PlanScreenDriver {

    private val genSeq = AtomicLong(1L)

    private fun activeDisplayId(): Int =
        secondary?.takeIf { it.running }?.displayId ?: Display.DEFAULT_DISPLAY

    private fun liveShell(): IMikaShell {
        val sh = app.phone.hub.shell.value
        planRequire(current() && V33PlanGesture.isShellAlive(sh),
            "SHELL_DISCONNECTED", "内置 Shell 通道已断开，请重新激活无线调试或开启无障碍服务。")
        return requireNotNull(sh)
    }

    private fun displayBounds(displayId: Int = Display.DEFAULT_DISPLAY): Rect {
        if (displayId > Display.DEFAULT_DISPLAY) {
            secondary?.currentBounds()?.let { return it }
        }
        return runCatching {
            val wm = app.getSystemService(WindowManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
                Rect(wm.currentWindowMetrics.bounds)
            } else {
                val dm = app.getResources().displayMetrics
                Rect(0, 0, dm.widthPixels.coerceAtLeast(1), dm.heightPixels.coerceAtLeast(1))
            }
        }.getOrElse {
            val dm = app.getResources().displayMetrics
            Rect(0, 0, dm.widthPixels.coerceAtLeast(1), dm.heightPixels.coerceAtLeast(1))
        }
    }

    private fun foregroundPackage(shell: IMikaShell, displayId: Int): Pair<Int, String> {
        val task = runCatching { shell.topTaskId(displayId) }.getOrDefault(-1)
        val pkg = if (task > 0) {
            runCatching { shell.packageOfTask(task) }.getOrNull().orEmpty()
        } else if (displayId > Display.DEFAULT_DISPLAY) {
            secondary?.currentPackage().orEmpty()
        } else ""
        return task to pkg.ifBlank { if (displayId > Display.DEFAULT_DISPLAY) secondary?.currentPackage().orEmpty() else app.packageName }
    }

    private fun resolveAppMeta(pkg: String): Pair<String, PlanApp?> {
        val known = targets.firstOrNull { it.pkg == pkg }
        if (known != null) return known.version to known
        val ver = runCatching {
            val info = app.packageManager.getPackageInfo(pkg, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode.toString()
            else @Suppress("DEPRECATION") info.versionCode.toString()
        }.getOrDefault("1")
        return ver to null
    }

    override suspend fun stable(
        launched: String?,
        repeatFrame: Boolean,
        detour: ProtectedBack.Probe?,
        ready: (PlanFrame) -> Boolean,
    ): PlanFrame = withContext(Dispatchers.IO) {
        val shell = liveShell()
        val deadline = SystemClock.elapsedRealtime() + if (launched != null) 4_500L else 1_200L
        var lastFrame: PlanFrame? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            planRequire(current(), "SESSION_CHANGED", "任务已停止或已过期。")
            val targetDisplay = activeDisplayId()
            val (task, pkg) = foregroundPackage(shell, targetDisplay)
            val bounds = displayBounds(targetDisplay)
            val (version, fgApp) = resolveAppMeta(pkg)
            val onDashboard = targetDisplay == Display.DEFAULT_DISPLAY &&
                (pkg == app.packageName || pkg == "com.wangzan101.mika" || pkg == "com.wangzan101.mika.dev")
            val s1Blocked = !SafetyPreferences.current().allowS1 && isSensitivePackage(pkg)
            val gate = when {
                onDashboard -> VisualGate.DASHBOARD
                s1Blocked -> VisualGate.PRIVATE_APP
                else -> VisualGate.ELIGIBLE
            }
            val gen = genSeq.incrementAndGet()
            val geo = FrameGeometry.fullDisplay(
                displayId = targetDisplay,
                width = bounds.width(),
                height = bounds.height(),
                taskId = task,
                windowId = task.coerceAtLeast(0),
                frameSeq = gen,
            )
            val frame = PlanFrame(
                pkg = pkg,
                version = version,
                stamp = "shell:$targetDisplay:$pkg:$task:$gen",
                window = task.coerceAtLeast(0),
                generation = gen,
                items = emptyList(),
                foreground = fgApp,
                nodeCount = 0,
                visualGate = gate,
                region = if (gate == VisualGate.ELIGIBLE) bounds else null,
                boundDisplay = targetDisplay,
                geometry = geo,
                // Honest capability reporting: pure Shell driver does not advertise unimplemented multi_touch.
                supportsMultiTouch = false,
            )
            lastFrame = frame
            val reachedTarget = launched == null || pkg == launched
            if (reachedTarget && ready(frame)) {
                DevTraceLog.i(
                    "MikaPerception",
                    "engine=shell_pure_vision task_id=$taskId display=$targetDisplay pkg=$pkg task=$task gate=${gate.name} bounds=${bounds.width()}x${bounds.height()}",
                )
                return@withContext frame
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                DevTraceLog.i(
                    "MikaPerception",
                    "engine=shell_pure_vision task_id=$taskId settled_timeout display=$targetDisplay pkg=$pkg launched=$launched gate=${gate.name}",
                )
                return@withContext lastFrame
            }
            delay(220L)
        }
        @Suppress("UNREACHABLE_CODE")
        requireNotNull(lastFrame)
    }

    override suspend fun observe(
        frame: PlanFrame,
        force: Boolean,
        wantImage: Boolean,
        rebind: Boolean,
        refreshAllowed: (() -> Boolean)?,
        settleAfterAction: Boolean,
    ): V33Observation {
        if (!wantImage || !frame.visualEligible || (frame.boundDisplay == Display.DEFAULT_DISPLAY && frame.pkg == app.packageName)) {
            return V33Observation(frame)
        }
        val shell = liveShell()
        if (settleAfterAction) delay(320L)
        val onSecondary = frame.boundDisplay > Display.DEFAULT_DISPLAY && secondary?.running == true &&
            secondary.displayId == frame.boundDisplay
        val vdRes = if (onSecondary) {
            secondary!!.captureCurrentResult(maxBytes = L2_MAX_BYTES, preferFresh = settleAfterAction)
        } else null
        val jpeg = if (onSecondary) {
            vdRes?.jpeg
        } else {
            captureShellJpeg(shell, maxBytes = L2_MAX_BYTES)
        }
        val sourceDetail = if (onSecondary) "vd_imagereader" else "shell_screencap"
        if (jpeg == null) {
            captureAudit("CAPTURE_UNAVAILABLE")
            DevTraceLog.i(
                "MikaPerception",
                "capture_result engine=shell_pure_vision status=UNAVAILABLE detail=$sourceDetail display=${frame.boundDisplay} hasImg=false pkg=${frame.pkg}",
            )
            return V33Observation(frame)
        }
        captureAudit("OK")
        DevTraceLog.i(
            "MikaPerception",
            "capture_result engine=shell_pure_vision status=OK detail=$sourceDetail display=${frame.boundDisplay} hasImg=true imgBytes=${jpeg.size} fresh=${vdRes?.fresh ?: true} seq=${vdRes?.frameSeq ?: frame.generation} pkg=${frame.pkg}",
        )
        val visualDigest = computeContentDHash64(jpeg).ifBlank { planHash(jpeg) }
        val updatedRegion = if (vdRes != null && vdRes.width > 0 && vdRes.height > 0) {
            Rect(0, 0, vdRes.width, vdRes.height)
        } else frame.region
        val updatedGeo = if (vdRes != null && vdRes.width > 0 && vdRes.height > 0) {
            FrameGeometry.fullDisplay(
                displayId = frame.boundDisplay,
                width = vdRes.width,
                height = vdRes.height,
                taskId = frame.geometry?.taskId ?: frame.window,
                windowId = frame.window,
                frameSeq = vdRes.frameSeq,
                fresh = vdRes.fresh,
            )
        } else frame.geometry
        val stampedFrame = PlanFrame(
            pkg = frame.pkg,
            version = frame.version,
            stamp = frame.stamp,
            window = frame.window,
            generation = frame.generation,
            items = frame.items,
            id = frame.id,
            foreground = frame.foreground,
            nodeCount = frame.nodeCount,
            visualGate = frame.visualGate,
            region = updatedRegion,
            nativeSource = frame.nativeSource,
            localTitleDigest = visualDigest,
            loadingIndicator = frame.loadingIndicator,
            boundDisplay = frame.boundDisplay,
            nativeTaps = frame.nativeTaps,
            geometry = updatedGeo,
            supportsMultiTouch = false,
        )
        return V33Observation(stampedFrame, rawJpeg = jpeg)
    }

    override suspend fun afterVisual(
        prior: PlanFrame,
        fresh: PlanFrame,
        settleAllowed: (() -> Boolean)?,
    ): PlanFrame = withContext(Dispatchers.IO) {
        delay(220L)
        if (!fresh.visualEligible || fresh.obscured) return@withContext fresh
        val shell = app.phone.hub.shell.value ?: return@withContext fresh
        if (!V33PlanGesture.isShellAlive(shell)) return@withContext fresh
        val onSecondary = fresh.boundDisplay > Display.DEFAULT_DISPLAY &&
            secondary?.running == true && secondary.displayId == fresh.boundDisplay
        val vdRes = if (onSecondary) {
            secondary?.captureCurrentResult(maxBytes = VisualJpeg.MAX_BYTES, preferFresh = true)
        } else null
        if (onSecondary && vdRes != null && !vdRes.fresh) {
            // Never mistake a stale pre-action VD buffer for a confirmed post-action visual change.
            DevTraceLog.i(
                "MikaPerception",
                "vd_post_action_stale display=${fresh.boundDisplay} seq=${vdRes.frameSeq} pkg=${fresh.pkg}",
            )
            return@withContext PlanFrame(
                pkg = fresh.pkg,
                version = fresh.version,
                stamp = fresh.stamp,
                window = fresh.window,
                generation = fresh.generation,
                items = fresh.items,
                id = fresh.id,
                foreground = fresh.foreground,
                nodeCount = fresh.nodeCount,
                visualGate = fresh.visualGate,
                region = fresh.region,
                nativeSource = fresh.nativeSource,
                localTitleDigest = null,
                loadingIndicator = fresh.loadingIndicator,
                boundDisplay = fresh.boundDisplay,
                nativeTaps = fresh.nativeTaps,
                geometry = fresh.geometry?.copy(frameSeq = vdRes.frameSeq, fresh = false),
                supportsMultiTouch = false,
            )
        }
        val jpeg = if (onSecondary) {
            vdRes?.jpeg
        } else {
            captureShellJpeg(shell, maxBytes = VisualJpeg.MAX_BYTES)
        } ?: return@withContext fresh
        val digest = computeContentDHash64(jpeg).ifBlank { planHash(jpeg) }
        val updatedGeo = if (vdRes != null && vdRes.width > 0 && vdRes.height > 0) {
            FrameGeometry.fullDisplay(
                displayId = fresh.boundDisplay,
                width = vdRes.width,
                height = vdRes.height,
                taskId = fresh.geometry?.taskId ?: fresh.window,
                windowId = fresh.window,
                frameSeq = vdRes.frameSeq,
                fresh = vdRes.fresh,
            )
        } else fresh.geometry
        PlanFrame(
            pkg = fresh.pkg,
            version = fresh.version,
            stamp = fresh.stamp,
            window = fresh.window,
            generation = fresh.generation,
            items = fresh.items,
            id = fresh.id,
            foreground = fresh.foreground,
            nodeCount = fresh.nodeCount,
            visualGate = fresh.visualGate,
            region = if (vdRes != null && vdRes.width > 0 && vdRes.height > 0) Rect(0, 0, vdRes.width, vdRes.height) else fresh.region,
            nativeSource = fresh.nativeSource,
            localTitleDigest = digest,
            loadingIndicator = fresh.loadingIndicator,
            boundDisplay = fresh.boundDisplay,
            nativeTaps = fresh.nativeTaps,
            geometry = updatedGeo,
            supportsMultiTouch = false,
        )
    }

    override suspend fun act(
        frame: PlanFrame,
        proposal: PlanProposal,
        expires: Long,
        reserve: () -> Unit,
        handoff: () -> Unit,
        route: (String) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        val shell = liveShell()
        val liveDisplay = activeDisplayId()
        val targetDisplay = frame.boundDisplay
        if (targetDisplay != liveDisplay) {
            throw PlanHalt("DISPLAY_SWITCHED", "任务已切换屏幕，正在重新识屏。")
        }
        val onSecondary = targetDisplay > Display.DEFAULT_DISPLAY && secondary?.running == true
        if (onSecondary) {
            // Hard display-isolation check (C07-1): secondary actions never leak onto Display 0.
            if (!SecondaryGuard.verifyActionDisplay(secondary!!.displayId, targetDisplay)) {
                throw PlanHalt("DISPLAY_ISOLATION_VIOLATION", "副屏动作目标屏幕不一致，已拦截，未注入主屏。", "HELD")
            }
            secondary.action()
        }
        val bounds = frame.region ?: displayBounds(targetDisplay)
        val antiBanOn = SafetyPreferences.current().antiBanEnabled
        val landscape = bounds.width() > bounds.height()
        val minPressFloor = if (landscape) TouchRoutePolicy.MIN_GAME_PRESS_MS else AntiBanController.TAP_DWELL_MIN_MS

        when (proposal.type) {
            "open_app" -> {
                reserve()
                handoff()
                val targetApp = targets.firstOrNull { it.pkg == proposal.packageName }
                val launchedSecondary = targetApp != null && secondary != null &&
                    secondary.launchOnShell(targetApp)
                if (launchedSecondary) {
                    route("shell_vd_open_app")
                    DevTraceLog.i(
                        "MikaPlanV2",
                        "gesture engine=shell_pure_vision action=open_app route=shell_vd_open_app display=${secondary!!.displayId} pkg=${proposal.packageName} ok=true",
                    )
                    return@withContext true
                }
                val rc = runCatching { shell.startAppOnMain(proposal.packageName, false) }.getOrDefault(3)
                val ok = rc == 0 || launchViaPackageManager(proposal.packageName)
                route("shell_open_app")
                DevTraceLog.i("MikaPlanV2", "gesture engine=shell_pure_vision action=open_app display=0 pkg=${proposal.packageName} rc=$rc ok=$ok")
                ok
            }
            "back" -> {
                reserve()
                handoff()
                val ok = if (onSecondary) {
                    runCatching { shell.injectKey(targetDisplay, KeyEvent.KEYCODE_BACK) }.getOrDefault(false)
                } else {
                    runCatching { shell.injectMainKey(KeyEvent.KEYCODE_BACK) }.getOrDefault(false)
                }
                route(if (onSecondary) "shell_vd_back" else "shell_back")
                DevTraceLog.i("MikaPlanV2", "gesture engine=shell_pure_vision action=back display=$targetDisplay ok=$ok")
                ok
            }
            "home" -> {
                reserve()
                handoff()
                val ok = if (onSecondary) {
                    runCatching { shell.injectKey(targetDisplay, KeyEvent.KEYCODE_HOME) }.getOrDefault(false)
                } else {
                    runCatching { shell.injectMainKey(KeyEvent.KEYCODE_HOME) }.getOrDefault(false)
                }
                route(if (onSecondary) "shell_vd_home" else "shell_home")
                DevTraceLog.i("MikaPlanV2", "gesture engine=shell_pure_vision action=home display=$targetDisplay ok=$ok")
                ok
            }
            "wait", "observe" -> {
                handoff()
                route("shell_wait")
                true
            }
            "tap" -> {
                val (rawX, rawY) = resolvePoint(proposal, bounds)
                val (x, y) = AntiBanController.gaussianPointAround(rawX, rawY, bounds, null, antiBanOn)
                val press = AntiBanController.randomTapDwellMs(antiBanOn, minPressFloor)
                reserve()
                handoff()
                val ok = V33PlanGesture.injectShellSingleStroke(shell, targetDisplay, listOf(x to y), press)
                route(if (onSecondary) "shell_vd_tap" else "shell_tap")
                DevTraceLog.i(
                    "MikaPlanV2",
                    "gesture engine=shell_pure_vision action=tap route=${if (onSecondary) "shell_vd_tap" else "shell_tap"} display=$targetDisplay antiBan=$antiBanOn coords=($x,$y) raw=($rawX,$rawY) jitter=(${x - rawX},${y - rawY}) dwell=${press}ms ok=$ok",
                )
                ok
            }
            "double_tap" -> {
                val (rawX, rawY) = resolvePoint(proposal, bounds)
                val (x1, y1) = AntiBanController.gaussianPointAround(rawX, rawY, bounds, null, antiBanOn)
                val (x2, y2) = AntiBanController.gaussianPointAround(rawX, rawY, bounds, null, antiBanOn)
                val press = AntiBanController.randomTapDwellMs(antiBanOn, minPressFloor)
                val gap = if (antiBanOn) Random.Default.nextLong(65L, 115L) else V33PlanGesture.DOUBLE_TAP_GAP_MS
                reserve()
                handoff()
                val ok1 = V33PlanGesture.injectShellSingleStroke(shell, targetDisplay, listOf(x1 to y1), press)
                delay(gap)
                val ok2 = V33PlanGesture.injectShellSingleStroke(shell, targetDisplay, listOf(x2 to y2), press)
                route(if (onSecondary) "shell_vd_double_tap" else "shell_double_tap")
                DevTraceLog.i("MikaPlanV2", "gesture engine=shell_pure_vision action=double_tap display=$targetDisplay coords=($x1,$y1) ok=${ok1 && ok2}")
                ok1 && ok2
            }
            "long_press" -> {
                val (rawX, rawY) = resolvePoint(proposal, bounds)
                val (x, y) = AntiBanController.gaussianPointAround(rawX, rawY, bounds, null, antiBanOn)
                val dur = (proposal.durationMs?.toLong() ?: 650L).coerceIn(250L, 3_000L)
                reserve()
                handoff()
                val ok = V33PlanGesture.injectShellSingleStroke(shell, targetDisplay, listOf(x to y), dur)
                route(if (onSecondary) "shell_vd_long_press" else "shell_long_press")
                DevTraceLog.i("MikaPlanV2", "gesture engine=shell_pure_vision action=long_press display=$targetDisplay coords=($x,$y) dur=${dur}ms ok=$ok")
                ok
            }
            "swipe", "scroll" -> {
                val rawDir = proposal.direction.ifBlank { if (proposal.type == "scroll") "down" else "up" }
                val fingerDir = if (proposal.type == "scroll") {
                    scrollContentToFingerDirection(rawDir)
                } else {
                    rawDir
                }
                val (sx, sy, ex, ey) = resolveSwipeEndpoints(proposal, bounds, fingerDir)
                val timed = AntiBanController.humanizedBezierStroke(
                    sx, sy, ex, ey, bounds,
                    enabled = antiBanOn,
                    requestedDurationMs = proposal.durationMs?.toLong(),
                )
                reserve()
                handoff()
                val ok = V33PlanGesture.injectShellTimedStroke(shell, targetDisplay, timed)
                route(if (onSecondary) "shell_vd_${proposal.type}" else "shell_${proposal.type}")
                val first = timed.first()
                val last = timed.last()
                DevTraceLog.i(
                    "MikaPlanV2",
                    "gesture engine=shell_pure_vision action=${proposal.type} rawDir=$rawDir fingerDir=$fingerDir route=${if (onSecondary) "shell_vd_${proposal.type}" else "shell_${proposal.type}"} display=$targetDisplay antiBan=$antiBanOn coords=(${first.x},${first.y})->(${last.x},${last.y}) bezierPts=${timed.size} dur=${last.tMs}ms easeInOut=$antiBanOn ok=$ok",
                )
                ok
            }
            "drag" -> {
                val sx = V33PlanGesture.mapNormX(proposal.x ?: 500, bounds)
                val sy = V33PlanGesture.mapNormY(proposal.y ?: 500, bounds)
                val ex = V33PlanGesture.mapNormX(proposal.x2 ?: 500, bounds)
                val ey = V33PlanGesture.mapNormY(proposal.y2 ?: 500, bounds)
                val timed = AntiBanController.humanizedBezierStroke(
                    sx, sy, ex, ey, bounds,
                    enabled = antiBanOn,
                    requestedDurationMs = proposal.durationMs?.toLong() ?: 480L,
                )
                reserve()
                handoff()
                val ok = V33PlanGesture.injectShellTimedStroke(shell, targetDisplay, timed)
                route(if (onSecondary) "shell_vd_drag" else "shell_drag")
                DevTraceLog.i("MikaPlanV2", "gesture engine=shell_pure_vision action=drag display=$targetDisplay ok=$ok")
                ok
            }
            "input_text" -> {
                reserve()
                handoff()
                if (proposal.x != null && proposal.y != null) {
                    val (tx, ty) = AntiBanController.gaussianPointAround(
                        V33PlanGesture.mapNormX(proposal.x, bounds),
                        V33PlanGesture.mapNormY(proposal.y, bounds),
                        bounds, null, antiBanOn,
                    )
                    V33PlanGesture.injectShellSingleStroke(shell, targetDisplay, listOf(tx to ty),
                        AntiBanController.randomTapDwellMs(antiBanOn, minPressFloor))
                    delay(360L)
                }
                var typed = false
                if (onSecondary && com.wangzan101.mika.cap.phone.shell.AsciiTextKeys.supports(proposal.text)) {
                    val asciiRc = runCatching {
                        shell.injectAsciiText(targetDisplay, frame.window, frame.pkg, proposal.text)
                    }.getOrDefault(com.wangzan101.mika.cap.phone.shell.AsciiTextKeys.NOT_SENT)
                    typed = asciiRc == com.wangzan101.mika.cap.phone.shell.AsciiTextKeys.DISPATCHED
                }
                var clipRc = -1
                var pasted = typed
                if (!typed) {
                    clipRc = runCatching { shell.setClipText(proposal.text) }.getOrDefault(2)
                    if (clipRc == 0) {
                        try {
                            delay(120L)
                            pasted = if (onSecondary) {
                                val ctrlRc = runCatching {
                                    shell.injectCtrlKey(targetDisplay, KeyEvent.KEYCODE_V)
                                }.getOrDefault(com.wangzan101.mika.cap.phone.shell.AsciiTextKeys.NOT_SENT)
                                ctrlRc == com.wangzan101.mika.cap.phone.shell.AsciiTextKeys.DISPATCHED ||
                                    runCatching { shell.injectKey(targetDisplay, KeyEvent.KEYCODE_PASTE) }.getOrDefault(false)
                            } else {
                                runCatching { shell.injectMainKey(KeyEvent.KEYCODE_PASTE) }.getOrDefault(false)
                            }
                        } finally {
                            delay(180L)
                            runCatching { shell.restoreClip() }
                        }
                    }
                }
                route(if (onSecondary) "shell_vd_input_text" else "shell_input_text")
                DevTraceLog.i("MikaPlanV2", "gesture engine=shell_pure_vision action=input_text display=$targetDisplay typedAscii=$typed clipRc=$clipRc pasted=$pasted")
                pasted
            }
            else -> {
                handoff()
                route("shell_unsupported")
                false
            }
        }
    }

    private fun launchViaPackageManager(pkg: String): Boolean = runCatching {
        val intent = app.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        app.startActivity(intent)
        true
    }.getOrDefault(false)

    private fun resolvePoint(proposal: PlanProposal, bounds: Rect): Pair<Int, Int> {
        proposal.visionRegion?.let { r ->
            val cx = ((r.xMin + r.xMax) / 2).coerceIn(0, 1000)
            val cy = ((r.yMin + r.yMax) / 2).coerceIn(0, 1000)
            return V33PlanGesture.mapNormX(cx, bounds) to V33PlanGesture.mapNormY(cy, bounds)
        }
        val nx = (proposal.x ?: 500).coerceIn(0, 1000)
        val ny = (proposal.y ?: 500).coerceIn(0, 1000)
        return V33PlanGesture.mapNormX(nx, bounds) to V33PlanGesture.mapNormY(ny, bounds)
    }

    private fun resolveSwipeEndpoints(proposal: PlanProposal, bounds: Rect, dir: String): IntArray {
        val w = bounds.width().coerceAtLeast(1)
        val h = bounds.height().coerceAtLeast(1)
        val cx = proposal.x?.let { V33PlanGesture.mapNormX(it, bounds) } ?: (bounds.left + w / 2)
        val cy = proposal.y?.let { V33PlanGesture.mapNormY(it, bounds) } ?: (bounds.top + h / 2)
        val spanY = (h * 0.42f).roundToInt()
        val spanX = (w * 0.55f).roundToInt()
        return when (dir) {
            "up" -> {
                val sy = (if (proposal.y != null) cy else bounds.top + (h * 0.74f).roundToInt()).coerceIn(bounds.top + 80, bounds.bottom - 80)
                val ey = (sy - spanY).coerceIn(bounds.top + 80, bounds.bottom - 80)
                intArrayOf(cx, sy, cx, ey)
            }
            "down" -> {
                val sy = (if (proposal.y != null) cy else bounds.top + (h * 0.28f).roundToInt()).coerceIn(bounds.top + 80, bounds.bottom - 80)
                val ey = (sy + spanY).coerceIn(bounds.top + 80, bounds.bottom - 80)
                intArrayOf(cx, sy, cx, ey)
            }
            "left" -> {
                val sx = (bounds.left + (w * 0.80f).roundToInt()).coerceIn(bounds.left + 40, bounds.right - 40)
                val ex = (sx - spanX).coerceIn(bounds.left + 40, bounds.right - 40)
                intArrayOf(sx, cy, ex, cy)
            }
            else -> {
                val sx = (bounds.left + (w * 0.20f).roundToInt()).coerceIn(bounds.left + 40, bounds.right - 40)
                val ex = (sx + spanX).coerceIn(bounds.left + 40, bounds.right - 40)
                intArrayOf(sx, cy, ex, cy)
            }
        }
    }

    companion object {
        internal const val L2_MAX_BYTES = 80 * 1024
        private const val MAX_LONG_EDGE = 1080

        private val SENSITIVE_PKG_HINTS = listOf(
            "bank", "alipay", "eg.android.AlipayGphone", "wallet", "pay", "authenticator",
            "keepass", "bitwarden", "1password", "lastpass",
        )

        internal fun isSensitivePackage(pkg: String): Boolean {
            val lower = pkg.lowercase()
            return SENSITIVE_PKG_HINTS.any { lower.contains(it.lowercase()) }
        }

        /**
         * Translates semantic content `scroll(direction)` into physical finger swipe direction:
         * - `scroll("down")` reveals lower content -> finger swipes `"up"`
         * - `scroll("up")` reveals upper content -> finger swipes `"down"`
         * - `scroll("right")` reveals right content -> finger swipes `"left"`
         * - `scroll("left")` reveals left content -> finger swipes `"right"`
         */
        internal const val DHASH_SAME_SCREEN_THRESHOLD = 6

        /**
         * Computes a 64-bit cropped grayscale difference hash (dHash) over the central
         * content band (cropping top 6% status bar and bottom 8% navigation bar) so
         * clock ticks, small scrolls, or minor async UI refreshes produce near-identical
         * hashes (Hamming distance <= 6), while different screens/jobs diverge widely.
         */
        internal fun computeDHash64FromLuma(width: Int, height: Int, lumaAt: (x: Int, y: Int) -> Int): String {
            if (width < 9 || height < 8) return ""
            val cropTop = (height * 6) / 100
            val cropBottom = height - (height * 8) / 100
            val y0 = if (cropBottom - cropTop >= 8) cropTop else 0
            val bandH = if (cropBottom - cropTop >= 8) cropBottom - cropTop else height
            val cols = 9
            val rows = 8
            val grid = IntArray(rows * cols)
            for (r in 0 until rows) {
                val py0 = y0 + (r * bandH) / rows
                val py1 = (y0 + ((r + 1) * bandH) / rows).coerceIn(py0 + 1, y0 + bandH)
                for (c in 0 until cols) {
                    val px0 = (c * width) / cols
                    val px1 = (((c + 1) * width) / cols).coerceIn(px0 + 1, width)
                    val stepY = max(1, (py1 - py0) / 4)
                    val stepX = max(1, (px1 - px0) / 4)
                    var sum = 0L
                    var cnt = 0L
                    var yy = py0
                    while (yy < py1) {
                        var xx = px0
                        while (xx < px1) {
                            sum += lumaAt(xx, yy)
                            cnt++
                            xx += stepX
                        }
                        yy += stepY
                    }
                    grid[r * cols + c] = if (cnt > 0L) (sum / cnt).toInt() else 0
                }
            }
            var bits = 0UL
            var bitIdx = 0
            for (r in 0 until rows) {
                val base = r * cols
                for (c in 0 until 8) {
                    if (grid[base + c] > grid[base + c + 1]) {
                        bits = bits or (1UL shl bitIdx)
                    }
                    bitIdx++
                }
            }
            return "dhash:" + bits.toString(16).padStart(16, '0')
        }

        internal fun computeContentDHash64(jpeg: ByteArray): String {
            if (jpeg.isEmpty()) return ""
            val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
            val bmp = runCatching { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) }.getOrNull() ?: return ""
            return try {
                computeDHash64FromLuma(bmp.width, bmp.height) { x, y ->
                    val p = bmp.getPixel(x, y)
                    (((p shr 16) and 0xff) * 77 + ((p shr 8) and 0xff) * 150 + (p and 0xff) * 29) shr 8
                }
            } finally {
                bmp.recycle()
            }
        }

        internal fun hammingDistanceDHash64(a: String, b: String): Int {
            if (!a.startsWith("dhash:") || !b.startsWith("dhash:")) return Int.MAX_VALUE
            val ua = a.removePrefix("dhash:").toULongOrNull(16) ?: return Int.MAX_VALUE
            val ub = b.removePrefix("dhash:").toULongOrNull(16) ?: return Int.MAX_VALUE
            return (ua xor ub).countOneBits()
        }

        internal fun scrollContentToFingerDirection(contentDirection: String): String =
            when (contentDirection.trim().lowercase()) {
                "down" -> "up"
                "up" -> "down"
                "right" -> "left"
                "left" -> "right"
                else -> "up"
            }

        /**
         * Captures the main physical screen via [IMikaShell.captureMainScreen],
         * downscales to <= 1080px long edge, and compresses to JPEG <= [maxBytes],
         * recycling all native Bitmaps immediately.
         */
        internal suspend fun captureShellJpeg(shell: IMikaShell?, maxBytes: Int = L2_MAX_BYTES): ByteArray? {
            if (!V33PlanGesture.isShellAlive(shell)) return null
            val raw = withContext(Dispatchers.IO) {
                runCatching { requireNotNull(shell).captureMainScreen() }.getOrNull()
            } ?: return null
            if (raw.isEmpty()) return null
            // Helper already downscales & encodes <= 80 KiB JPEG to stay well below Binder 1 MiB limit.
            if (raw.size >= 2 && raw[0] == 0xFF.toByte() && raw[1] == 0xD8.toByte()) {
                val copy = raw.copyOf()
                val stripped = VisualJpeg.stripMetadata(copy)
                if (stripped != null && stripped in 1..maxBytes) {
                    return copy.copyOf(stripped)
                }
                if (raw.size <= maxBytes) return raw
            }
            return withContext(Dispatchers.Default) {
                compressPngToJpeg(raw, maxBytes)
            }
        }

        internal fun compressPngToJpeg(png: ByteArray, maxBytes: Int = L2_MAX_BYTES): ByteArray? {
            val raw = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return null
            var scaled: Bitmap? = null
            return try {
                val longEdge = max(raw.width, raw.height)
                val target = if (longEdge > MAX_LONG_EDGE) {
                    val ratio = MAX_LONG_EDGE.toFloat() / longEdge.toFloat()
                    val nw = (raw.width * ratio).roundToInt().coerceAtLeast(1)
                    val nh = (raw.height * ratio).roundToInt().coerceAtLeast(1)
                    Bitmap.createScaledBitmap(raw, nw, nh, true).also { scaled = it }
                } else raw
                val out = ByteArrayOutputStream(32 * 1024)
                for (q in intArrayOf(78, 66, 54, 42, 32)) {
                    out.reset()
                    target.compress(Bitmap.CompressFormat.JPEG, q, out)
                    if (out.size() <= maxBytes) {
                        return out.toByteArray()
                    }
                }
                out.toByteArray().takeIf { it.size <= maxBytes + 16 * 1024 }
            } finally {
                if (scaled != null && scaled !== raw) scaled?.recycle()
                raw.recycle()
            }
        }
    }
}
