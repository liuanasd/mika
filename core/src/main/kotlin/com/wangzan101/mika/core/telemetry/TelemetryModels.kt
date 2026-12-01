package com.wangzan101.mika.core.telemetry

import com.wangzan101.mika.core.net.UrlHost
import com.wangzan101.mika.core.run.record.RunMetrics
import com.wangzan101.mika.core.workspace.AtomicFiles
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/**
 * Privacy-safe telemetry event reusing only [RunMetrics] aggregate fields and safe operational status.
 * Never carries screenshots, screen text, full user prompts, passwords, OTPs, or card numbers.
 */
@Serializable
data class TelemetryEvent(
    val eventId: String = UUID.randomUUID().toString(),
    val runId: String,
    val seq: Int,
    val eventType: String,
    val tsMs: Long,
    val goal: String = "",
    val appPackage: String? = null,
    val siteDomain: String? = null,
    val step: Int = 0,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cachedTokens: Long = 0,
    val modelCalls: Int = 0,
    val lightCalls: Int = 0,
    val modelMs: Long = 0,
    val observeMs: Long = 0,
    val actMs: Long = 0,
    val readMs: Long = 0,
    val shotMs: Long = 0,
    val ocrMs: Long = 0,
    val settleMs: Long = 0,
    val totalMs: Long = 0,
    val screenSwitchState: String? = null,
    val selfHealCount: Int = 0,
    val shizukuReconnects: Int = 0,
    val errorKind: String? = null,
    val outcome: String? = null,
) {
    fun toCompactJson(): String = TelemetrySanitizer.JSON.encodeToString(this)

    companion object {
        const val TYPE_START = "start"
        const val TYPE_STEP = "step"
        const val TYPE_HEARTBEAT = "heartbeat"
        const val TYPE_ERROR = "error"
        const val TYPE_SCREEN_SWITCH = "screen_switch"
        const val TYPE_SELF_HEAL = "self_heal"
        const val TYPE_SHIZUKU_RECONNECT = "shizuku_reconnect"
        const val TYPE_ROLLBACK = "rollback"
        const val TYPE_FINISH = "finish"

        fun fromMetrics(
            metrics: RunMetrics,
            seq: Int,
            eventType: String,
            tsMs: Long,
            appPackage: String? = null,
            siteUrlOrDomain: String? = null,
            screenSwitchState: String? = null,
            selfHealCount: Int = 0,
            shizukuReconnects: Int = 0,
            errorKind: String? = metrics.failKind,
        ): TelemetryEvent = TelemetrySanitizer.sanitize(
            TelemetryEvent(
                runId = metrics.runId,
                seq = seq,
                eventType = eventType,
                tsMs = tsMs,
                goal = metrics.goal,
                appPackage = appPackage,
                siteDomain = siteUrlOrDomain,
                step = metrics.steps,
                inputTokens = metrics.inputTokens,
                outputTokens = metrics.outputTokens,
                cachedTokens = metrics.cachedTokens,
                modelCalls = metrics.modelCalls,
                lightCalls = metrics.lightCalls,
                modelMs = metrics.modelMs,
                observeMs = metrics.observeMs,
                actMs = metrics.actMs,
                readMs = metrics.readMs,
                shotMs = metrics.shotMs,
                ocrMs = metrics.ocrMs,
                settleMs = metrics.settleMs,
                totalMs = metrics.totalMs,
                screenSwitchState = screenSwitchState,
                selfHealCount = selfHealCount,
                shizukuReconnects = shizukuReconnects,
                errorKind = errorKind,
                outcome = metrics.outcome.takeIf { metrics.ended || eventType == TYPE_FINISH },
            ),
        )
    }
}

/** Strict allowlist sanitizer guaranteeing privacy and <= 1 KB per real-time step event. */
object TelemetrySanitizer {
    const val MAX_STEP_BYTES = 1_024
    private val PKG_RE = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
    private val CARD_OR_LONG_NUM_RE = Regex("\\b\\d{12,19}\\b")
    private val OTP_RE = Regex("(?i)(验证码|code|otp|pin|pwd|password|密码)[^0-9A-Za-z]{0,4}[0-9A-Za-z]{4,12}")
    private val SECRET_RE = Regex("(?i)(sk-[A-Za-z0-9_-]{8,}|bearer\\s+[A-Za-z0-9._-]{8,})")

