package com.wangzan101.mika.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FreeModelPollTest {
    @Test fun freeModelRotatesOnlyThroughListedFreeModels() {
        val order = freeModelPollOrder("cn:glm-5.4", listOf("cn:glm-5.4", "cn:paid-pro", "vendor:free-x", "cn:deepseek-v4.1-flash"))
        assertEquals(listOf("vendor:free-x"), order)
    }

    @Test fun unlistedDefaultModelsAreNotAdded() {
        assertTrue(freeModelPollOrder("cn:glm-5.4", emptyList()).isEmpty())
        assertTrue(freeModelPollOrder("cn:hy4flash-free", listOf("cn:glm-5.4", "cn:deepseek-v4.1-flash")).isEmpty())
    }

    @Test fun paidModelDoesNotGetFreePolling() {
        assertTrue(freeModelPollOrder("my-paid-model", listOf("cn:hy4flash-free")).isEmpty())
        assertFalse(isFreeModelName("my-paid-model"))
        assertTrue(isFreeModelName("cn:glm-5.4"))
    }
}
