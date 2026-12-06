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
