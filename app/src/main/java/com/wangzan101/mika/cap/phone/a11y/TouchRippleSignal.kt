package com.wangzan101.mika.cap.phone.a11y

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.concurrent.atomic.AtomicLong

/** AI 点击屏幕动作的精准像素坐标事件（用于同步触发并发发光涟漪动画）。 */
data class TouchRippleEvent(
    val id: Long,
    val xPx: Float,
    val yPx: Float,
    val screenWidth: Int,
    val screenHeight: Int,
    val displayId: Int,
    val createdAtElapsedMs: Long,
)

internal object TouchRippleBus {
    private val seq = AtomicLong(0L)
    private val _events = MutableSharedFlow<TouchRippleEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<TouchRippleEvent> = _events.asSharedFlow()

    fun emit(xPx: Int, yPx: Int, screenWidth: Int, screenHeight: Int, displayId: Int) {
        if (screenWidth <= 0 || screenHeight <= 0) return
        _events.tryEmit(
            TouchRippleEvent(
                id = seq.incrementAndGet(),
                xPx = xPx.coerceIn(0, screenWidth - 1).toFloat(),
                yPx = yPx.coerceIn(0, screenHeight - 1).toFloat(),
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                displayId = displayId,
                createdAtElapsedMs = android.os.SystemClock.elapsedRealtime(),
            ),
        )
    }
}
