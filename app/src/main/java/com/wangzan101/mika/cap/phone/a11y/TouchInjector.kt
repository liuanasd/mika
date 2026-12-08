package com.wangzan101.mika.cap.phone.a11y

import android.graphics.Path
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.cap.phone.a11y.AndroidScreen.Companion.WEB_VIEW
import com.wangzan101.mika.cap.phone.a11y.AndroidScreen.EventClock
import com.wangzan101.mika.core.cap.phone.GesturePacing
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

// 底层触摸:无障碍点击、手势,不行时由内置助手注入触摸。都是 [AndroidScreen] 上的扩展,和它同包。

internal fun AndroidScreen.isClickableTarget(node: AccessibilityNodeInfo): Boolean =
    node.isEnabled && (node.isClickable || node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })

/** 坐标点击无反应时,反查该点处最小的可点控件改走无障碍点击;命中对外/不可逆按钮或大容器时不补点。 */
internal fun AndroidScreen.clickNodeAt(x: Int, y: Int, clock: EventClock): Boolean {
    if (!hasDisplay || handedOver() || textInput.imeBounds()?.contains(x, y) == true) return false
    val window = ScreenReader.contentWindows(windows()).firstOrNull {
        Rect().also(it::getBoundsInScreen).contains(x, y)
    }?.takeIf { it.type == AccessibilityWindowInfo.TYPE_APPLICATION } ?: return false
    val entries = ScreenReader.read(listOf(window), screenWidth, screenHeight).entries
    val rect = Rect()
    val hitEntries = entries.filter { entry ->
        entry.node.getBoundsInScreen(rect)
        rect.intersect(0, 0, screenWidth, screenHeight) && rect.contains(x, y)
    }
    if (hitEntries.isEmpty()) return false
    if (hitEntries.any { ClickFallback.mayBeOutward(it.element.name, it.locator.resourceId, clickable = it.element.clickable) }) return false
    val seen = HashSet<AccessibilityNodeInfo>()
    val candidates = mutableListOf<ClickFallback.Candidate<AccessibilityNodeInfo>>()
    for (entry in hitEntries) {
        val target = ancestorOrSelf(entry.node) { isClickableTarget(it) } ?: continue
        if (!seen.add(target) || !target.isVisibleToUser) continue
        target.getBoundsInScreen(rect)
        if (!rect.intersect(0, 0, screenWidth, screenHeight) || rect.isEmpty) continue
        candidates += ClickFallback.Candidate(
            item = target,
            left = rect.left, top = rect.top, right = rect.right, bottom = rect.bottom,
            label = ScreenReader.labelOf(target).ifBlank { entry.element.name.ifBlank { null } },
            resourceId = target.viewIdResourceName ?: entry.locator.resourceId,
            scrollable = target.isScrollable,
            webView = target.className == WEB_VIEW,
        )
    }
    val picked = ClickFallback.pickTarget(x, y, screenWidth, screenHeight, candidates) ?: return false
    clock.mark()
    return picked.performAction(AccessibilityNodeInfo.ACTION_CLICK).also { clicked ->
        if (clicked) TouchRippleBus.emit(x, y, screenWidth, screenHeight, displayId)
    }
}

/** 优先对节点(或最近的可点祖先)发点击;高风控 careful App 优先注入真人触摸手势(含真实 MotionEvent),失败再退回无障碍点击。 */
internal suspend fun AndroidScreen.click(node: AccessibilityNodeInfo): Boolean {
    val gp = currentGesturePacing()
    val target = ancestorOrSelf(node) { isClickableTarget(it) }
    val rect = android.graphics.Rect().also { node.getBoundsInScreen(it) }
    if (prefersTouchGesture() && !rect.isEmpty) {
        if (touch(gp.within(rect.left, rect.top, rect.right, rect.bottom))) return true
        return (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)).also { ok ->
            if (ok && !rect.isEmpty) TouchRippleBus.emit(rect.centerX(), rect.centerY(), screenWidth, screenHeight, displayId)
        }
    }
    if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
        if (!rect.isEmpty) TouchRippleBus.emit(rect.centerX(), rect.centerY(), screenWidth, screenHeight, displayId)
        return true
    }
    return touch(gp.within(rect.left, rect.top, rect.right, rect.bottom))
}

