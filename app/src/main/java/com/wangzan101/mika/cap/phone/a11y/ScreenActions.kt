package com.wangzan101.mika.cap.phone.a11y

import android.graphics.Rect
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.core.screen.uistate.ActionResult
import com.wangzan101.mika.core.screen.uistate.BackAffordance
import com.wangzan101.mika.core.screen.uistate.DEFAULT_SWIPE_MS
import com.wangzan101.mika.core.screen.uistate.SystemCommandResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * 点 / 滑 / 滚 / 返回等动作:下发触摸、点击、滚动、按键,并核对结果。
 * 共享 [AndroidScreen] 的字段与方法经 [screen] 后向引用访问。
 */
internal class ScreenActions(private val screen: AndroidScreen) {

    suspend fun systemCommand(command: String): SystemCommandResult? = withContext(Dispatchers.IO) {
        if (com.wangzan101.mika.DevPrivacyFence.enabled || !screen.hasDisplay) return@withContext null
        val result = screen.shell.runSystemCommand(screen.displayId, command)
        SystemCommandResult(result.getInt("exitCode", -1), result.getString("output").orEmpty())
    }

    // ---------- 动作 ----------

    suspend fun tapRef(ref: String, snapshotId: String): ActionResult = withContext(Dispatchers.IO) {
        if (!screen.hasDisplay) return@withContext AndroidScreen.NO_APP_OPEN
        val resolved = screen.resolveTapTarget(ref, snapshotId) ?: return@withContext ActionResult.Failed("ref_expired")
        if (resolved is ResolvedTapTarget.FallbackPoint) {
            val (safeX, safeY) = if (screen.mainScreenMode) {
                OverlayExclusion.sanitizeMainScreenPoint(screen.a11y, resolved.pxX, resolved.pxY, screen.screenWidth, screen.screenHeight)
            } else resolved.pxX to resolved.pxY
            return@withContext screen.verified(
                relocatedTo = resolved.label.ifBlank { null },
            ) { screen.tapAt(safeX, safeY) }
        }
        val (node, relocatedTo) = (resolved as ResolvedTapTarget.Node).let { it.node to it.relocatedTo }
        val target = screen.ancestorOrSelf(node) { screen.isClickableTarget(it) }
        val rect = Rect().also(node::getBoundsInScreen)
        val gp = screen.currentGesturePacing()
        val touchFallback: suspend (AndroidScreen.EventClock) -> Boolean = { clock ->
            clock.mark()
            screen.touchViaShellFirst(gp.within(rect.left, rect.top, rect.right, rect.bottom))
        }
        val outward = ClickFallback.mayBeOutward(ScreenReader.labelOf(node), node.viewIdResourceName) ||
            (target != null && ClickFallback.mayBeOutward(ScreenReader.labelOf(target), target.viewIdResourceName))
        val reResolveRetry: suspend (AndroidScreen.EventClock) -> Boolean = { clock ->
            val fresh = screen.resolve(ref, snapshotId)?.first
            val freshRect = Rect()
            if (fresh != null) {
                fresh.getBoundsInScreen(freshRect)
            }
            val tapPt = if (!freshRect.isEmpty) freshRect.centerX() to freshRect.centerY() else rect.centerX() to rect.centerY()
            clock.mark()
            screen.touchViaShellFirst(tapPt)
        }
        if (target == null) return@withContext screen.verified(
            relocatedTo = relocatedTo,
            secondaryRetry = reResolveRetry,
            retryWhenUnchanged = !outward,
        ) {
            screen.touch(gp.within(rect.left, rect.top, rect.right, rect.bottom))
        }
        // 高风控 careful App(如 BOSS直聘): 优先发送真实触摸手势(ACTION_DOWN/UP MotionEvent + 落点抖动),
        // 避免零触摸事件的 ACTION_CLICK 被反作弊 SDK 判为无障碍机器人; 仅在触摸失败且非对外按钮时退回 ACTION_CLICK。
        if (screen.prefersTouchGesture() && !rect.isEmpty) {
            val a11yFallback: suspend (AndroidScreen.EventClock) -> Boolean = { clock ->
                clock.mark()
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            return@withContext screen.verified(
                relocatedTo = relocatedTo,
                fallback = a11yFallback,
                secondaryRetry = reResolveRetry,
                retryWhenUnchanged = !outward,
            ) {
                screen.touch(gp.within(rect.left, rect.top, rect.right, rect.bottom))
            }
        }
        screen.verified(
            relocatedTo = relocatedTo,
            fallback = touchFallback,
            secondaryRetry = reResolveRetry,
            retryWhenUnchanged = !outward,
        ) {
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
    }

    suspend fun tapXY(x: Int, y: Int): ActionResult = withContext(Dispatchers.IO) {
        if (!screen.hasDisplay) return@withContext AndroidScreen.NO_APP_OPEN
        screen.verified(
            fallback = { clock -> screen.clickNodeAt(x, y, clock) },
            secondaryRetry = { clock ->
                clock.mark()
                val rawNudgedY = if (y > screen.screenHeight / 2) (y - 6).coerceAtLeast(0) else (y + 6).coerceAtMost((screen.screenHeight - 1).coerceAtLeast(0))
                val (safeX, safeY) = if (screen.mainScreenMode) {
                    OverlayExclusion.sanitizeMainScreenPoint(screen.a11y, x, rawNudgedY, screen.screenWidth, screen.screenHeight)
                } else x to rawNudgedY
                screen.touchViaShellFirst(safeX to safeY)
            },
        ) { screen.tapAt(x, y) }
    }

    suspend fun doubleTapRef(ref: String, snapshotId: String): ActionResult = withContext(Dispatchers.IO) {
        if (!screen.hasDisplay) return@withContext AndroidScreen.NO_APP_OPEN
        val resolved = screen.resolveTapTarget(ref, snapshotId) ?: return@withContext ActionResult.Failed("ref_expired")
        if (resolved is ResolvedTapTarget.FallbackPoint) {
            val (safeX, safeY) = if (screen.mainScreenMode) {
                OverlayExclusion.sanitizeMainScreenPoint(screen.a11y, resolved.pxX, resolved.pxY, screen.screenWidth, screen.screenHeight)
            } else resolved.pxX to resolved.pxY
            return@withContext screen.verified(relocatedTo = resolved.label.ifBlank { null }) { doubleTapAt(safeX to safeY) }
        }
        val target = (resolved as ResolvedTapTarget.Node).let { it.node to it.relocatedTo }
        val rect = android.graphics.Rect().also { target.first.getBoundsInScreen(it) }
        val gp = screen.currentGesturePacing()
        screen.verified(relocatedTo = target.second) { doubleTapAt(gp.within(rect.left, rect.top, rect.right, rect.bottom)) }
    }

    suspend fun doubleTapXY(x: Int, y: Int): ActionResult = withContext(Dispatchers.IO) {
        if (!screen.hasDisplay) return@withContext AndroidScreen.NO_APP_OPEN
        screen.verified { doubleTapAt(screen.currentGesturePacing().near(x, y)) }
    }

    // 双击只能是一次手势里的两笔;横屏或自绘游戏界面优先走 Shell 真实手指连续注入,失败再退回无障碍手势
    internal suspend fun doubleTapAt(at: Pair<Int, Int>): Boolean {
        val gp = screen.currentGesturePacing()
        val rawX = at.first.coerceIn(0, (screen.screenWidth - 1).coerceAtLeast(0))
        val rawY = at.second.coerceIn(0, (screen.screenHeight - 1).coerceAtLeast(0))
        val (cx, cy) = if (screen.mainScreenMode) {
            OverlayExclusion.sanitizeMainScreenPoint(screen.a11y, rawX, rawY, screen.screenWidth, screen.screenHeight)
        } else rawX to rawY
        delay(gp.approach())
        if (screen.prefersShellTouch()) {
            val press = maxOf(gp.doublePress(), TouchRoutePolicy.MIN_GAME_DOUBLE_PRESS_MS)
            val gap = gp.doubleGap().coerceAtLeast(40L)
            val tap = listOf(
                com.wangzan101.mika.core.cap.phone.GesturePacing.Point(cx.toDouble(), cy.toDouble(), 0),
                com.wangzan101.mika.core.cap.phone.GesturePacing.Point(cx.toDouble(), cy.toDouble(), press),
            )
            if (screen.injectStroke(tap)) {
                delay(gap)
                if (screen.injectStroke(tap)) return true
            }
        }
        return screen.a11y.taps(screen.displayId, cx.toFloat(), cy.toFloat(), 2, gp.doublePress(), gp.doubleGap())
    }

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = DEFAULT_SWIPE_MS): ActionResult = withContext(Dispatchers.IO) {
        if (!screen.hasDisplay) return@withContext AndroidScreen.NO_APP_OPEN
        screen.verified { screen.drag(listOf(x1 to y1, x2 to y2), durationMs, bow = true) }
    }

    suspend fun gesture(paths: List<List<Pair<Int, Int>>>, durationMs: Long): ActionResult = withContext(Dispatchers.IO) {
        if (!screen.hasDisplay) return@withContext AndroidScreen.NO_APP_OPEN
        if (paths.isEmpty() || paths.size > 2 || paths.any { it.size < 2 || it.size > 32 }) return@withContext ActionResult.Failed("invalid_gesture")
        val gp = screen.currentGesturePacing()
        screen.verified {
            // 一根手指照着画好的路径走,按节奏排快慢;几根手指一起动的只让时长浮动一点
            if (paths.size == 1) return@verified screen.drag(paths.single(), durationMs, bow = false)
            delay(gp.approach())
            screen.a11y.gesture(screen.displayId, paths.map(screen::pathOf), gp.duration(durationMs))
        }
    }

    suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean): ActionResult = withContext(Dispatchers.IO) {
        if (!screen.hasDisplay) return@withContext AndroidScreen.NO_APP_OPEN
        var relocatedTo: String? = null
        val start = if (ref != null && snapshotId != null) {
            val target = screen.resolve(ref, snapshotId) ?: return@withContext ActionResult.Failed("ref_expired")
            relocatedTo = target.second
            target.first
        } else {
            screen.read().entries.firstOrNull { it.element.scrollable }?.node
        }
        val node = start?.let { screen.ancestorOrSelf(it) { n -> n.isScrollable } }
        if (node == null) {
            // 没有可滚动的控件时用屏幕中部的滑动代替
            val cx = screen.screenWidth / 2
            val (from, to) = if (down) screen.screenHeight * 3 / 4 to screen.screenHeight / 4 else screen.screenHeight / 4 to screen.screenHeight * 3 / 4
            val r = swipe(cx, from, cx, to)
            return@withContext if (r is ActionResult.Ok && relocatedTo != null) r.copy(relocated = true, relocatedTo = relocatedTo) else r
        }
        // 高风控 careful App: 使用真实弧线手指滑动而非零触摸的 ACTION_SCROLL_FORWARD
        if (screen.prefersTouchGesture()) {
            val rect = Rect().also(node::getBoundsInScreen)
            if (rect.intersect(0, 0, screen.screenWidth, screen.screenHeight) && rect.height() >= 80 && rect.width() >= 40) {
                val gp = screen.currentGesturePacing()
                val (sx, _) = gp.within(rect.left + rect.width() / 4, rect.top, rect.right - rect.width() / 4, rect.bottom)
                val (fromY, toY) = if (down) {
                    (rect.top + rect.height() * 3 / 4) to (rect.top + rect.height() / 4)
                } else {
                    (rect.top + rect.height() / 4) to (rect.top + rect.height() * 3 / 4)
                }
                val action = if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                return@withContext screen.verified(relocatedTo = relocatedTo, fallback = { clock ->
                    clock.mark()
                    node.performAction(action)
                }) {
                    screen.drag(listOf(sx to fromY, sx to toY), HUMAN_SCROLL_MS, bow = true)
                }
            }
        }
        val action = if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        screen.verified(relocatedTo = relocatedTo) { node.performAction(action) }
    }

