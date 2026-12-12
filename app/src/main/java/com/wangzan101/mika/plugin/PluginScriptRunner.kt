package com.wangzan101.mika.plugin

import com.wangzan101.mika.core.tool.ScriptResult
import com.wangzan101.mika.core.tool.ScriptRunner
import com.wangzan101.mika.core.tool.PluginToolSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One instance per TaskRun, shared by its tools and prompt hooks. Native
 * mikarun owns the process group and acts as a subreaper. Never fall back to
 * direct sh: losing the immediate shell is not a descendant-exit receipt.
 */
class PluginScriptRunner internal constructor(
    private val shell: String = "/system/bin/sh",
    private val envProvider: () -> Map<String, String>? = { null },
    private val launcher: VerifiedPluginLauncher? = null,
    private val stopped: () -> Boolean = { false },
    private val toolGates: Map<PluginToolSpec, () -> Boolean> = emptyMap(),
) : ScriptRunner, AutoCloseable {
    // Only mikarun --plugin-reap-v1 emits these after observing both its
    // direct child and ECHILD. No child status, signal number or script text
    // is itself a receipt. Clean shutdown is distinct from business success.
    private enum class ReapReceipt(val wire: Int) {
        OK(81), ERROR(82), STOPPED(83), TIMEOUT(84), UNCERTAIN(85);
        companion object {
            fun read(process: Process): ReapReceipt? {
                val status = process.exitValue()
                return entries.singleOrNull { it.wire == status }
            }
        }
    }

    /** One proof per admitted supervisor. Never discard a receipt obtained
     * before cancellation, a timeout or loss of the script's output pipes. */
    private class OwnedExit(val process: Process) {
        private var receipt: ReapReceipt? = null
        val hasReceipt get() = receipt != null

        // Only after Process.waitFor has observed the verified supervisor's exit.
        fun readReceipt(): ReapReceipt? = receipt ?: ReapReceipt.read(process)?.also { receipt = it }

        fun awaitCleanup() {
            if (hasReceipt) return
            // Signal the supervisor first; forcibly killing it loses its verdict.
            runCatching {
                if (process.isAlive) process.destroy()
                if (process.waitFor(14, TimeUnit.SECONDS)) readReceipt() else null
            }
        }
    }

    private val closed = AtomicBoolean()
    private val outcomeUnknown = AtomicBoolean()
    private val missingReap = AtomicBoolean()
    private val jobs = ConcurrentHashMap.newKeySet<Job>()

    // A failed cleanup is sticky for the whole run. Do not advertise "stopped"
    // merely because the caller cancelled or the direct child exited.
    val terminationUnverified get() = jobs.isNotEmpty() || missingReap.get()
    val outcomeUnverified get() = outcomeUnknown.get()

    override fun toolGate(spec: PluginToolSpec): () -> Boolean = toolGates[spec] ?: { false }

    internal suspend fun canTransform(): Boolean = withContext(Dispatchers.IO) {
        checkRunning()
        val ready = launcher?.scriptsReady() == true
        checkRunning()
        ready
    }

    override fun close() {
        closed.set(true)
        jobs.forEach { it.cancel() } // never block the STOP/UI thread on process I/O
    }

    override suspend fun run(script: File, argsFile: File, env: Map<String, String>, timeoutMs: Long) =
        execute(script, argsFile, null, env, timeoutMs)

    override suspend fun runStdin(script: File, stdin: String, env: Map<String, String>, timeoutMs: Long) =
        execute(script, null, stdin, env, timeoutMs)

    private suspend fun execute(
        script: File, args: File?, stdin: String?, env: Map<String, String>, timeoutMs: Long,
    ): ScriptResult = withContext(Dispatchers.IO) {
        val owner = currentCoroutineContext().job
        jobs.add(owner)
        try {
            checkRunning()
            val supervisor = launcher?.currentFile()
            if (supervisor == null || shell != "/system/bin/sh" || timeoutMs !in 1L..3_600_000L) {
                return@withContext ScriptResult(-1, "", "Plugin supervisor unavailable", false)
            }
            val command = mutableListOf(
                supervisor.absolutePath, "--require-owned-lifetime", "--plugin-reap-v1",
                "--timeout", ((timeoutMs + 999) / 1000).toString(),
                "--net", "off", "--", shell, script.absolutePath,
            )
            args?.let { command.add(it.absolutePath) }
            val settings = envProvider()
                ?: return@withContext ScriptResult(-1, "", "Plugin settings unavailable", false)
            val builder = ProcessBuilder(command)
            builder.environment().apply {
                if (script.parentFile?.parentFile?.name == TRANSLATE_PLUGIN) {
                    if (keys.any(::retiredTranslateSetting) || settings.keys.any(::retiredTranslateSetting) ||
                        env.keys.any(::retiredTranslateSetting) || launcher?.supportsOfflineSegments() != true ||
                        !offlineTranslationScript(script)) {
                        return@withContext ScriptResult(-1, "", "Offline segments unavailable", false)
                    }
                    clear()
                    put("PATH", "/system/bin")
                    settings["MIKA_TRANSLATE_TARGET"]?.let { put("MIKA_TRANSLATE_TARGET", it) }
                } else {
                    keys.filter(::retiredTranslateSetting).forEach { remove(it) }
                    putAll(settings.filterKeys { !retiredTranslateSetting(it) })
                    putAll(env.filterKeys { !retiredTranslateSetting(it) })
                }
                keys.filter { it.startsWith("LD_") || it in setOf("ENV", "BASH_ENV", "SHELLOPTS") }
                    .forEach { remove(it) }
                args?.let { put("MIKA_ARGS_FILE", it.absolutePath) }
            }
            checkRunning()
            val process = builder.start()
            val owned = OwnedExit(process)
            try {
                checkRunning() // STOP racing start takes the same cleanup path
                collect(owned, stdin, timeoutMs)
            } catch (cancelled: CancellationException) {
                outcomeUnknown.set(true) // STOP does not establish what the script already did.
                throw cancelled
            } catch (_: Exception) {
                // Process admission happened; do not suggest replay on broken
                // pipes, lost output, or missing launcher receipts.
                uncertain()
            } finally {
                try {
                    withContext(NonCancellable + Dispatchers.IO) {
                        owned.awaitCleanup()
                        runCatching { process.inputStream.close() }
                        runCatching { process.errorStream.close() }
                        runCatching { process.outputStream.close() }
                    }
                } finally {
                    // Sticky across all tools and hooks; another process's
                    // verified cleanup must never clear a missing receipt.
                    if (!owned.hasReceipt) missingReap.set(true)
                }
            }
        } finally {
            jobs.remove(owner)
        }
    }

    private suspend fun checkRunning() {
        currentCoroutineContext().ensureActive()
        if (closed.get() || stopped() || missingReap.get() || outcomeUnknown.get()) {
            throw CancellationException("Plugin admission closed")
        }
    }

    private fun uncertain(timedOut: Boolean = false): ScriptResult {
        outcomeUnknown.set(true)
        return ScriptResult(-1, "", "Plugin outcome unverified", timedOut, outcomeUnknown = true)
    }

    private suspend fun collect(owned: OwnedExit, stdin: String?, timeoutMs: Long): ScriptResult {
        val process = owned.process
        // Drain both pipes while stdin is being written. Reader/writer tasks
        // are local to this one process, never detached on the common pool.
        val pipes = Executors.newFixedThreadPool(3)
        try {
            val out = pipes.submit<String> { process.inputStream.use { readCapped(it, MAX_OUTPUT_BYTES) } }
            val err = pipes.submit<String> { process.errorStream.use { readCapped(it, MAX_OUTPUT_BYTES) } }
            val input = pipes.submit<Unit> {
                process.outputStream.use { if (stdin != null) it.write(stdin.toByteArray(Charsets.UTF_8)) }
            }
            val finished = runInterruptible { process.waitFor(timeoutMs, TimeUnit.MILLISECONDS) }
            if (!finished) return uncertain(timedOut = true)
            val code = when (owned.readReceipt()) {
                ReapReceipt.OK -> 0
                ReapReceipt.ERROR -> 1
                ReapReceipt.TIMEOUT -> return uncertain(timedOut = true)
                ReapReceipt.STOPPED, ReapReceipt.UNCERTAIN, null -> return uncertain()
            }
            val result = runInterruptible {
                input.get(2, TimeUnit.SECONDS)
                ScriptResult(code, out.get(2, TimeUnit.SECONDS), err.get(2, TimeUnit.SECONDS), false)
            }
            checkRunning()
            return result
        } finally {
            pipes.shutdownNow()
        }
    }
}

/** 插件脚本输出最多进内存这么多;再多的丢弃(免得一个脚本把内存写爆)。 */
private const val MAX_OUTPUT_BYTES = 1_000_000

/** 读 [input] 最多 [maxBytes] 字节,其余读完丢弃后返回。 */
internal fun readCapped(input: java.io.InputStream, maxBytes: Int): String {
    val out = java.io.ByteArrayOutputStream()
    val chunk = ByteArray(8192)
    var total = 0
    while (total < maxBytes) {
        val n = input.read(chunk, 0, minOf(chunk.size, maxBytes - total))
        if (n < 0) break
        out.write(chunk, 0, n)
        total += n
    }
    while (input.read(chunk) >= 0) { /* drain the rest so the process isn't blocked on a full pipe */ }
    return String(out.toByteArray(), Charsets.UTF_8)
}
