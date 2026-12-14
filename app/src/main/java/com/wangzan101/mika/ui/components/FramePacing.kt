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

/** Activity and presentation windows own their LayoutParams. Change only the
 * vote, never the mode id, bounds, input policy, or another app's window. */
internal fun applyWindowPacing(window: android.view.Window, workload: PacingWorkload) {
    val fps = applyWindowPacing(window.decorView, workload)
    runCatching {
        val params = window.attributes
        if (params.preferredRefreshRate != fps) {
            params.preferredRefreshRate = fps
            window.attributes = params
        }
    }
}

/** WindowManager overlays have no android.view.Window. Their own root receives
 * the same vote; API 29–34 use the returned value on the owning LayoutParams. */
internal fun applyWindowPacing(root: android.view.View, workload: PacingWorkload): Float {
    val rate = if (workload == PacingWorkload.IDLE) 0f else runCatching {
        val display = root.display ?: @Suppress("DEPRECATION")
            root.context.getSystemService(android.view.WindowManager::class.java)?.defaultDisplay
        val mode = display?.mode ?: return@runCatching 0f
        val hz = display.supportedModes.asSequence()
            .filter { it.physicalWidth == mode.physicalWidth && it.physicalHeight == mode.physicalHeight }
            .maxOfOrNull { it.refreshRate } ?: mode.refreshRate
        FramePacingPolicy.targetFps(MotionBudget.signals(workload), hz).toFloat()
    }.getOrDefault(0f)
    if (android.os.Build.VERSION.SDK_INT >= 35) runCatching {
        val vote = if (rate == 0f) android.view.View.REQUESTED_FRAME_RATE_CATEGORY_LOW else rate
        if (root.requestedFrameRate != vote) root.requestedFrameRate = vote
    }
    return rate
}

/** Only real input/animations open a bounded boost. A static expanded panel
 * does not keep a high vote. Hiding drops even an unfinished fling. */
internal class PacingPulse {
    private var until = 0L
    var visible = false
        set(value) {
            field = value
            if (!value) until = 0L
        }
    var base = PacingWorkload.IDLE
    fun interact(now: Long, duration: Long) {
        if (visible) until = maxOf(until, now + duration)
    }
    fun remaining(now: Long) = (until - now).coerceAtLeast(0L)
    fun workload(now: Long) = when {
        !visible -> PacingWorkload.IDLE
        remaining(now) > 0 -> PacingWorkload.INTERACTING
        else -> base
    }
}

internal object FramePacingPolicy {
    /** 返回 0 表示静止态完全停止主动帧回调，仅按事件重绘。 */
    fun targetFps(signals: PacingSignals, panelHz: Float): Int {
        if (!panelHz.isFinite() || panelHz <= 0f) return 0
        val cap = kotlin.math.round(panelHz).toInt().coerceIn(1, 144)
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
        return minOf(cap, throttled)
    }
}

/** A menu modifier must never promote an Activity, IME, permission prompt,
 * overlay or another package. Use LayoutParams identity, not a window title. */
internal fun isMikaMenuWindow(type: Int, owner: String?, app: String) =
    type == android.view.WindowManager.LayoutParams.TYPE_APPLICATION_SUB_PANEL &&
        app.isNotBlank() && owner == app
