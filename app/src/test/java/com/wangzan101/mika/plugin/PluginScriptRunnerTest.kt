package com.wangzan101.mika.plugin

import kotlinx.coroutines.CancellationException
import com.wangzan101.mika.core.tool.Risk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PluginScriptRunnerTest {
    @get:Rule val tmp = TemporaryFolder()

    // The previous JVM cases depended on a direct host shell fallback.
    // Never substitute it for the signed APK's actual arm64 supervisor.
    @Test fun noDirectShellFallback() = runBlocking {
        val runner = PluginScriptRunner(shell = "sh")
        val out = runner.run(tmp.newFile(), tmp.newFile(), emptyMap(), 5000)
        assertEquals(-1, out.exitCode)
        assertEquals("Plugin supervisor unavailable", out.stderr)
        assertTrue(out.stdout.isEmpty() && !out.timedOut && !out.outcomeUnknown)
    }

    @Test fun promptHookAlsoRequiresSupervisor() = runBlocking {
        val out = PluginScriptRunner().runStdin(tmp.newFile(), "", emptyMap(), 5000)
        assertEquals(-1, out.exitCode)
        assertEquals("Plugin supervisor unavailable", out.stderr)
        assertTrue(out.stdout.isEmpty() && !out.timedOut && !out.outcomeUnknown)
    }

    @Test fun closedOwnerCannotReadmitToolOrHook() = runBlocking {
        val runner = PluginScriptRunner()
        runner.close()
        val tool = runCatching { runner.run(tmp.newFile(), tmp.newFile(), emptyMap(), 5000) }
        val hook = runCatching { runner.runStdin(tmp.newFile(), "", emptyMap(), 5000) }
        assertTrue(tool.exceptionOrNull() is CancellationException)
        assertTrue(hook.exceptionOrNull() is CancellationException)
    }

    @Test fun toolSpecsMapEnabledPluginTools() {
        val files = tmp.newFolder("files")
        val dir = File(files, "plugins/com.mika.purge-lite")
        dir.mkdirs()
        File(dir, "manifest.json").writeText(
            """{"schema":1,"id":"com.mika.purge-lite","name":"x","version":"1.0.0","kind":"capability","permissions":["run-scripts"],"tools":[{"name":"scan","description":"d","script":"scripts/scan.sh"},{"name":"patch","description":"d","script":"scripts/patch.sh","risk":"write"}],"skills":[]}"""
        )
        val registry = PluginRegistry(files, CoroutineScope(Dispatchers.Unconfined), appVersion = "0.1.45")
        val specs = registry.toolSpecs()
        assertEquals(listOf("plugin_com_mika_purge-lite_scan", "plugin_com_mika_purge-lite_patch"), specs.map { it.name })
        assertEquals(Risk.Read, specs[0].risk)
        assertEquals(Risk.Write, specs[1].risk)
        assertEquals("scripts/scan.sh", specs[0].scriptPath)
    }

    @Test fun readCappedLimitsOutput() {
        val input = java.io.ByteArrayInputStream("a".repeat(1000).toByteArray())
        assertEquals(100, readCapped(input, 100).length)
    }
}
