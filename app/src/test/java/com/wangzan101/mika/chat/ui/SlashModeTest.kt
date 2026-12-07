package com.wangzan101.mika.chat.ui

import com.wangzan101.mika.core.run.ExecutionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SlashModeTest {
    @Test
    fun slashMenuVisibilityAndSandboxGating() {
        assertTrue(SlashMode.shouldShowMenu("/"))
        assertTrue(SlashMode.shouldShowMenu("/主"))
        assertFalse(SlashMode.shouldShowMenu("/主屏 打开设置"))
        assertFalse(SlashMode.shouldShowMenu("你好"))

        val withoutSandbox = SlashMode.availableItems(computeSandboxEnabled = false)
        assertEquals(listOf(ExecutionMode.MainScreen, ExecutionMode.VirtualDisplay), withoutSandbox.map { it.mode })

        val withSandbox = SlashMode.availableItems(computeSandboxEnabled = true)
        assertEquals(
            listOf(ExecutionMode.MainScreen, ExecutionMode.VirtualDisplay, ExecutionMode.ComputeSandbox),
            withSandbox.map { it.mode },
        )
    }

    @Test
    fun parsesLeadingSlashCommandsAndRespectsSandboxFlag() {
        val main = SlashMode.parseLeadingCommand("/主屏 帮我关闭蓝牙", computeSandboxEnabled = false)
        assertEquals(ExecutionMode.MainScreen, main?.mode)
        assertEquals("帮我关闭蓝牙", main?.strippedText)

        assertNull(SlashMode.parseLeadingCommand("/沙盒 算一下 2^10", computeSandboxEnabled = false))

        val sandbox = SlashMode.parseLeadingCommand("/沙盒 算一下 2^10", computeSandboxEnabled = true)
        assertEquals(ExecutionMode.ComputeSandbox, sandbox?.mode)
        assertEquals("算一下 2^10", sandbox?.strippedText)
    }

    @Test
    fun cyclesExecutionModesCleanly() {
        assertEquals(ExecutionMode.MainScreen, SlashMode.nextMode(ExecutionMode.VirtualDisplay, computeSandboxEnabled = false))
        assertEquals(ExecutionMode.VirtualDisplay, SlashMode.nextMode(ExecutionMode.MainScreen, computeSandboxEnabled = false))
        assertEquals(ExecutionMode.ComputeSandbox, SlashMode.nextMode(ExecutionMode.MainScreen, computeSandboxEnabled = true))
        assertEquals(ExecutionMode.VirtualDisplay, SlashMode.nextMode(ExecutionMode.ComputeSandbox, computeSandboxEnabled = true))
    }
    @Test
    fun explicitModeDoesNotSteerExistingRun() {
        val command = SlashMode.parseLeadingCommand("/主屏 打开设置", computeSandboxEnabled = false)
        assertEquals(ExecutionMode.MainScreen, command?.mode)
        assertFalse(SlashMode.mayRoute(command, composerIdle = false))
        assertTrue(SlashMode.mayRoute(command, composerIdle = true))
        assertTrue(SlashMode.mayRoute(null, composerIdle = false))
    }
}
