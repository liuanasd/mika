package com.wangzan101.mika.core.device.shell

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/**
 * Periodic heartbeat & exponential-backoff auto-reconnect watchdog for Shizuku / Shell helper channel.
 *
 * Probes [probe] every [intervalMs]. When a probe fails, attempts [reconnect] with bounded
 * exponential backoff ([initialBackoffMs] .. [maxBackoffMs], up to [maxRetries]) before reporting failure.
 */
class ShizukuHeartbeat(
    private val scope: CoroutineScope,
    private val isWanted: () -> Boolean,
    private val probe: suspend () -> Boolean,
    private val reconnect: suspend () -> Boolean,
    private val onEvent: (event: String, ok: Boolean, attempt: Int) -> Unit = { _, _, _ -> },
    private val intervalMs: Long = DEFAULT_INTERVAL_MS,
    private val initialBackoffMs: Long = DEFAULT_INITIAL_BACKOFF_MS,
    private val maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS,
    private val maxRetries: Int = DEFAULT_MAX_RETRIES,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    val reconnectAttempts = AtomicInteger(0)
    val reconnectSuccesses = AtomicInteger(0)

    @Volatile private var job: Job? = null

    @Synchronized
    fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            while (isActive) {
                sleep(intervalMs)
                if (!isWanted()) continue
                checkOnce()
            }
        }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }

    /** Executes one heartbeat probe + auto-reconnect cycle if dead. Returns true if healthy/recovered. */
    suspend fun checkOnce(): Boolean {
        val alive = try {
            probe()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
        if (alive) return true

        var backoff = initialBackoffMs
        for (attempt in 1..maxRetries) {
            reconnectAttempts.incrementAndGet()
            val recovered = try {
                reconnect() && probe()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                false
            }
            onEvent("shizuku_reconnect", recovered, attempt)
            if (recovered) {
                reconnectSuccesses.incrementAndGet()
                return true
            }
            if (attempt < maxRetries) {
                sleep(backoff)
                backoff = (backoff * 2).coerceAtMost(maxBackoffMs)
            }
        }
        return false
    }

    companion object {
        const val DEFAULT_INTERVAL_MS = 15_000L
        const val DEFAULT_INITIAL_BACKOFF_MS = 1_000L
        const val DEFAULT_MAX_BACKOFF_MS = 15_000L
        const val DEFAULT_MAX_RETRIES = 5
    }
}