    /**
     * 停留时顺手轻轻滚一下:在占了大半屏的那块可滚动内容(信息流、正文)正中慢慢划 [fraction] 个屏高,停稳再抬手、不甩。
     * 弹着输入法、输入框拿着焦点、上面盖着别的窗口(弹框、浮层)、没有够大的可滚动内容时不滚。
     */
    suspend fun idleScroll(fraction: Double): Boolean = withContext(Dispatchers.IO) {
        if (!screen.hasDisplay || screen.textInput.imeBox() != null || screen.focusedEditable() != null) return@withContext false
        if (ScreenReader.contentWindows(screen.windows()).count { it.type == AccessibilityWindowInfo.TYPE_APPLICATION } > 1) return@withContext false
        val area = screen.read().entries.filter { it.element.scrollable }
            .map { e -> android.graphics.Rect().also { e.node.getBoundsInScreen(it) } }
            .maxByOrNull { it.width().toLong() * it.height() } ?: return@withContext false
        if (area.width().toLong() * area.height() < screen.screenWidth.toLong() * screen.screenHeight * AndroidScreen.IDLE_MIN_AREA) return@withContext false
        val dist = (screen.screenHeight * kotlin.math.abs(fraction)).roundToInt().coerceAtMost(area.height() / 2)
        if (dist < AndroidScreen.IDLE_MIN_PX) return@withContext false
        val cx = area.centerX()
        val mid = area.centerY()
        // 往下看(fraction 为正)手指往上划
        val (from, to) = if (fraction > 0) mid + dist / 2 to mid - dist / 2 else mid - dist / 2 to mid + dist / 2
        screen.drag(listOf(cx to from, cx to to), AndroidScreen.IDLE_SCROLL_MS, bow = true)
    }

