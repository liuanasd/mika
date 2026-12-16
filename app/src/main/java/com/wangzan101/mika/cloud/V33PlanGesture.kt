package com.wangzan101.mika.cloud

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.view.Display
import android.view.ViewConfiguration
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.cap.phone.a11y.TouchRoutePolicy
import com.wangzan101.mika.settings.SafetyPreferences
import com.wangzan101.mika.shell.IMikaShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Dual-channel gesture & multi-touch executor for cloud plans.
 *
 * Primary channel (games / landscape / virtual secondary display / careful apps when shell helper
 * is alive): scrcpy-style real-finger MotionEvent stream via [IMikaShell.injectStroke] /
 * [IMikaShell.injectMainStroke] (backed by `InputManager.injectInputEvent` TOOL_TYPE_FINGER).
 * Hot fallback channel (always available without Shizuku/Shell): [ScreenAccessibility] multi-finger
 * `GestureDescription.StrokeDescription` with `setDisplayId(frame.boundDisplay)` and `>= 65ms` game dwell.
 */
internal object V33PlanGesture {
    internal const val DOUBLE_TAP_GAP_MS = 75L
    @Volatile internal var preferShellTouch: Boolean = true
        private set

    fun setPreferShellTouch(enabled: Boolean) {
        preferShellTouch = enabled
    }

    private fun rect(item: PlanControl, region: Rect): Rect {
        val b = item.bounds1000
        planRequire(b.size == 4 && b.all { it in 0..1000 } && b[0] < b[2] && b[1] < b[3],
            "STALE_FRAME", "无法定位当前屏幕目标。")
        return Rect(
            mapNormX(b[0], region),
            mapNormY(b[1], region),
            mapNormX(b[2], region),
            mapNormY(b[3], region),
        )
    }

    internal fun mapNormAxis(v: Int, start: Int, span: Int): Int {
        val end = (start + span - 1).coerceAtLeast(start)
        return (start + ((span * v.coerceIn(0, 1000).toLong() + 500) / 1000).toInt())
            .coerceIn(start, end)
    }

    internal fun mapNormX(v: Int, bounds: Rect): Int = mapNormAxis(v, bounds.left, bounds.width())

    internal fun mapNormY(v: Int, bounds: Rect): Int = mapNormAxis(v, bounds.top, bounds.height())

    internal fun isShellAlive(shell: IMikaShell?): Boolean = runCatching {
        shell?.asBinder()?.isBinderAlive == true
    }.getOrDefault(false)

    internal suspend fun injectShellSingleStroke(
        shell: IMikaShell?,
        displayId: Int,
        points: List<Pair<Int, Int>>,
        durationMs: Long,
    ): Boolean {
        if (!isShellAlive(shell) || points.isEmpty()) return false
        val total = durationMs.coerceIn(AntiBanController.TAP_DWELL_MIN_MS, 4_000L)
        val timedPoints = if (points.size == 1) {
            listOf(TimedTouchPoint(points[0].first, points[0].second, 0L), TimedTouchPoint(points[0].first, points[0].second, total))
        } else {
            val n = points.size
            points.mapIndexed { i, p ->
                TimedTouchPoint(p.first, p.second, total * i / (n - 1))
            }
        }
        return injectShellTimedStroke(shell, displayId, timedPoints)
    }

    internal suspend fun injectShellTimedStroke(
        shell: IMikaShell?,
        displayId: Int,
        timedPoints: List<TimedTouchPoint>,
    ): Boolean {
        if (!isShellAlive(shell) || timedPoints.isEmpty()) return false
        val xs = IntArray(timedPoints.size) { timedPoints[it].x }
        val ys = IntArray(timedPoints.size) { timedPoints[it].y }
        val ts = LongArray(timedPoints.size) { timedPoints[it].tMs }
        return withContext(Dispatchers.IO) {
            runCatching {
                val helper = requireNotNull(shell)
                if (displayId == Display.DEFAULT_DISPLAY) helper.injectMainStroke(xs, ys, ts)
                else helper.injectStroke(displayId, xs, ys, ts)
            }.getOrDefault(false)
        }
    }

