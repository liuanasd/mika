package com.wangzan101.mika.cap.phone.a11y

/**
 * 触摸/手势注入通道路由与按压驻留策略（纯 JVM 逻辑，便于单测）。
 *
 * 在 Android 14–16 后台虚拟屏上：
 * - 横屏（[screenWidth] > [screenHeight]）及游戏/自绘引擎界面（SurfaceView/GLSurfaceView/TextureView）下，
 *   `AccessibilityService.dispatchGesture` 容易发生副屏旋转坐标错位或被引擎丢弃，却仍回调 onCompleted=true；
 * - 此时优先走受限 shell 助手的 `InputManager.injectInputEvent`（TOOL_TYPE_FINGER 真手指事件流），
 *   失败时再热降级回无障碍手势。
 */
internal object TouchRoutePolicy {
    const val MIN_GAME_PRESS_MS = 65L
    const val MIN_GAME_DOUBLE_PRESS_MS = 55L
    private const val MAX_CANVAS_NODES = 3

    private val CANVAS_MARKERS = listOf("SurfaceView", "GLSurfaceView", "TextureView", "Game")

    fun isGameOrCanvasTree(nodeCount: Int, classNames: Collection<String>): Boolean {
        if (nodeCount == 0) return true
        return nodeCount <= MAX_CANVAS_NODES && classNames.any { cls ->
            CANVAS_MARKERS.any { marker -> cls.contains(marker, ignoreCase = true) }
        }
    }

    fun shouldPreferShellTouch(
        displayId: Int,
        shellAlive: Boolean,
        carefulApp: Boolean,
        screenWidth: Int,
        screenHeight: Int,
        hasGameOrCanvasSurface: Boolean,
    ): Boolean {
        if (displayId < 0 || !shellAlive) return false
        val landscape = screenWidth > screenHeight && screenWidth > 0 && screenHeight > 0
        // Prefer scrcpy-style real-finger InputManager injection on virtual displays,
        // games/canvas surfaces, landscape screens, or careful apps; hot-fallback to a11y otherwise.
        return displayId > 0 || carefulApp || landscape || hasGameOrCanvasSurface
    }

    fun effectivePressMs(
        basePressMs: Long,
        landscape: Boolean,
        hasGameOrCanvasSurface: Boolean,
    ): Long = if (landscape || hasGameOrCanvasSurface) maxOf(basePressMs, MIN_GAME_PRESS_MS) else basePressMs
}