    suspend fun back(): ActionResult = withContext(Dispatchers.IO) {
        if (!screen.hasDisplay) return@withContext AndroidScreen.NO_APP_OPEN
        // 按键注入 → 点屏上返回控件。逐级降级,不把某个设备上的单点失败当整体不可用。
        // 不再退回 performGlobalAction(GLOBAL_ACTION_BACK):它作用在服务当前聚焦的屏,焦点在主屏时会把主屏退掉一层(#789)。
        screen.verified(fallback = { clock -> tapBackControl(clock) }) {
            if (screen.mainScreenMode) screen.shell.injectMainKey(KeyEvent.KEYCODE_BACK)
            else screen.shell.injectKey(screen.displayId, KeyEvent.KEYCODE_BACK)
        }
    }

    /** back 注入没生效时,点屏上可见的返回控件。认不到返回控件就 false,不硬点。 */
    internal suspend fun tapBackControl(clock: AndroidScreen.EventClock): Boolean {
        val c = BackAffordance.find(screen.peek().elements, screen.screenWidth, screen.screenHeight) ?: return false
        clock.mark()
        return screen.tapAt(c.centerX, c.centerY)
    }

    suspend fun pressKey(keyCode: Int): ActionResult = withContext(Dispatchers.IO) {
        if (!screen.hasDisplay) return@withContext AndroidScreen.NO_APP_OPEN
        screen.verified {
            if (screen.mainScreenMode) screen.shell.injectMainKey(keyCode)
            else screen.shell.injectKey(screen.displayId, keyCode)
        }
    }

    private companion object {
        /** careful App 真人弧线滚动时长(毫秒), 配合 GesturePacing 产生自然加速/减速与微弧线。 */
        const val HUMAN_SCROLL_MS = 460L
    }
}
