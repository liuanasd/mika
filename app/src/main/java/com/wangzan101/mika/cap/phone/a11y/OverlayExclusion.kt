package com.wangzan101.mika.cap.phone.a11y

import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.view.Display
import android.view.Surface
import android.view.WindowInsets
import android.view.WindowManager
import java.util.concurrent.atomic.AtomicReference

/** 横竖屏旋转与 OCR 角度换算纯函数，确保横屏游戏截图识别与点击坐标严格一致。 */
internal object DisplayRotationMath {
    fun surfaceRotationToDegrees(rotation: Int): Int = when (rotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

    /**
     * 若位图宽高方向与当前逻辑屏幕宽高方向不一致（例如横屏游戏期间底图未预旋转），
     * 返回需传递给 ML Kit `InputImage.fromBitmap(bmp, rotationDegrees)` 的旋转角；
     * 若位图方向已与当前显示宽高对齐，则返回 `0` 避免二次旋转错位。
     */
    fun ocrRotationDegrees(
        bitmapWidth: Int,
        bitmapHeight: Int,
        displayWidth: Int,
        displayHeight: Int,
        displayRotation: Int,
    ): Int {
        if (bitmapWidth <= 0 || bitmapHeight <= 0 || displayWidth <= 0 || displayHeight <= 0) return 0
        // 截屏已经是横屏摆正图（width > height）时严禁二次叠加 Display.rotation
        if (bitmapWidth > bitmapHeight) return 0
        val dispLandscape = displayWidth > displayHeight
        return if (dispLandscape) surfaceRotationToDegrees(displayRotation) else 0
    }

    /** 计算经 ML Kit 旋转修正后的真实逻辑画布宽高，用于将 OCR boundingBox 归一化到 0..999。 */
    fun logicalSizeForRotation(bitmapWidth: Int, bitmapHeight: Int, rotationDegrees: Int): Pair<Int, Int> =
        if (rotationDegrees == 90 || rotationDegrees == 270) bitmapHeight to bitmapWidth else bitmapWidth to bitmapHeight
}

/** Pure coordinate bounds mirror of Android [Rect], unit-testable on the JVM. */
internal data class RectBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val isEmpty: Boolean get() = left >= right || top >= bottom
    fun contains(x: Int, y: Int): Boolean = !isEmpty && x >= left && x < right && y >= top && y < bottom
}

/**
 * 主屏幕直控模式下顶部悬浮状态条与系统边栏的避让协调器：
 * - 实时记录顶部悬浮状态条的屏幕边界，主屏截屏、读树、点击/滑动协调避让该区域及系统状态栏/底部手势栏；
 * - 记录物理主屏的实时逻辑宽高（旋转/智能分辨率切换后保持同步）。
 */
internal object OverlayExclusion {
    private val rectRef = AtomicReference(Rect())
    @Volatile var temporaryHideOverlay: ((Boolean) -> Unit)? = null

    fun setBannerBounds(bounds: Rect?) {
        rectRef.set(if (bounds == null || bounds.isEmpty) Rect() else Rect(bounds))
    }

    fun currentRect(): Rect = Rect(rectRef.get())

    fun contains(x: Int, y: Int): Boolean {
        val r = rectRef.get()
        return !r.isEmpty && r.contains(x, y)
    }

    /** 根据系统栏实际可见状态与当前物理屏幕方向计算安全边栏禁区（横屏全屏沉浸游戏返回 0..0）。 */
    fun effectiveSystemBarExclusion(
        rawStatusTopPx: Int,
        rawNavBottomPx: Int,
        statusBarVisible: Boolean,
        navBarVisible: Boolean,
        screenWidth: Int,
        screenHeight: Int,
    ): Pair<Int, Int> {
        if (screenWidth > screenHeight && screenHeight > 0) {
            return 0 to 0
        }
        val top = if (statusBarVisible) rawStatusTopPx.coerceAtLeast(0) else 0
        val bottom = if (navBarVisible) rawNavBottomPx.coerceAtLeast(0) else 0
        return top to bottom
    }

