package com.wangzan101.mika.task

import org.junit.Assert.assertEquals
import org.junit.Test

class ExactAlarmFallbackTest {
    @Test fun fallsBackOnceIfPermissionIsLostAfterProbe() {
        val calls = mutableListOf<String>()
        armWithExactFallback(true,
            exact = { calls += "exact"; throw SecurityException() },
            inexact = { calls += "inexact" },
            onExactDenied = { calls += "denied" })
        assertEquals(listOf("exact", "denied", "inexact"), calls)
    }

    @Test fun exactSuccessDoesNotArmASecondAlarm() {
        val calls = mutableListOf<String>()
        armWithExactFallback(true,
            exact = { calls += "exact" },
            inexact = { calls += "inexact" },
            onExactDenied = { calls += "denied" })
        assertEquals(listOf("exact"), calls)
    }

    @Test fun missingPermissionSkipsExactCall() {
        val calls = mutableListOf<String>()
        armWithExactFallback(false,
            exact = { calls += "exact" },
            inexact = { calls += "inexact" },
            onExactDenied = { calls += "denied" })
        assertEquals(listOf("inexact"), calls)
    }
}
