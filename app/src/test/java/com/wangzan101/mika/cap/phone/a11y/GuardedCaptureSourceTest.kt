package com.wangzan101.mika.cap.phone.a11y

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GuardedCaptureSourceTest {
    @Test fun android11Through13CanCaptureOneFullScreenTaskWindow() {
        for (api in 30..33) {
            assertEquals(GuardedCaptureSource.TASK_DISPLAY, GuardedCaptureSource.choose(api, true, 1, true))
        }
    }

    @Test fun olderAndroidNeverCapturesThePhysicalDisplayForExternalUse() {
        for (api in 30..33) assertNull(GuardedCaptureSource.choose(api, false, 1, true))
    }

    @Test fun olderAndroidRejectsUnboundMixedOrLetterboxedDisplays() {
        for (api in 30..33) {
            assertNull(GuardedCaptureSource.choose(api, true, 0, true))
            assertNull(GuardedCaptureSource.choose(api, true, 2, true))
            assertNull(GuardedCaptureSource.choose(api, true, 1, false))
        }
    }

    @Test fun android14AndLaterRetainOnlyNativeWindowCapture() {
        for (api in 34..36) {
            assertEquals(GuardedCaptureSource.WINDOW, GuardedCaptureSource.choose(api, false, 2, false))
        }
        assertNull(GuardedCaptureSource.choose(29, true, 1, true))
    }
}
