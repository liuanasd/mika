package com.wangzan101.mika.cloud

import org.junit.Assert.*
import org.junit.Test

class V36LoadingTest {
    @Test fun loadingIsAClosedLocalSignalNotArbitraryContent() {
        listOf("96%", "96 ％", "Loading…", "正在加载 96%", "正在载入（15.2%）", "加载中…").forEach {
            assertTrue(it, V36Loading.isProgress(it))
        }
        listOf("101%", "实际可用 96%", "9612", "支付", "扫码登录", "Help", "Loading instructions",
            "96", "96/100", "1000%", "").forEach { assertFalse(it, V36Loading.isProgress(it)) }
    }

    @Test fun onlyEmptyOrProgressWhenNoUsableNativeAction() {
        assertEquals(V36Loading.Reason.PROGRESS, V36Loading.reason("OK", false, true, false))
        assertEquals(V36Loading.Reason.EMPTY, V36Loading.reason("OCR_EMPTY", false, false, false))
        assertEquals(V36Loading.Reason.EMPTY, V36Loading.reason("CAPTURE_UNCERTAIN", false, false, true))
        assertNull(V36Loading.reason("OK", false, false, false))
        assertNull(V36Loading.reason("OK", true, true, false))
        assertNull(V36Loading.reason("OCR_EMPTY", true, false, false))
    }

    @Test fun unknownOrProtectedScreensAreNotLoading() {
        for (status in listOf("PROTECTED_SCREEN", "STOP_PRIVATE_SURFACE", "SECURE_WINDOW", "WINDOW_CHANGED",
            "CAPTURE_UNCERTAIN", "CAPTURE_UNAVAILABLE", "OCR_UNAVAILABLE", "UNKNOWN")) {
            assertNull(status, V36Loading.reason(status, false, true, false))
        }
    }

    @Test fun bothModesShareOneLocalBoundAndARevokedLeaseCannotRestartIt() {
        assertTrue(V36Loading.WAIT_MS in 2_000L..4_000L)
        val first = V36Loading.nextAttempt(0, V36Loading.Reason.PROGRESS, true)
        assertEquals(1, first)
        val second = V36Loading.nextAttempt(first!!, V36Loading.Reason.EMPTY, true)
        assertEquals(2, second)
        assertNull(V36Loading.nextAttempt(second!!, V36Loading.Reason.PROGRESS, true))
        assertNull(V36Loading.nextAttempt(0, V36Loading.Reason.EMPTY, false))
        assertNull(V36Loading.nextAttempt(0, null, true))
    }
}
