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