    /**
     * Dispatches a humanized timed Bézier curve through AccessibilityService.
     * Uses piecewise StrokeDescription segments (continueStroke on API 26+) so A11y
     * also follows the true ease-in-out speed profile instead of uniform linear travel.
     */
    private suspend fun dispatchA11yTimedCurve(
        service: AccessibilityService,
        displayId: Int,
        timedPoints: List<TimedTouchPoint>,
    ): Boolean {
        if (timedPoints.size < 2) return false
        val rippleAt = timedPoints.first().let { it.x to it.y }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && timedPoints.size >= 4) {
            // Split into 3 velocity phases (ease-in, cruise, ease-out) chained seamlessly with continueStroke.
            val n = timedPoints.size - 1
            val i1 = (n / 3).coerceAtLeast(1)
            val i2 = (2 * n / 3).coerceAtLeast(i1 + 1)
            val segs = listOf(
                timedPoints.subList(0, i1 + 1),
                timedPoints.subList(i1, i2 + 1),
                timedPoints.subList(i2, timedPoints.size),
            )
            var current: GestureDescription.StrokeDescription? = null
            var ok = true
            for ((idx, seg) in segs.withIndex()) {
                val path = buildStrokePath(seg.map { it.x to it.y })
                val dur = (seg.last().tMs - seg.first().tMs).coerceAtLeast(16L)
                val willContinue = idx < segs.lastIndex
                current = if (current == null) {
                    GestureDescription.StrokeDescription(path, 0L, dur, willContinue)
                } else {
                    current.continueStroke(path, 0L, dur, willContinue)
                }
                val dispatched = dispatchA11yStrokes(
                    service,
                    displayId,
                    listOf(current),
                    rippleAt = if (idx == 0) rippleAt else null,
                )
                if (!dispatched) {
                    ok = false
                    break
                }
            }
            return ok
        }
        val path = buildStrokePath(timedPoints.map { it.x to it.y })
        val totalDur = timedPoints.last().tMs.coerceAtLeast(100L)
        return dispatchA11yStrokes(
            service,
            displayId,
            listOf(GestureDescription.StrokeDescription(path, 0L, totalDur)),
            rippleAt,
        )
    }

    private suspend fun dispatchA11yStrokes(
        service: AccessibilityService,
        displayId: Int,
        strokes: List<GestureDescription.StrokeDescription>,
        rippleAt: Pair<Int, Int>? = null,
    ): Boolean {
        if (strokes.isEmpty()) return false
        if (service is ScreenAccessibility) {
            val ok = service.dispatchStrokes(displayId, strokes)
            if (ok && rippleAt != null && displayId == Display.DEFAULT_DISPLAY) {
                com.wangzan101.mika.capsule.ControlBorder.ripple(rippleAt.first, rippleAt.second)
            }
            return ok
        }
        val builder = GestureDescription.Builder()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) builder.setDisplayId(displayId)
        else if (displayId != Display.DEFAULT_DISPLAY) return false
        strokes.forEach(builder::addStroke)
        val gesture = builder.build()
        val maxEnd = strokes.maxOf { it.startTime + it.duration }
        return withTimeoutOrNull(maxEnd + 1_400L) {
            suspendCancellableCoroutine { waiting ->
                val callback = object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription) {
                        if (waiting.isActive) waiting.resume(true)
                    }
                    override fun onCancelled(gestureDescription: GestureDescription) {
                        if (waiting.isActive) waiting.resume(false)
                    }
                }
                if (service.dispatchGesture(gesture, callback, null)) {
                    if (rippleAt != null && displayId == Display.DEFAULT_DISPLAY) {
                        com.wangzan101.mika.capsule.ControlBorder.ripple(rippleAt.first, rippleAt.second)
                    }
                } else if (waiting.isActive) {
                    waiting.resume(false)
                }
            }
        } ?: false
    }

    private fun buildStrokePath(points: List<Pair<Int, Int>>): Path = Path().apply {
        moveTo(points.first().first.toFloat(), points.first().second.toFloat())
        points.drop(1).forEach { lineTo(it.first.toFloat(), it.second.toFloat()) }
    }

    /** Visual L2/L3 gesture bound to a frame crop rect (supports ref, vision_region, or direct normalized x,y). */
    suspend fun issue(
        service: AccessibilityService,
        frame: PlanFrame,
        proposal: PlanProposal,
        goal: String,
        preflight: (Rect, Int, Int) -> Unit,
        handoff: () -> Unit,
        route: (String) -> Unit,
        shell: IMikaShell? = null,
    ): Boolean {
        val region = requireNotNull(frame.region)
        val targetItem = proposal.targetRef.takeIf { it.isNotBlank() }?.let { ref ->
            frame.items.firstOrNull { it.ref == ref }
        }
        if (targetItem != null) {
            PlanPrivacy.guardVisual(goal, targetItem, proposal.type)
        }
        val targetBox = targetItem?.takeIf { it.bounds1000.size == 4 }?.let { rect(it, region) }
        val gameOrCanvas = frame.items.size <= 3 || frame.region != null
        return issueDirect(
            service = service,
            displayId = frame.boundDisplay,
            displayBounds = region,
            proposal = proposal,
            gameOrCanvas = gameOrCanvas,
            handoff = {
                preflight(region, region.centerX(), region.centerY())
                handoff()
            },
            route = route,
            shell = shell,
            targetBox = targetBox,
        )
    }

    /**
     * Unified dual-channel gesture dispatcher for `tap`, `double_tap`, `long_press`,
     * `swipe`, `scroll`, `drag`, and `multi_touch` on BOTH primary and virtual secondary displays.
     * Prefers Shizuku/Shell InputManager.injectInputEvent when alive, hot-falls back to A11y dispatchGesture.
     */
    suspend fun issueDirect(
        service: AccessibilityService,
        displayId: Int,
        displayBounds: Rect,
        proposal: PlanProposal,
        gameOrCanvas: Boolean,
        handoff: () -> Unit,
        route: (String) -> Unit,
        shell: IMikaShell? = null,
        targetBox: Rect? = null,
        overrideType: String = proposal.type,
    ): Boolean {
        val landscape = displayBounds.width() > displayBounds.height()
        val shellAlive = isShellAlive(shell)
        val antiBanOn = SafetyPreferences.current().antiBanEnabled
        val minPressFloor = if (landscape || gameOrCanvas) TouchRoutePolicy.MIN_GAME_PRESS_MS else AntiBanController.TAP_DWELL_MIN_MS
        val preferShell = preferShellTouch && shellAlive && TouchRoutePolicy.shouldPreferShellTouch(
            displayId = displayId,
            shellAlive = true,
            carefulApp = true,
            screenWidth = displayBounds.width(),
            screenHeight = displayBounds.height(),
            hasGameOrCanvasSurface = gameOrCanvas,
        )
        currentCoroutineContext().ensureActive()
        fun logGesture(kind: String, usedRoute: String, detail: String) {
            DevTraceLog.i(
                "MikaPlanV2",
                "gesture action=$kind route=$usedRoute display=$displayId antiBan=$antiBanOn $detail",
            )
        }
        return when (overrideType) {
            "tap" -> {
                val (rawX, rawY) = resolvePoint(proposal, displayBounds, targetBox)
                val (x, y) = AntiBanController.gaussianPointAround(rawX, rawY, displayBounds, targetBox, antiBanOn)
                val press = AntiBanController.randomTapDwellMs(antiBanOn, minPressFloor)
                val detail = "coords=($x,$y) raw=($rawX,$rawY) jitter=(${x - rawX},${y - rawY}) dwell=${press}ms"
                handoff()
                if (preferShell && injectShellSingleStroke(shell, displayId, listOf(x to y), press)) {
                    route("shell_tap")
                    logGesture("tap", "shell_tap", detail)
                    if (displayId == Display.DEFAULT_DISPLAY) com.wangzan101.mika.capsule.ControlBorder.ripple(x, y)
                    true
                } else {
                    route("a11y_tap")
                    val ok = dispatchA11yStrokes(service, displayId,
                        listOf(GestureDescription.StrokeDescription(buildStrokePath(listOf(x to y)), 0L, press)), x to y)
                    logGesture("tap", "a11y_tap", "$detail ok=$ok")
                    ok
                }
            }
            "double_tap" -> {
                val (rawX, rawY) = resolvePoint(proposal, displayBounds, targetBox)
                val (x, y) = AntiBanController.gaussianPointAround(rawX, rawY, displayBounds, targetBox, antiBanOn)
                val press = AntiBanController.randomTapDwellMs(antiBanOn, minPressFloor)
                val gapMs = if (antiBanOn) Random.Default.nextLong(65L, 111L) else DOUBLE_TAP_GAP_MS
                handoff()
                val ok = issueDoubleTapPoints(service, displayId, x, y, press, gapMs, antiBanOn, displayBounds, preferShell, shell, route)
                logGesture(
                    "double_tap",
                    if (preferShell) "shell_double_tap" else "a11y_double_tap",
                    "coords=($x,$y) jitter=(${x - rawX},${y - rawY}) dwell=${press}ms gap=${gapMs}ms",
                )
                ok
            }
            "long_press" -> {
                val (rawX, rawY) = resolvePoint(proposal, displayBounds, targetBox)
                val (x, y) = AntiBanController.gaussianPointAround(rawX, rawY, displayBounds, targetBox, antiBanOn)
                val baseDuration = (proposal.durationMs?.toLong() ?: (ViewConfiguration.getLongPressTimeout().toLong() + 150L))
                    .coerceIn(250L, 3_000L)
                val duration = if (antiBanOn) {
                    val jitter = (baseDuration * 0.08).toLong().coerceAtLeast(15L)
                    Random.Default.nextLong((baseDuration - jitter).coerceAtLeast(250L), (baseDuration + jitter).coerceAtMost(3_000L) + 1)
                } else baseDuration
                val detail = "coords=($x,$y) jitter=(${x - rawX},${y - rawY}) dwell=${duration}ms"
                handoff()
                if (preferShell && injectShellSingleStroke(shell, displayId, listOf(x to y), duration)) {
                    route("shell_long_press")
                    logGesture("long_press", "shell_long_press", detail)
                    if (displayId == Display.DEFAULT_DISPLAY) com.wangzan101.mika.capsule.ControlBorder.ripple(x, y)
                    true
                } else {
                    route("a11y_long_press")
                    logGesture("long_press", "a11y_long_press", detail)
                    dispatchA11yStrokes(service, displayId,
                        listOf(GestureDescription.StrokeDescription(buildStrokePath(listOf(x to y)), 0L, duration)), x to y)
                }
            }
            "swipe", "scroll" -> {
                val w = displayBounds.width().coerceAtLeast(10)
                val h = displayBounds.height().coerceAtLeast(10)
                val cx = when {
                    proposal.x != null -> mapNormX(proposal.x, displayBounds)
                    targetBox != null && targetBox.width() > 4 -> targetBox.centerX().coerceIn(displayBounds.left, displayBounds.right - 1)
                    else -> displayBounds.centerX()
                }
                val cy = when {
                    proposal.y != null -> mapNormY(proposal.y, displayBounds)
                    targetBox != null && targetBox.height() > 4 -> targetBox.centerY().coerceIn(displayBounds.top, displayBounds.bottom - 1)
                    else -> displayBounds.centerY()
                }
                val dir = proposal.direction.ifBlank { "up" }
                // For scroll: direction="down" means reveal lower content (finger swipes upward);
                // direction="up" means reveal upper content (finger swipes downward).
                val fingerDir = if (proposal.type == "scroll") {
                    when (dir) {
                        "down" -> "up"
                        "up" -> "down"
                        else -> dir
                    }
                } else dir
                val padX = (w / 12).coerceAtLeast(12)
                val padY = (h / 10).coerceAtLeast(24)
                val minX = displayBounds.left + padX
                val maxX = (displayBounds.right - padX).coerceAtLeast(minX + 1)
                val minY = displayBounds.top + padY
                val maxY = (displayBounds.bottom - padY).coerceAtLeast(minY + 1)
                val (sx, sy, ex, ey) = when (fingerDir) {
                    "up" -> {
                        val travelPct = if (antiBanOn) Random.Default.nextInt(36, 57) else 45
                        val startPct = if (antiBanOn) Random.Default.nextInt(64, 78) else 68
                        val laneX = if (antiBanOn && (proposal.x == null || proposal.x in 460..540)) {
                            displayBounds.left + (w * Random.Default.nextInt(36, 69)) / 100
                        } else cx
                        val driftX = if (antiBanOn) Random.Default.nextInt(-(w * 9) / 100, (w * 9) / 100 + 1) else 0
                        val startY = maxOf(cy, displayBounds.top + (h * startPct) / 100).coerceIn(minY, maxY)
                        val endY = (startY - (h * travelPct) / 100).coerceIn(minY, maxY)
                        intArrayOf(laneX.coerceIn(minX, maxX), startY, (laneX + driftX).coerceIn(minX, maxX), endY)
                    }
                    "down" -> {
                        val travelPct = if (antiBanOn) Random.Default.nextInt(36, 57) else 45
                        val startPct = if (antiBanOn) Random.Default.nextInt(24, 38) else 32
                        val laneX = if (antiBanOn && (proposal.x == null || proposal.x in 460..540)) {
                            displayBounds.left + (w * Random.Default.nextInt(36, 69)) / 100
                        } else cx
                        val driftX = if (antiBanOn) Random.Default.nextInt(-(w * 9) / 100, (w * 9) / 100 + 1) else 0
                        val startY = minOf(cy, displayBounds.top + (h * startPct) / 100).coerceIn(minY, maxY)
                        val endY = (startY + (h * travelPct) / 100).coerceIn(minY, maxY)
                        intArrayOf(laneX.coerceIn(minX, maxX), startY, (laneX + driftX).coerceIn(minX, maxX), endY)
                    }
                    "left" -> {
                        val startX = maxOf(cx, displayBounds.left + (w * 72) / 100).coerceIn(minX, maxX)
                        val endX = (startX - (w * 50) / 100).coerceIn(minX, maxX)
                        intArrayOf(startX, cy.coerceIn(minY, maxY), endX, cy.coerceIn(minY, maxY))
                    }
                    "right" -> {
                        val startX = minOf(cx, displayBounds.left + (w * 28) / 100).coerceIn(minX, maxX)
                        val endX = (startX + (w * 50) / 100).coerceIn(minX, maxX)
                        intArrayOf(startX, cy.coerceIn(minY, maxY), endX, cy.coerceIn(minY, maxY))
                    }
                    else -> {
                        val startY = (displayBounds.top + (h * 70) / 100).coerceIn(minY, maxY)
                        val endY = (displayBounds.top + (h * 25) / 100).coerceIn(minY, maxY)
                        intArrayOf(displayBounds.centerX(), startY, displayBounds.centerX(), endY)
                    }
                }
                val timedPts = AntiBanController.humanizedBezierStroke(
                    sx = sx, sy = sy, ex = ex, ey = ey,
                    displayBounds = displayBounds,
                    enabled = antiBanOn,
                    requestedDurationMs = proposal.durationMs?.toLong(),
                )
                val dur = timedPts.last().tMs
                val detail = "coords=(${timedPts.first().x},${timedPts.first().y})->(${timedPts.last().x},${timedPts.last().y}) bezierPts=${timedPts.size} dur=${dur}ms easeInOut=$antiBanOn"
                handoff()
                if (preferShell && injectShellTimedStroke(shell, displayId, timedPts)) {
                    route("shell_" + proposal.type)
                    logGesture(proposal.type, "shell_" + proposal.type, detail)
                    if (displayId == Display.DEFAULT_DISPLAY) com.wangzan101.mika.capsule.ControlBorder.ripple(timedPts.first().x, timedPts.first().y)
                    true
                } else {
                    route("a11y_" + proposal.type)
                    logGesture(proposal.type, "a11y_" + proposal.type, detail)
                    dispatchA11yTimedCurve(service, displayId, timedPts)
                }
            }
            "drag" -> {
                val x1 = mapNormX(proposal.x ?: 500, displayBounds)
                val y1 = mapNormY(proposal.y ?: 700, displayBounds)
                val x2 = mapNormX(proposal.x2 ?: 500, displayBounds)
                val y2 = mapNormY(proposal.y2 ?: 300, displayBounds)
                val timedPts = AntiBanController.humanizedBezierStroke(
                    sx = x1, sy = y1, ex = x2, ey = y2,
                    displayBounds = displayBounds,
                    enabled = antiBanOn,
                    requestedDurationMs = proposal.durationMs?.toLong(),
                )
                val dur = timedPts.last().tMs
                val detail = "coords=(${timedPts.first().x},${timedPts.first().y})->(${timedPts.last().x},${timedPts.last().y}) bezierPts=${timedPts.size} dur=${dur}ms easeInOut=$antiBanOn"
                handoff()
                if (preferShell && injectShellTimedStroke(shell, displayId, timedPts)) {
                    route("shell_drag")
                    logGesture("drag", "shell_drag", detail)
                    if (displayId == Display.DEFAULT_DISPLAY) com.wangzan101.mika.capsule.ControlBorder.ripple(timedPts.first().x, timedPts.first().y)
                    true
                } else {
                    route("a11y_drag")
                    logGesture("drag", "a11y_drag", detail)
                    dispatchA11yTimedCurve(service, displayId, timedPts)
                }
            }
            "multi_touch" -> {
                val strokes = proposal.strokes.map { st ->
                    val mappedPts = st.points.map { pt ->
                        mapNormX(pt.x, displayBounds) to mapNormY(pt.y, displayBounds)
                    }
                    val startMs = st.startMs.toLong().coerceIn(0L, 3_000L)
                    val durMs = maxOf(st.durationMs.toLong().coerceIn(50L, 4_000L), TouchRoutePolicy.MIN_GAME_PRESS_MS)
                    GestureDescription.StrokeDescription(buildStrokePath(mappedPts), startMs, durMs)
                }
                if (strokes.isEmpty()) return false
                val firstPt = proposal.strokes.first().points.first().let {
                    mapNormX(it.x, displayBounds) to mapNormY(it.y, displayBounds)
                }
                handoff()
                route("a11y_multi_touch")
                logGesture("multi_touch", "a11y_multi_touch", "strokes=${strokes.size}")
                dispatchA11yStrokes(service, displayId, strokes, firstPt)
            }
            else -> false
        }
    }

    private fun resolvePoint(proposal: PlanProposal, displayBounds: Rect, targetBox: Rect?): Pair<Int, Int> {
        proposal.visionRegion?.let { vr ->
            val (px, py) = mapNormalizedRegionToDisplayPx(
                vr.xMin, vr.yMin, vr.xMax, vr.yMax,
                cropLeft = displayBounds.left, cropTop = displayBounds.top,
                cropWidth = displayBounds.width(), cropHeight = displayBounds.height(),
            )
            return px.toInt().coerceIn(displayBounds.left, (displayBounds.right - 1).coerceAtLeast(displayBounds.left)) to
                py.toInt().coerceIn(displayBounds.top, (displayBounds.bottom - 1).coerceAtLeast(displayBounds.top))
        }
        if (proposal.x != null && proposal.y != null) {
            return mapNormX(proposal.x, displayBounds) to mapNormY(proposal.y, displayBounds)
        }
        if (targetBox != null && targetBox.width() > 0 && targetBox.height() > 0) {
            return targetBox.centerX().coerceIn(displayBounds.left, (displayBounds.right - 1).coerceAtLeast(displayBounds.left)) to
                targetBox.centerY().coerceIn(displayBounds.top, (displayBounds.bottom - 1).coerceAtLeast(displayBounds.top))
        }
        return displayBounds.centerX() to displayBounds.centerY()
    }

    private suspend fun issueDoubleTapPoints(
        service: AccessibilityService,
        displayId: Int,
        x: Int,
        y: Int,
        pressMs: Long,
        gapMs: Long,
        antiBanOn: Boolean,
        displayBounds: Rect,
        preferShell: Boolean,
        shell: IMikaShell?,
        route: (String) -> Unit,
    ): Boolean {
        val (x2, y2) = if (antiBanOn) {
            (x + AntiBanController.gaussianDelta(1.5, 3)).coerceIn(displayBounds.left + 2, (displayBounds.right - 2).coerceAtLeast(displayBounds.left + 2)) to
                (y + AntiBanController.gaussianDelta(1.5, 3)).coerceIn(displayBounds.top + 2, (displayBounds.bottom - 2).coerceAtLeast(displayBounds.top + 2))
        } else x to y
        if (preferShell && injectShellSingleStroke(shell, displayId, listOf(x to y), pressMs)) {
            delay(gapMs)
            val second = injectShellSingleStroke(shell, displayId, listOf(x2 to y2), pressMs)
            route("shell_double_tap")
            if (displayId == Display.DEFAULT_DISPLAY) com.wangzan101.mika.capsule.ControlBorder.ripple(x, y)
            return second
        }
        route("a11y_double_tap")
        val p1 = buildStrokePath(listOf(x to y))
        val p2 = buildStrokePath(listOf(x2 to y2))
        val s1 = GestureDescription.StrokeDescription(p1, 0L, pressMs)
        val s2 = GestureDescription.StrokeDescription(p2, pressMs + gapMs, pressMs)
        return dispatchA11yStrokes(service, displayId, listOf(s1, s2), x to y)
    }
}