internal suspend fun AndroidScreen.tapAt(x: Int, y: Int): Boolean = touch(currentGesturePacing().near(x, y))

/**
 * 轻量探测当前顶部应用窗口是否为无控件自绘界面（游戏 SurfaceView / GLSurfaceView / TextureView 等）。
 * 控制遍历节点上限，避免增加额外感知耗时。
 */
internal fun AndroidScreen.isGameOrCanvasScreen(): Boolean = runCatching {
    val appWindows = ScreenReader.contentWindows(windows())
        .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
    if (appWindows.isEmpty()) return@runCatching true
    val classes = ArrayList<String>(16)
    var count = 0
    val queue = ArrayDeque<AccessibilityNodeInfo>()
    appWindows.firstNotNullOfOrNull { it.root }?.let(queue::addLast)
    while (queue.isNotEmpty() && count < 16) {
        val node = queue.removeFirst()
        count++
        node.className?.toString()?.let(classes::add)
        for (i in 0 until minOf(node.childCount, 8)) {
            node.getChild(i)?.let(queue::addLast)
        }
    }
    TouchRoutePolicy.isGameOrCanvasTree(count, classes)
}.getOrDefault(false)

internal fun AndroidScreen.prefersShellTouch(hasGameOrCanvas: Boolean = isGameOrCanvasScreen()): Boolean =
    TouchRoutePolicy.shouldPreferShellTouch(
        displayId = displayId,
        shellAlive = isShellBinderAlive(),
        carefulApp = prefersTouchGesture(),
        screenWidth = screenWidth,
        screenHeight = screenHeight,
        hasGameOrCanvasSurface = hasGameOrCanvas,
    )

/**
 * 在这一点上点一下:先停一会儿再落指,按住一小会儿。
 * careful App、横屏（screenWidth > screenHeight）及自绘游戏界面优先走内置助手注入真实触摸帧(SOURCE_TOUCHSCREEN),
 * 确保与虚拟屏旋转坐标系一致且不被引擎/风控吞点;失败后再热降级回无障碍手势。
 */
internal suspend fun AndroidScreen.touch(at: Pair<Int, Int>): Boolean {
    if (screenWidth <= 0 || screenHeight <= 0) return false
    val rawX = at.first.coerceIn(0, screenWidth - 1)
    val rawY = at.second.coerceIn(0, screenHeight - 1)
    val (cx, cy) = if (mainScreenMode) OverlayExclusion.sanitizeMainScreenPoint(a11y, rawX, rawY, screenWidth, screenHeight) else rawX to rawY
    TouchRippleBus.emit(cx, cy, screenWidth, screenHeight, displayId)
    val gp = currentGesturePacing()
    delay(gp.approach())
    val landscape = screenWidth > screenHeight && screenWidth > 0 && screenHeight > 0
    val gameOrCanvas = isGameOrCanvasScreen()
    val press = TouchRoutePolicy.effectivePressMs(gp.press(), landscape, gameOrCanvas)
    if (prefersShellTouch(gameOrCanvas)) {
        if (injectStroke(listOf(GesturePacing.Point(cx.toDouble(), cy.toDouble(), 0), GesturePacing.Point(cx.toDouble(), cy.toDouble(), press)))) return true
        if (safeInjectTap(cx, cy)) return true
        return a11y.gesture(displayId, Path().apply { moveTo(cx.toFloat(), cy.toFloat()) }, press)
    }
    if (a11y.gesture(displayId, Path().apply { moveTo(cx.toFloat(), cy.toFloat()) }, press)) return true
    if (gp.paced && injectStroke(listOf(GesturePacing.Point(cx.toDouble(), cy.toDouble(), 0), GesturePacing.Point(cx.toDouble(), cy.toDouble(), press)))) return true
    return safeInjectTap(cx, cy)
}