    val JSON = Json {
        encodeDefaults = false
        explicitNulls = false
        ignoreUnknownKeys = true
    }

    fun sanitizeGoal(raw: String): String {
        val masked = raw
            .replace(SECRET_RE, "[redacted]")
            .replace(OTP_RE, "[redacted]")
            .replace(CARD_OR_LONG_NUM_RE, "[redacted]")
            .replace(Regex("\\s+"), " ")
            .trim()
        return masked.take(RunMetrics.GOAL_MAX)
    }

    fun sanitizePackage(raw: String?): String? =
        raw?.trim()?.takeIf { it.length <= 128 && PKG_RE.matches(it) }

    fun sanitizeDomain(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val host = UrlHost.of(if ("://" in trimmed) trimmed else "https://$trimmed")
            ?.lowercase()
            ?.take(128)
        return host?.takeIf { it.isNotBlank() && !it.contains('/') && !it.contains('?') }
    }

    fun sanitize(event: TelemetryEvent): TelemetryEvent {
        var clean = event.copy(
            goal = sanitizeGoal(event.goal),
            appPackage = sanitizePackage(event.appPackage),
            siteDomain = sanitizeDomain(event.siteDomain),
            screenSwitchState = event.screenSwitchState?.take(40),
            errorKind = event.errorKind?.take(64),
            outcome = event.outcome?.take(32),
        )
        // Enforce strict <= 1 KB wire size for single-step telemetry frames.
        if (clean.toCompactJson().toByteArray(Charsets.UTF_8).size > MAX_STEP_BYTES) {
            clean = clean.copy(goal = clean.goal.take(32))
        }
        return clean
    }
}

/**
 * Bounded offline disk queue (JSONL, max 500 events).
 * Batches strictly honor <= 20 items AND <= 64 KB per batch.
 */
class TelemetryDiskQueue(
    private val file: File,
    private val maxItems: Int = MAX_QUEUE_ITEMS,
) {
    private val lock = Any()

    fun enqueue(event: TelemetryEvent) = synchronized(lock) {
        val clean = TelemetrySanitizer.sanitize(event)
        val items = readLocked().toMutableList()
        if (items.any { it.eventId == clean.eventId }) return@synchronized
        items.add(clean)
        val bounded = if (items.size > maxItems) items.takeLast(maxItems) else items
        writeLocked(bounded)
    }

    fun size(): Int = synchronized(lock) { readLocked().size }

    fun peekBatch(
        maxCount: Int = MAX_BATCH_ITEMS,
        maxBytes: Int = MAX_BATCH_BYTES,
    ): List<TelemetryEvent> = synchronized(lock) {
        val items = readLocked()
        val batch = mutableListOf<TelemetryEvent>()
        var bytes = 24 // {"events":[...]} wrapper overhead
        for (ev in items) {
            if (batch.size >= maxCount) break
            val cost = ev.toCompactJson().toByteArray(Charsets.UTF_8).size + 1
            if (batch.isNotEmpty() && bytes + cost > maxBytes) break
            batch += ev
            bytes += cost
        }
        batch
    }

    fun ack(eventIds: Set<String>) = synchronized(lock) {
        if (eventIds.isEmpty()) return@synchronized
        val remaining = readLocked().filterNot { it.eventId in eventIds }
        writeLocked(remaining)
    }

    fun clear() = synchronized(lock) {
        if (file.exists()) file.delete()
    }

    private fun readLocked(): List<TelemetryEvent> {
        if (!file.isFile) return emptyList()
        return runCatching {
            file.readLines()
                .filter { it.isNotBlank() }
                .mapNotNull { line ->
                    runCatching { TelemetrySanitizer.JSON.decodeFromString<TelemetryEvent>(line) }.getOrNull()
                }
        }.getOrDefault(emptyList())
    }

    private fun writeLocked(items: List<TelemetryEvent>) {
        runCatching {
            file.parentFile?.mkdirs()
            val body = items.joinToString("") { TelemetrySanitizer.JSON.encodeToString(it) + "\n" }
            AtomicFiles.write(file, body, durable = false)
        }
    }

    companion object {
        const val MAX_QUEUE_ITEMS = 500
        const val MAX_BATCH_ITEMS = 20
        const val MAX_BATCH_BYTES = 64 * 1024
        const val FILE_NAME = "telemetry-queue.jsonl"
    }
}
