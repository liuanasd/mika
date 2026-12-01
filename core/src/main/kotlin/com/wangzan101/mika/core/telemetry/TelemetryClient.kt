package com.wangzan101.mika.core.telemetry

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@Serializable
private data class IngestBatchPayload(val events: List<TelemetryEvent>)

/**
 * On-demand real-time telemetry client for Mika's self-hosted monitoring backend.
 *
 * Transport policy:
 * - Connects WebSocket when a task starts; disconnects [idleDisconnectMs] (60s) after all tasks end.
 * - Normal updates pushed every [pushIntervalMs] (30s) or [pushEverySteps] (5 steps); errors,
 *   screen-switch/self-heal/rollback anomalies, and completion push immediately.
 * - Sends heartbeat every [heartbeatIntervalMs] (60s) while connected; zero connection when idle.
 * - Offline events persist in [queue] (max 500 items) and replay upon reconnect or HTTP batch flush
 *   (<= 20 items, <= 64 KB, exponential backoff up to 6 retries).
 * - Introduces 0 LLM tokens and authenticates strictly with a dedicated Monitor API Key.
 */
class TelemetryClient(
    private val baseUrlProvider: () -> String?,
    private val apiKeyProvider: () -> String?,
    private val queue: TelemetryDiskQueue,
    private val scope: CoroutineScope,
    private val http: OkHttpClient = defaultHttpClient(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val pushIntervalMs: Long = DEFAULT_PUSH_INTERVAL_MS,
    private val pushEverySteps: Int = DEFAULT_PUSH_EVERY_STEPS,
    private val heartbeatIntervalMs: Long = DEFAULT_HEARTBEAT_INTERVAL_MS,
    private val idleDisconnectMs: Long = DEFAULT_IDLE_DISCONNECT_MS,
    private val maxRetries: Int = DEFAULT_MAX_RETRIES,
    private val initialBackoffMs: Long = DEFAULT_INITIAL_BACKOFF_MS,
) : Closeable {
    private data class RunState(
        val runId: String,
        var lastPushedAtMs: Long = 0L,
        var lastPushedStep: Int = 0,
        val seq: AtomicInteger = AtomicInteger(0),
    )

    private val activeRuns = ConcurrentHashMap<String, RunState>()
    private val lock = Any()
    @Volatile private var ws: WebSocket? = null
    @Volatile private var wsOpen = false
    @Volatile private var connecting = false
    private var heartbeatJob: Job? = null
    private var idleCloseJob: Job? = null
    private var reconnectJob: Job? = null
    private var reconnectAttempt = 0
    @Volatile private var closed = false

    val isConnected: Boolean get() = wsOpen

    fun onRunStarted(runId: String, goal: String, appPackage: String? = null) {
        if (closed) return
        val state = activeRuns.computeIfAbsent(runId) { RunState(runId) }
        val now = clock()
        state.lastPushedAtMs = now
        state.lastPushedStep = 0
        cancelIdleClose()
        ensureConnected()
        emit(
            TelemetryEvent(
                runId = runId,
                seq = state.seq.incrementAndGet(),
                eventType = TelemetryEvent.TYPE_START,
                tsMs = now,
                goal = goal,
                appPackage = appPackage,
            ),
            immediate = true,
        )
    }

    fun onStepProgress(
        event: TelemetryEvent,
        forceImmediate: Boolean = false,
    ) {
        if (closed) return
        val state = activeRuns.computeIfAbsent(event.runId) { RunState(event.runId) }
        val now = event.tsMs
        val isAnomaly = event.errorKind != null ||
            event.eventType in IMMEDIATE_TYPES
        val stepDelta = event.step - state.lastPushedStep
        val timeDelta = now - state.lastPushedAtMs
        val shouldPush = forceImmediate || isAnomaly ||
            stepDelta >= pushEverySteps ||
            timeDelta >= pushIntervalMs
        if (!shouldPush) return
        state.lastPushedAtMs = now
        state.lastPushedStep = event.step
        val numbered = event.copy(seq = state.seq.incrementAndGet())
        emit(numbered, immediate = true)
    }

    fun onRunFinished(event: TelemetryEvent) {
        if (closed) return
        val state = activeRuns.remove(event.runId)
        val seq = state?.seq?.incrementAndGet() ?: event.seq.coerceAtLeast(1)
        emit(event.copy(seq = seq, eventType = TelemetryEvent.TYPE_FINISH), immediate = true)
        if (activeRuns.isEmpty()) {
            scheduleIdleDisconnect()
        }
    }

    fun reportAnomaly(event: TelemetryEvent) {
        if (closed) return
        val state = activeRuns[event.runId]
        val seq = state?.seq?.incrementAndGet() ?: event.seq.coerceAtLeast(1)
        emit(event.copy(seq = seq), immediate = true)
    }

    private fun emit(event: TelemetryEvent, immediate: Boolean) {
        val clean = TelemetrySanitizer.sanitize(event)
        queue.enqueue(clean)
        if (!immediate) return
        if (wsOpen) {
            val socket = ws
            if (socket != null && socket.send(clean.toCompactJson())) {
                return
            }
        }
        if (activeRuns.isNotEmpty()) {
            ensureConnected()
        }
        scope.launch(Dispatchers.IO) { flushQueueViaHttp() }
    }

    private fun normalizedBaseUrl(): String? =
        baseUrlProvider()?.trim()?.trimEnd('/')?.takeIf { it.startsWith("http://") || it.startsWith("https://") }

    private fun wsUrl(base: String): String = when {
        base.startsWith("https://") -> "wss://${base.removePrefix("https://")}/ws"
        base.startsWith("http://") -> "ws://${base.removePrefix("http://")}/ws"
        else -> "$base/ws"
    }

    internal fun ensureConnected() {
        if (closed) return
        val base = normalizedBaseUrl() ?: return
        val key = apiKeyProvider()?.trim()?.takeIf { it.isNotEmpty() } ?: return
        synchronized(lock) {
            if (wsOpen || connecting || closed) return
            connecting = true
        }
        val request = Request.Builder()
            .url(wsUrl(base))
            .header(HEADER_MONITOR_KEY, key)
            .build()
        ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(lock) {
                    connecting = false
                    wsOpen = true
                    reconnectAttempt = 0
                }
                startHeartbeat()
                scope.launch(Dispatchers.IO) { replayQueuedOverWs() }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val obj = runCatching { TelemetrySanitizer.JSON.parseToJsonElement(text) as? JsonObject }.getOrNull()
                    ?: return
                val ackId = (obj["ack"] as? JsonPrimitive)?.contentOrNull
                if (!ackId.isNullOrBlank()) {
                    queue.ack(setOf(ackId))
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                onDisconnected(webSocket)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                onDisconnected(webSocket)
            }
        })
    }

    private fun onDisconnected(socket: WebSocket) {
        val shouldReconnect = synchronized(lock) {
            if (ws !== socket) return
            ws = null
            wsOpen = false
            connecting = false
            heartbeatJob?.cancel()
            heartbeatJob = null
            !closed && activeRuns.isNotEmpty()
        }
        if (shouldReconnect) {
            scheduleReconnect()
        }
    }

    private fun startHeartbeat() {
        synchronized(lock) {
            heartbeatJob?.cancel()
            heartbeatJob = scope.launch(Dispatchers.IO) {
                while (isActive && wsOpen) {
                    delay(heartbeatIntervalMs)
                    if (!wsOpen || activeRuns.isEmpty()) continue
                    val now = clock()
                    for (runId in activeRuns.keys) {
                        val state = activeRuns[runId] ?: continue
                        val hb = TelemetrySanitizer.sanitize(
                            TelemetryEvent(
                                runId = runId,
                                seq = state.seq.incrementAndGet(),
                                eventType = TelemetryEvent.TYPE_HEARTBEAT,
                                tsMs = now,
                                step = state.lastPushedStep,
                            ),
                        )
                        ws?.send(hb.toCompactJson())
                    }
                }
            }
        }
    }

    private fun scheduleReconnect() {
        synchronized(lock) {
            if (reconnectJob?.isActive == true || closed) return
            if (reconnectAttempt >= maxRetries) return
            val backoff = (initialBackoffMs shl reconnectAttempt.coerceAtMost(5)).coerceAtMost(60_000L)
            reconnectAttempt++
            reconnectJob = scope.launch(Dispatchers.IO) {
                delay(backoff)
                if (activeRuns.isNotEmpty() && !closed) {
                    ensureConnected()
                }
            }
        }
    }

    private fun cancelIdleClose() {
        synchronized(lock) {
            idleCloseJob?.cancel()
            idleCloseJob = null
        }
    }

    private fun scheduleIdleDisconnect() {
        synchronized(lock) {
            idleCloseJob?.cancel()
            idleCloseJob = scope.launch(Dispatchers.IO) {
                delay(idleDisconnectMs)
                if (activeRuns.isEmpty()) {
                    flushQueueViaHttp()
                    disconnectNow()
                }
            }
        }
    }

    private fun disconnectNow() {
        val socket = synchronized(lock) {
            heartbeatJob?.cancel()
            heartbeatJob = null
            reconnectJob?.cancel()
            reconnectJob = null
            wsOpen = false
            connecting = false
            ws.also { ws = null }
        }
        socket?.close(1000, "idle")
    }

    private suspend fun replayQueuedOverWs() {
        while (wsOpen && !closed) {
            val batch = queue.peekBatch()
            if (batch.isEmpty()) break
            val socket = ws ?: break
            var allSent = true
            for (ev in batch) {
                if (!socket.send(ev.toCompactJson())) {
                    allSent = false
                    break
                }
            }
            if (!allSent) break
            // Allow server ACKs to drain before peeking next batch; fallback to HTTP if not acked.
            delay(150)
            if (queue.peekBatch().firstOrNull()?.eventId == batch.first().eventId) {
                flushQueueViaHttp()
                break
            }
        }
    }

    /** Flushes queued offline events over HTTP POST /api/ingest with <=20 items / <=64KB batches and exponential backoff. */
    suspend fun flushQueueViaHttp(): Boolean = withContext(Dispatchers.IO) {
        val base = normalizedBaseUrl() ?: return@withContext false
        val key = apiKeyProvider()?.trim()?.takeIf { it.isNotEmpty() } ?: return@withContext false
        while (true) {
            val batch = queue.peekBatch(TelemetryDiskQueue.MAX_BATCH_ITEMS, TelemetryDiskQueue.MAX_BATCH_BYTES)
            if (batch.isEmpty()) return@withContext true
            val payload = TelemetrySanitizer.JSON.encodeToString(IngestBatchPayload(batch))
            var delivered = false
            var backoff = initialBackoffMs
            for (attempt in 1..maxRetries) {
                val ok = try {
                    val req = Request.Builder()
                        .url("$base/api/ingest")
                        .header(HEADER_MONITOR_KEY, key)
                        .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                        .build()
                    http.newCall(req).execute().use { resp -> resp.isSuccessful }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
                if (ok) {
                    delivered = true
                    break
                }
                if (attempt < maxRetries) {
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(60_000L)
                }
            }
            if (!delivered) return@withContext false
            queue.ack(batch.map { it.eventId }.toSet())
        }
        @Suppress("UNREACHABLE_CODE")
        true
    }

    override fun close() {
        closed = true
        cancelIdleClose()
        disconnectNow()
    }

    companion object {
        const val HEADER_MONITOR_KEY = "X-Monitor-Key"
        const val DEFAULT_PUSH_INTERVAL_MS = 30_000L
        const val DEFAULT_PUSH_EVERY_STEPS = 5
        const val DEFAULT_HEARTBEAT_INTERVAL_MS = 60_000L
        const val DEFAULT_IDLE_DISCONNECT_MS = 60_000L
        const val DEFAULT_MAX_RETRIES = 6
        const val DEFAULT_INITIAL_BACKOFF_MS = 1_000L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val IMMEDIATE_TYPES = setOf(
            TelemetryEvent.TYPE_ERROR,
            TelemetryEvent.TYPE_SCREEN_SWITCH,
            TelemetryEvent.TYPE_SELF_HEAL,
            TelemetryEvent.TYPE_SHIZUKU_RECONNECT,
            TelemetryEvent.TYPE_ROLLBACK,
            TelemetryEvent.TYPE_FINISH,
        )

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .pingInterval(30, TimeUnit.SECONDS)
            .build()
    }
}
