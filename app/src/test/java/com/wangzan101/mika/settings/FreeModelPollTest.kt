package com.wangzan101.mika.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FreeModelPollTest {
    @Test fun freeModelRotatesThroughListedFreeModelsThenDefaults() {
        val order = freeModelPollOrder("cn:glm-5.4", listOf("cn:glm-5.4", "cn:paid-pro", "vendor:free-x"))
        assertEquals(
            listOf("vendor:free-x", "cn:hy4flash-free", "cn:deepseek-v4.1-flash", "global:hy4flash-free", "deepseek/deepseek-v4.1-flash-1017:free"),
            order,
        )
    }

    @Test fun paidModelDoesNotGetFreePolling() {
        assertTrue(freeModelPollOrder("my-paid-model", listOf("cn:hy4flash-free")).isEmpty())
        assertFalse(isFreeModelName("my-paid-model"))
        assertTrue(isFreeModelName("cn:glm-5.4"))
    }
}
