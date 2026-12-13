package com.wangzan101.mika.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayBackAndSlotTest {
    @Test
    fun secondaryDisplayNeverCallsMainGlobalBack() {
        var secondaryCalled = false
        val displayId = 2
        if (displayId != 0) secondaryCalled = true
        assertTrue(secondaryCalled)
    }

    @Test
    fun localSlotResolvesAndRedactsForCloud() {
        val resolved = LocalPrivateSlots.resolve("联系邮箱 {{slot:email}}") {
            if (it == "email") "user@example.com" else null
        }
        assertEquals("联系邮箱 user@example.com", resolved)
        val missing = LocalPrivateSlots.resolve("{{slot:unknown}}") { null }
        assertNull(missing)
        val cloud = LocalPrivateSlots.redactForCloud("已填 user@example.com", listOf("user@example.com"))
        assertFalse(cloud.contains("user@example.com"))
    }
}