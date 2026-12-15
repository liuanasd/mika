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
        val preferShell = shellAlive && TouchRoutePolicy.shouldPreferShellTouch(
            displayId = displayId,
            shellAlive = true,
            carefulApp = true,
            screenWidth = displayBounds.width(),
            screenHeight = displayBounds.height(),
            hasGameOrCanvasSurface = gameOrCanvas,
        )
        currentCoroutineContext().ensureActive()
        fun logGesture(kind: String, usedRoute: String, coords: String) {
            if (com.wangzan101.mika.BuildConfig.APPLICATION_ID.endsWith(".dev")) {
                android.util.Log.i(
                    "MikaPlanV2",
                    "gesture action=$kind route=$usedRoute display=$displayId coords=$coords",
                )
            }
        }
        return when (overrideType) {
            "tap" -> {
                val (x, y) = resolvePoint(proposal, displayBounds, targetBox)
                val press = TouchRoutePolicy.effectivePressMs(TouchRoutePolicy.MIN_GAME_PRESS_MS, landscape, gameOrCanvas)
                handoff()
                if (preferShell && injectShellSingleStroke(shell, displayId, listOf(x to y), press)) {
                    route("shell_tap")
                    logGesture("tap", "shell_tap", "($x,$y)")
                    if (displayId == Display.DEFAULT_DISPLAY) com.wangzan101.mika.capsule.ControlBorder.ripple(x, y)
                    true
                } else {
                    route("a11y_tap")
                    logGesture("tap", "a11y_tap", "($x,$y)")
                    dispatchA11yStrokes(service, displayId,
                        listOf(GestureDescription.StrokeDescription(buildStrokePath(listOf(x to y)), 0L, press)), x to y)
                }
            }
            "double_tap" -> {
                val (x, y) = resolvePoint(proposal, displayBounds, targetBox)
                val press = TouchRoutePolicy.effectivePressMs(TouchRoutePolicy.MIN_GAME_PRESS_MS, landscape, gameOrCanvas)
                handoff()
                val ok = issueDoubleTapPoints(service, displayId, x, y, press, preferShell, shell, route)
                logGesture("double_tap", if (preferShell) "shell_double_tap" else "a11y_double_tap", "($x,$y)")
                ok
            }
            "long_press" -> {
                val (x, y) = resolvePoint(proposal, displayBounds, targetBox)
                val duration = (proposal.durationMs?.toLong() ?: (ViewConfiguration.getLongPressTimeout().toLong() + 150L))
                    .coerceIn(250L, 3_000L)
                handoff()
                if (preferShell && injectShellSingleStroke(shell, displayId, listOf(x to y), duration)) {
                    route("shell_long_press")
                    logGesture("long_press", "shell_long_press", "($x,$y,${duration}ms)")
                    if (displayId == Display.DEFAULT_DISPLAY) com.wangzan101.mika.capsule.ControlBorder.ripple(x, y)
                    true
                } else {
                    route("a11y_long_press")
                    logGesture("long_press", "a11y_long_press", "($x,$y,${duration}ms)")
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
                        val startY = maxOf(cy, displayBounds.top + (h * 68) / 100).coerceIn(minY, maxY)
                        val endY = (startY - (h * 45) / 100).coerceIn(minY, maxY)
                        intArrayOf(cx.coerceIn(minX, maxX), startY, cx.coerceIn(minX, maxX), endY)
                    }
                    "down" -> {
                        val startY = minOf(cy, displayBounds.top + (h * 32) / 100).coerceIn(minY, maxY)
                        val endY = (startY + (h * 45) / 100).coerceIn(minY, maxY)
                        intArrayOf(cx.coerceIn(minX, maxX), startY, cx.coerceIn(minX, maxX), endY)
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
                val duration = (proposal.durationMs?.toLong() ?: 360L).coerceIn(120L, 2_000L)
                val steps = 8
                val pts = (0..steps).map { i ->
                    val t = i.toFloat() / steps
                    (sx + ((ex - sx) * t).roundToInt()) to (sy + ((ey - sy) * t).roundToInt())
                }
                handoff()
                if (preferShell && injectShellSingleStroke(shell, displayId, pts, duration)) {
                    route("shell_" + proposal.type)
                    logGesture(proposal.type, "shell_" + proposal.type, "($sx,$sy)->($ex,$ey)")
                    if (displayId == Display.DEFAULT_DISPLAY) com.wangzan101.mika.capsule.ControlBorder.ripple(sx, sy)
                    true
                } else {
                    route("a11y_" + proposal.type)
                    logGesture(proposal.type, "a11y_" + proposal.type, "($sx,$sy)->($ex,$ey)")
                    dispatchA11yStrokes(service, displayId,
                        listOf(GestureDescription.StrokeDescription(buildStrokePath(listOf(sx to sy, ex to ey)), 0L, duration)), sx to sy)
                }
            }
            "drag" -> {
                val x1 = mapNormX(proposal.x ?: 500, displayBounds)
                val y1 = mapNormY(proposal.y ?: 700, displayBounds)
                val x2 = mapNormX(proposal.x2 ?: 500, displayBounds)
                val y2 = mapNormY(proposal.y2 ?: 300, displayBounds)
                val duration = (proposal.durationMs?.toLong() ?: 420L).coerceIn(100L, 4_000L)
                val steps = 8
                val pts = (0..steps).map { i ->
                    val t = i.toFloat() / steps
                    (x1 + ((x2 - x1) * t).roundToInt()) to (y1 + ((y2 - y1) * t).roundToInt())
                }
                handoff()
                if (preferShell && injectShellSingleStroke(shell, displayId, pts, duration)) {
                    route("shell_drag")
                    logGesture("drag", "shell_drag", "($x1,$y1)->($x2,$y2,${duration}ms)")
                    if (displayId == Display.DEFAULT_DISPLAY) com.wangzan101.mika.capsule.ControlBorder.ripple(x1, y1)
                    true
                } else {
                    route("a11y_drag")
                    logGesture("drag", "a11y_drag", "($x1,$y1)->($x2,$y2,${duration}ms)")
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
