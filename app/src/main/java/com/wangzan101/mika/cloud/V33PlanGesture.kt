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
        val total = durationMs.coerceIn(TouchRoutePolicy.MIN_GAME_PRESS_MS, 4_000L)
        val timedPoints = if (points.size == 1) {
            listOf(Triple(points[0].first, points[0].second, 0L), Triple(points[0].first, points[0].second, total))
        } else {
            val n = points.size
            points.mapIndexed { i, p ->
                Triple(p.first, p.second, total * i / (n - 1))
            }
        }
        val xs = IntArray(timedPoints.size) { timedPoints[it].first }
        val ys = IntArray(timedPoints.size) { timedPoints[it].second }
        val ts = LongArray(timedPoints.size) { timedPoints[it].third }
        return withContext(Dispatchers.IO) {
            runCatching {
                val helper = requireNotNull(shell)
                if (displayId == Display.DEFAULT_DISPLAY) helper.injectMainStroke(xs, ys, ts)
                else helper.injectStroke(displayId, xs, ys, ts)
            }.getOrDefault(false)
        }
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
        val hasRef = proposal.targetRef.isNotBlank()
        val x: Int
        val y: Int
        if (hasRef) {
            val item = frame.target(proposal.targetRef)
            PlanPrivacy.guardVisual(goal, item, proposal.type)
            val box = rect(item, region)
            // v4.4 C08-2: inverse-map validated vision_region_v1 against this frame's crop rect.
            val mapped = proposal.visionRegion?.let { vr ->
                planRequire(vr.fits(frame.boundDisplay, item.bounds1000), "STALE_FRAME", "视觉区域与当前目标不一致。")
                val (px, py) = mapNormalizedRegionToDisplayPx(
                    vr.xMin, vr.yMin, vr.xMax, vr.yMax,
                    cropLeft = region.left, cropTop = region.top, cropWidth = region.width(), cropHeight = region.height(),
                )
                planRequire(region.contains(px.toInt(), py.toInt()) && box.contains(px.toInt(), py.toInt()),
                    "STALE_FRAME", "视觉坐标超出当前目标范围。")
                px.toInt() to py.toInt()
            }
            x = mapped?.first ?: box.centerX()
            y = mapped?.second ?: box.centerY()
            // Relaxed: allow overlapping icon containers/badges without hard-refusing taps.
            planRequire(!proposal.inBurst && box.width() >= 2 && box.height() >= 2 && region.contains(x, y),
                "NO_ACTION_SUPPORT", "屏幕控件位置不够清晰，未执行。")
        } else {
            val nx = requireNotNull(proposal.x) { "missing x" }
            val ny = requireNotNull(proposal.y) { "missing y" }
            x = mapNormX(nx, region)
            y = mapNormY(ny, region)
        }
        var x2 = x
        var y2 = y
        val gameOrCanvas = frame.items.size <= 3 || frame.region != null
        val landscape = region.width() > region.height()
        val duration = when (proposal.type) {
            "tap" -> TouchRoutePolicy.effectivePressMs(TouchRoutePolicy.MIN_GAME_PRESS_MS, landscape, gameOrCanvas)
            "double_tap" -> TouchRoutePolicy.effectivePressMs(TouchRoutePolicy.MIN_GAME_PRESS_MS, landscape, gameOrCanvas)
            "long_press" -> (proposal.durationMs?.toLong() ?: (ViewConfiguration.getLongPressTimeout().toLong() + 150L))
                .coerceIn(250L, 3_000L)
            "swipe" -> {
                val w = region.width()
                val h = region.height()
                when (proposal.direction) {
                    "up" -> y2 = maxOf(y - h / 3, region.top + h / 12)
                    "down" -> y2 = minOf(y + h / 3, region.bottom - h / 12)
                    "left" -> x2 = maxOf(x - w / 3, region.left + w / 12)
                    "right" -> x2 = minOf(x + w / 3, region.right - w / 12)
                    else -> throw PlanHalt("NO_ACTION_SUPPORT", "不支持的滑动方向。")
                }
                planRequire(abs(x - x2) + abs(y - y2) >= minOf(w, h) / 9 &&
                    (if (x != x2) abs(x - x2) >= w / 9 else abs(y - y2) >= h / 9),
                    "NO_ACTION_SUPPORT", "滑动空间不足，未执行。")
                360L
            }
            else -> throw PlanHalt("NO_ACTION_SUPPORT", "不支持该屏幕手势。")
        }
        val swept = Rect(minOf(x, x2), minOf(y, y2), maxOf(x, x2) + 1, maxOf(y, y2) + 1)
        planRequire(region.contains(swept), "STALE_FRAME", "手势超出当前可操作范围。")
        currentCoroutineContext().ensureActive()
        preflight(swept, x, y)
        handoff()
        val preferShell = TouchRoutePolicy.shouldPreferShellTouch(
            displayId = frame.boundDisplay,
            shellAlive = isShellAlive(shell),
            carefulApp = true,
            screenWidth = region.width(),
            screenHeight = region.height(),
            hasGameOrCanvasSurface = gameOrCanvas,
        )
        if (proposal.type == "double_tap") {
            return issueDoubleTapPoints(service, frame.boundDisplay, x, y, duration, preferShell, shell, route)
        }
        val pts = if (proposal.type == "swipe") listOf(x to y, x2 to y2) else listOf(x to y)
        if (preferShell && injectShellSingleStroke(shell, frame.boundDisplay, pts, duration)) {
            route("shell_visual_" + proposal.type)
            if (frame.boundDisplay == Display.DEFAULT_DISPLAY) {
                com.wangzan101.mika.capsule.ControlBorder.ripple(x, y)
            }
            return true
        }
        route("visual_" + proposal.type)
        val stroke = GestureDescription.StrokeDescription(buildStrokePath(pts), 0L, duration)
        return dispatchA11yStrokes(service, frame.boundDisplay, listOf(stroke), x to y)
    }

    /**
     * Direct full-screen dual-channel gesture dispatcher for `tap(x,y)`, `double_tap`,
     * `long_press(x,y,duration_ms)`, `drag(x1,y1,x2,y2,duration_ms)`, and `multi_touch(strokes)`
     * on BOTH primary and virtual secondary displays.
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
    ): Boolean {
        val landscape = displayBounds.width() > displayBounds.height()
        val preferShell = TouchRoutePolicy.shouldPreferShellTouch(
            displayId = displayId,
            shellAlive = isShellAlive(shell),
            carefulApp = false,
            screenWidth = displayBounds.width(),
            screenHeight = displayBounds.height(),
            hasGameOrCanvasSurface = gameOrCanvas,
        )
        currentCoroutineContext().ensureActive()
        return when (proposal.type) {
            "tap" -> {
                val (x, y) = resolvePoint(proposal, displayBounds, targetBox)
                val press = TouchRoutePolicy.effectivePressMs(TouchRoutePolicy.MIN_GAME_PRESS_MS, landscape, gameOrCanvas)
                handoff()
                if (preferShell && injectShellSingleStroke(shell, displayId, listOf(x to y), press)) {
                    route("shell_tap")
                    if (displayId == Display.DEFAULT_DISPLAY) com.wangzan101.mika.capsule.ControlBorder.ripple(x, y)
                    true
                } else {
                    route("a11y_tap")
                    dispatchA11yStrokes(service, displayId,
                        listOf(GestureDescription.StrokeDescription(buildStrokePath(listOf(x to y)), 0L, press)), x to y)
                }
            }
            "double_tap" -> {
                val (x, y) = resolvePoint(proposal, displayBounds, targetBox)
                val press = TouchRoutePolicy.effectivePressMs(TouchRoutePolicy.MIN_GAME_PRESS_MS, landscape, gameOrCanvas)
                handoff()
                issueDoubleTapPoints(service, displayId, x, y, press, preferShell, shell, route)
            }
            "long_press" -> {
                val (x, y) = resolvePoint(proposal, displayBounds, targetBox)
                val duration = (proposal.durationMs?.toLong() ?: (ViewConfiguration.getLongPressTimeout().toLong() + 150L))
                    .coerceIn(250L, 3_000L)
                handoff()
                if (preferShell && injectShellSingleStroke(shell, displayId, listOf(x to y), duration)) {
                    route("shell_long_press")
                    if (displayId == Display.DEFAULT_DISPLAY) com.wangzan101.mika.capsule.ControlBorder.ripple(x, y)
                    true
                } else {
                    route("a11y_long_press")
                    dispatchA11yStrokes(service, displayId,
                        listOf(GestureDescription.StrokeDescription(buildStrokePath(listOf(x to y)), 0L, duration)), x to y)
                }
            }
            "drag" -> {
                val x1 = mapNormX(requireNotNull(proposal.x), displayBounds)
                val y1 = mapNormY(requireNotNull(proposal.y), displayBounds)
                val x2 = mapNormX(requireNotNull(proposal.x2), displayBounds)
                val y2 = mapNormY(requireNotNull(proposal.y2), displayBounds)
                val duration = (proposal.durationMs?.toLong() ?: 420L).coerceIn(100L, 4_000L)
                // Generate smooth intermediate samples for real-finger joystick/slider drags.
                val steps = 8
                val pts = (0..steps).map { i ->
                    val t = i.toFloat() / steps
                    (x1 + ((x2 - x1) * t).roundToInt()) to (y1 + ((y2 - y1) * t).roundToInt())
                }
                handoff()
                if (preferShell && injectShellSingleStroke(shell, displayId, pts, duration)) {
                    route("shell_drag")
                    if (displayId == Display.DEFAULT_DISPLAY) com.wangzan101.mika.capsule.ControlBorder.ripple(x1, y1)
                    true
                } else {
                    route("a11y_drag")
                    dispatchA11yStrokes(service, displayId,
                        listOf(GestureDescription.StrokeDescription(buildStrokePath(listOf(x1 to y1, x2 to y2)), 0L, duration)), x1 to y1)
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
                planRequire(strokes.isNotEmpty(), "NO_ACTION_SUPPORT", "多指手势缺少有效路径。")
                val firstPt = proposal.strokes.first().points.first().let {
                    mapNormX(it.x, displayBounds) to mapNormY(it.y, displayBounds)
                }
                handoff()
                route("a11y_multi_touch")
                dispatchA11yStrokes(service, displayId, strokes, firstPt)
            }
            else -> throw PlanHalt("NO_ACTION_SUPPORT", "不支持该屏幕手势。")
        }
    }

    private fun resolvePoint(proposal: PlanProposal, displayBounds: Rect, targetBox: Rect?): Pair<Int, Int> {
        if (proposal.x != null && proposal.y != null) {
            return mapNormX(proposal.x, displayBounds) to mapNormY(proposal.y, displayBounds)
        }
        val box = requireNotNull(targetBox) { "missing target bounds" }
        return box.centerX() to box.centerY()
    }

    private suspend fun issueDoubleTapPoints(
        service: AccessibilityService,
        displayId: Int,
        x: Int,
        y: Int,
        pressMs: Long,
        preferShell: Boolean,
        shell: IMikaShell?,
        route: (String) -> Unit,
    ): Boolean {
        if (preferShell && injectShellSingleStroke(shell, displayId, listOf(x to y), pressMs)) {
            delay(DOUBLE_TAP_GAP_MS)
            val second = injectShellSingleStroke(shell, displayId, listOf(x to y), pressMs)
            route("shell_double_tap")
            if (displayId == Display.DEFAULT_DISPLAY) com.wangzan101.mika.capsule.ControlBorder.ripple(x, y)
            return second
        }
        route("a11y_double_tap")
        val p1 = buildStrokePath(listOf(x to y))
        val p2 = buildStrokePath(listOf(x to y))
        val s1 = GestureDescription.StrokeDescription(p1, 0L, pressMs)
        val s2 = GestureDescription.StrokeDescription(p2, pressMs + DOUBLE_TAP_GAP_MS, pressMs)
        return dispatchA11yStrokes(service, displayId, listOf(s1, s2), x to y)
    }
}
