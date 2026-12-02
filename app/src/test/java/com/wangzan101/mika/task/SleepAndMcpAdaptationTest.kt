package com.wangzan101.mika.task

import com.wangzan101.mika.core.cap.mcp.McpCatalog
import com.wangzan101.mika.core.cap.mcp.McpOnlineRegistry
import com.wangzan101.mika.settings.KeyCipher
import com.wangzan101.mika.settings.McpServerStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SleepAndMcpAdaptationTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun lockStateAllowsScreenOffUnlockedWhenVirtualDisplayEnabledButBlocksDeviceLocked() {
        var reading = LockState.Reading(interactive = false, keyguardLocked = false, deviceLocked = false)
        var allowScreenOff = true
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val state = LockState({ reading }, scope) { allowScreenOff }
            // Screen is off, NOT credential-locked, virtual display screen-off enabled -> allowed!
            assertFalse(state.locked.value)

            // Once the phone becomes credential-locked -> MUST block!
            reading = LockState.Reading(interactive = false, keyguardLocked = true, deviceLocked = true)
            state.refresh()
            assertTrue(state.locked.value)

            // When screen-off virtual display mode is turned off -> screen off alone blocks again
            allowScreenOff = false
            reading = LockState.Reading(interactive = false, keyguardLocked = false, deviceLocked = false)
            state.refresh()
            assertTrue(state.locked.value)
        } finally {
            scope.cancel()
        }
    }

    @Test fun mcpServerStoreResolvesCuratedOnlinePresetsEvenWithEmptyBundledCatalog() {
        val cipher = object : KeyCipher {
            override fun encrypt(plain: ByteArray): ByteArray = plain
            override fun decrypt(cipher: ByteArray): ByteArray = cipher
        }
        val store = McpServerStore(tmp.newFolder("mcp"), cipher, catalog = McpCatalog.Empty)
        val deepwiki = store.findPreset("online.deepwiki")
        assertNotNull(deepwiki)
        assertEquals("https://mcp.deepwiki.com/mcp", deepwiki!!.endpoint)

        val cfg = store.presetConfig("online.deepwiki", emptyMap()).getOrThrow()
        assertEquals("DeepWiki", cfg.name)
        assertEquals("streamable-http", cfg.transport)
        assertEquals("https://mcp.deepwiki.com/mcp", cfg.url)
        assertEquals("online.deepwiki", cfg.presetId)
        assertEquals(McpOnlineRegistry.curatedOpenSource().size, store.onlinePresets.value.size)
    }
}
