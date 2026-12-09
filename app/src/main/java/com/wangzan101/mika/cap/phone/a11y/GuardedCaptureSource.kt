package com.wangzan101.mika.cap.phone.a11y

/** Select a capture source only after binding the app and its geometry to the current snapshot. */
internal enum class GuardedCaptureSource {
    WINDOW,
    TASK_DISPLAY;

    companion object {
        fun choose(api: Int, isolatedTaskDisplay: Boolean, visibleWindowCount: Int, targetFillsDisplay: Boolean): GuardedCaptureSource? =
            when {
                api >= 34 -> WINDOW
                api >= 30 && isolatedTaskDisplay && visibleWindowCount == 1 && targetFillsDisplay -> TASK_DISPLAY
                else -> null
            }
    }
}
