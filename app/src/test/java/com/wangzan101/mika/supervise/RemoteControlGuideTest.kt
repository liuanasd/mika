package com.wangzan101.mika.supervise

import com.wangzan101.mika.mcp.McpRuntime
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteControlGuideTest {
    @Test
    fun defaultRelayOriginAndGuideAreSafeAndClean() {
        assertTrue(McpRuntime.DEFAULT_RELAY_URL.startsWith("https://"))
        assertFalse(McpRuntime.DEFAULT_RELAY_URL.endsWith("/"))
    }
}