/** 强制优先经内置助手注入真实触摸帧，失败才退回无障碍手势（用于 ACTION_CLICK/无障碍手势兜底通道切换）。 */
internal suspend fun AndroidScreen.touchViaShellFirst(at: Pair<Int, Int>): Boolean {
    if (screenWidth <= 0 || screenHeight <= 0) return false
    val rawX = at.first.coerceIn(0, screenWidth - 1)
    val rawY = at.second.coerceIn(0, screenHeight - 1)
    val (cx, cy) = if (mainScreenMode) OverlayExclusion.sanitizeMainScreenPoint(a11y, rawX, rawY, screenWidth, screenHeight) else rawX to rawY
    TouchRippleBus.emit(cx, cy, screenWidth, screenHeight, displayId)
    val gp = currentGesturePacing()
    delay(gp.approach())
    val landscape = screenWidth > screenHeight && screenWidth > 0 && screenHeight > 0
    val press = TouchRoutePolicy.effectivePressMs(gp.press(), landscape, isGameOrCanvasScreen())
    if (isShellBinderAlive()) {
        if (injectStroke(listOf(GesturePacing.Point(cx.toDouble(), cy.toDouble(), 0), GesturePacing.Point(cx.toDouble(), cy.toDouble(), press)))) return true
        if (safeInjectTap(cx, cy)) return true
    }
    return a11y.gesture(displayId, Path().apply { moveTo(cx.toFloat(), cy.toFloat()) }, press)
}

/**
 * 一根手指沿 [points] 滑动。有节奏或处于横屏/游戏界面时优先由内置助手逐点注入(InputManager TOOL_TYPE_FINGER);
 * 助手断开或注不了时瞬间热降级回无障碍手势。
 */
internal suspend fun AndroidScreen.drag(points: List<Pair<Int, Int>>, durationMs: Long, bow: Boolean): Boolean {
    if (screenWidth <= 0 || screenHeight <= 0 || points.isEmpty()) return false
    val clamped = points.map { (px, py) ->
        val rx = px.coerceIn(0, screenWidth - 1)
        val ry = py.coerceIn(0, screenHeight - 1)
        if (mainScreenMode) OverlayExclusion.sanitizeMainScreenPoint(a11y, rx, ry, screenWidth, screenHeight) else rx to ry
    }
    val gp = currentGesturePacing()
    val preferShell = prefersShellTouch()
    if (!gp.paced && !preferShell) return a11y.gesture(displayId, pathOf(clamped), durationMs)
    if (preferShell && !gp.paced) {
        val total = durationMs.coerceIn(60L, 9_500L)
        val n = clamped.size
        val timed = clamped.mapIndexed { i, p ->
            GesturePacing.Point(p.first.toDouble(), p.second.toDouble(), if (n <= 1) 0L else total * i / (n - 1))
        }
        if (injectStroke(timed)) return true
        return a11y.gesture(displayId, pathOf(clamped), total)
    }
    delay(gp.approach())
    val stroke = gp.stroke(clamped.map { it.first.toDouble() to it.second.toDouble() }, durationMs, bow, screenWidth to screenHeight)
    if (injectStroke(stroke.points)) return true
    return a11y.gesture(displayId, pathOf(stroke.points.map { it.x.roundToInt() to it.y.roundToInt() }), stroke.durationMs)
}

/** 快速检查 app_process 助手 Binder 是否存活，断开时零等待热降级回无障碍通道。 */
internal fun AndroidScreen.isShellBinderAlive(): Boolean = runCatching {
    shell.asBinder()?.isBinderAlive == true
}.getOrDefault(false)

internal fun AndroidScreen.safeInjectTap(x: Int, y: Int): Boolean {
    if (!isShellBinderAlive()) return false
    return runCatching { shell.injectTap(displayId, x, y) }.getOrDefault(false)
}

internal fun AndroidScreen.injectStroke(points: List<GesturePacing.Point>): Boolean {
    if (!isShellBinderAlive()) return false
    val xs = IntArray(points.size) { points[it].x.roundToInt() }
    val ys = IntArray(points.size) { points[it].y.roundToInt() }
    val ts = LongArray(points.size) { points[it].t }
    return runCatching {
        if (mainScreenMode) shell.injectMainStroke(xs, ys, ts)
        else shell.injectStroke(displayId, xs, ys, ts)
    }.getOrDefault(false)
}

internal fun AndroidScreen.pathOf(points: List<Pair<Int, Int>>) = Path().apply {
    moveTo(points.first().first.toFloat(), points.first().second.toFloat())
    points.drop(1).forEach { lineTo(it.first.toFloat(), it.second.toFloat()) }
}
