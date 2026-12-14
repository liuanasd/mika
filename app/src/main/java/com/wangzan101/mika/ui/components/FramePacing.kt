package com.wangzan101.mika.ui.components

/**
 * 轻量动效帧率节流工具：
 * 约束粒子与边缘光效等高频动效最高 30fps（最小帧间隔 `>= 33ms`），
 * 避免 120Hz/144Hz 屏幕下的无意义满帧重绘导致掉帧与发热。
 */
internal object FramePacing {
    const val FRAME_INTERVAL_30FPS_NS = 33_333_333L

    fun shouldStepFrame(
        nowNanos: Long,
        lastRenderedNanos: Long,
        minIntervalNs: Long = FRAME_INTERVAL_30FPS_NS,
    ): Boolean = lastRenderedNanos <= 0L || (nowNanos - lastRenderedNanos) >= minIntervalNs
}

/** Requests, not measurements: Android may clamp these to refresh modes supported
 * by the current panel, thermal budget, and the owner's display preferences. */
internal object RefreshPolicy {
    const val CYCLE_MS = 3500L
    const val RIPPLE_MS = 220L
    const val DONE_MS = 300L
    const val AMBIENT_MS = 42L
    const val AMBIENT_HZ = 24f
    enum class Activity { Idle, Ambient, Stream, Touch }
    fun requested(activity: Activity, maxHz: Float, constrained: Boolean): Float = when {
        constrained || activity == Activity.Idle -> 0f
        maxHz <= 0f || !maxHz.isFinite() -> 0f
        activity == Activity.Ambient -> minOf(maxHz, AMBIENT_HZ)
        activity == Activity.Stream -> minOf(maxHz, 45f)
        else -> maxHz
    }

    fun phase(ms: Long) = (ms % CYCLE_MS) / CYCLE_MS.toFloat()
}

/** v4.4 C06-2: unified adaptive frame pacing for every Mika-owned window (main
 * canvas, drawer, settings, capsule, main/secondary rims, secondary preview).
 * IDLE returns 0 => unregister Choreographer callbacks for zero idle redraw.
 * This only requests rates for Mika's own windows; it never claims to control the
 * whole system or a third-party app's refresh rate. */
internal enum class PacingWorkload { IDLE, AMBIENT, STREAMING, INTERACTING }

internal data class PacingSignals(
    val workload: PacingWorkload,
    val powerSave: Boolean = false,
    val thermalSevereOrAbove: Boolean = false,
    val reduceMotion: Boolean = false,
)

/** v4.4 C06-2: one applier for every Mika-owned window. Requests a rate only
 * for this window; IDLE requests LOW so the compositor stops active redraw.
 * Never claims control over third-party apps or the whole system. */
internal fun applyWindowPacing(window: android.view.Window, workload: PacingWorkload) {
    val root = window.decorView
    val display = root.display ?: @Suppress("DEPRECATION") window.windowManager.defaultDisplay
    val current = display.mode
    val panelHz = display.supportedModes.filter {
        it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight
    }.maxOfOrNull { it.refreshRate } ?: current.refreshRate
    val limited = MotionBudget.limited.value
    val fps = FramePacingPolicy.targetFps(
        PacingSignals(workload, powerSave = limited, thermalSevereOrAbove = limited), panelHz,
    )
    runCatching {
        if (android.os.Build.VERSION.SDK_INT >= 35) {
            root.requestedFrameRate = if (fps == 0) android.view.View.REQUESTED_FRAME_RATE_CATEGORY_LOW else fps.toFloat()
        }
        val params = window.attributes
        params.preferredDisplayModeId = 0
        params.preferredRefreshRate = if (fps == 0) 0f else fps.toFloat()
        window.attributes = params
    }
}

internal object FramePacingPolicy {
    /** 返回 0 表示静止态完全停止主动帧回调，仅按事件重绘。 */
    fun targetFps(signals: PacingSignals, panelHz: Float): Int {
        val cap = panelHz.toInt().coerceIn(60, 120)
        if (signals.workload == PacingWorkload.IDLE) return 0
        val raw = when (signals.workload) {
            PacingWorkload.AMBIENT -> 24
            PacingWorkload.STREAMING -> 60
            PacingWorkload.INTERACTING -> cap
            PacingWorkload.IDLE -> 0
        }
        val throttled = when {
            signals.thermalSevereOrAbove -> raw.coerceAtMost(30)
            signals.powerSave || signals.reduceMotion -> raw.coerceAtMost(60)
            else -> raw
        }
        return throttled
    }
}