    /** 读取系统状态栏实际可见顶部高度（px）与底部手势/导航栏可见高度（px）。 */
    @Suppress("DEPRECATION")
    fun systemBarExclusionPx(
        context: Context,
        screenWidth: Int = 0,
        screenHeight: Int = 0,
    ): Pair<Int, Int> {
        if (screenWidth > screenHeight && screenHeight > 0) {
            return 0 to 0
        }
        val wm = context.getSystemService(WindowManager::class.java)
        if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wi = wm.currentWindowMetrics.windowInsets
            val statusVisible = wi.isVisible(WindowInsets.Type.statusBars())
            val navVisible = wi.isVisible(WindowInsets.Type.navigationBars())
            val statusInsets = wi.getInsets(WindowInsets.Type.statusBars())
            val navInsets = wi.getInsets(WindowInsets.Type.navigationBars())
            return effectiveSystemBarExclusion(
                rawStatusTopPx = statusInsets.top,
                rawNavBottomPx = navInsets.bottom,
                statusBarVisible = statusVisible,
                navBarVisible = navVisible,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
            )
        }
        val res = context.resources
        val topId = res.getIdentifier("status_bar_height", "dimen", "android")
        val bottomId = res.getIdentifier("navigation_bar_height", "dimen", "android")
        val top = if (topId > 0) res.getDimensionPixelSize(topId).coerceAtLeast(0) else 0
        val bottom = if (bottomId > 0) res.getDimensionPixelSize(bottomId).coerceAtLeast(0) else 0
        return effectiveSystemBarExclusion(
            rawStatusTopPx = top,
            rawNavBottomPx = bottom,
            statusBarVisible = true,
            navBarVisible = true,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
        )
    }

    /** 主屏幕直控模式下剔除实际可见的系统状态栏、底部手势栏与悬浮胶囊禁区。 */
    fun sanitizeMainScreenPoint(
        context: Context,
        x: Int,
        y: Int,
        screenWidth: Int,
        screenHeight: Int,
        marginPx: Int = 8,
    ): Pair<Int, Int> {
        val (statusTop, navBottom) = runCatching { systemBarExclusionPx(context, screenWidth, screenHeight) }.getOrDefault(0 to 0)
        val r = rectRef.get()
        val banner = if (r.isEmpty) null else RectBounds(r.left, r.top, r.right, r.bottom)
        return sanitizeTapPoint(x, y, screenWidth, screenHeight, statusTop, navBottom, banner, marginPx)
    }

    /** 若 (x, y) 落在系统状态栏、底部手势栏或悬浮状态栏内，将其夹紧到安全可点击区。 */
    fun sanitizeTapPoint(
        x: Int,
        y: Int,
        screenWidth: Int,
        screenHeight: Int,
        statusBarTopPx: Int,
        navBarBottomPx: Int,
        bannerRect: RectBounds?,
        marginPx: Int = 8,
    ): Pair<Int, Int> {
        if (screenWidth <= 0 || screenHeight <= 0) {
            return x.coerceAtLeast(0) to y.coerceAtLeast(0)
        }
        val minSafeY = statusBarTopPx.coerceIn(0, screenHeight - 1)
        val maxSafeY = (screenHeight - 1 - navBarBottomPx.coerceAtLeast(0)).coerceIn(minSafeY, screenHeight - 1)
        val cx = x.coerceIn(0, screenWidth - 1)
        var cy = y.coerceIn(minSafeY, maxSafeY)
        if (bannerRect != null && bannerRect.contains(cx, cy)) {
            val below = bannerRect.bottom + marginPx
            val above = bannerRect.top - marginPx
            cy = when {
                below <= maxSafeY -> below
                above >= minSafeY -> above
                else -> below.coerceIn(minSafeY, maxSafeY)
            }
        }
        return cx to cy
    }

    /** 若 (x, y) 落在悬浮状态栏内，则把 Y 安全下移到悬浮栏下方 [marginPx] 处，避免误触自身浮层。 */
    fun clampOutOfBanner(x: Int, y: Int, screenHeight: Int, marginPx: Int = 8): Pair<Int, Int> {
        val r = rectRef.get()
        if (r.isEmpty || screenHeight <= 0) return x to y
        val banner = RectBounds(r.left, r.top, r.right, r.bottom)
        return sanitizeTapPoint(x, y, Int.MAX_VALUE / 2, screenHeight, 0, 0, banner, marginPx)
    }

    /** 过滤中心点落在顶部悬浮胶囊禁区内的 OCR 文字行，避免截图时不隐藏灵动岛仍误识别为 App 控件。 */
    fun filterOutExcludedOcrLines(
        lines: List<com.wangzan101.mika.core.screen.uistate.VisibleTextLine>,
        logicalWidth: Int,
        logicalHeight: Int,
        excludeRect: RectBounds?,
        marginPx: Int = 6,
    ): List<com.wangzan101.mika.core.screen.uistate.VisibleTextLine> {
        if (excludeRect == null || excludeRect.isEmpty || logicalWidth <= 0 || logicalHeight <= 0) return lines
        val left = excludeRect.left - marginPx
        val top = excludeRect.top - marginPx
        val right = excludeRect.right + marginPx
        val bottom = excludeRect.bottom + marginPx
        return lines.filterNot { line ->
            val b = line.bounds
            if (b.size != 4) return@filterNot false
            val cx = ((b[0] + b[2]) / 2f / 1000f * logicalWidth).toInt()
            val cy = ((b[1] + b[3]) / 2f / 1000f * logicalHeight).toInt()
            cx in left..right && cy in top..bottom
        }
    }

    /** 读取主屏当前实时旋转状态（Surface.ROTATION_0/90/180/270）。 */
    @Suppress("DEPRECATION")
    fun mainDisplayRotation(context: Context): Int {
        val dm = context.getSystemService(android.hardware.display.DisplayManager::class.java)
        return dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
    }

    /** 实时读取物理主屏有效宽高（优先通过 DisplayManager 获取含横竖屏旋转状态的真实尺寸）。 */
    @Suppress("DEPRECATION")
    fun mainDisplaySize(context: android.content.Context): Pair<Int, Int> {
        val dm = context.getSystemService(android.hardware.display.DisplayManager::class.java)
        val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        if (display != null) {
            val metrics = android.util.DisplayMetrics()
            display.getRealMetrics(metrics)
            if (metrics.widthPixels > 0 && metrics.heightPixels > 0) return metrics.widthPixels to metrics.heightPixels
        }
        val wm = context.getSystemService(WindowManager::class.java)
        if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            if (b.width() > 0 && b.height() > 0) return b.width() to b.height()
        }
        val res = context.resources.displayMetrics
        return res.widthPixels.coerceAtLeast(0) to res.heightPixels.coerceAtLeast(0)
    }
}
