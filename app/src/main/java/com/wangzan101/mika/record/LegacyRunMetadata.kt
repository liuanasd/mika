package com.wangzan101.mika.record

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Legacy local_run is an unbound diagnostic archive, NOT a task-bound feedback channel.
 * Rebuild the same closed projection both before queueing and just before network I/O:
 * pending files can predate this policy. No prompt, goal, answer, arguments, display
 * text, raw event, arbitrary package/domain, or unknown field is safe by its key alone.
 */
internal class LegacyRunMetadata private constructor(
    val run: JsonObject,
    val events: String,
    val metrics: JsonObject?,
) {
    fun pendingJson(): String = buildJsonObject {
        put("run_id", run.getValue("id"))
        put("run", run)
        put("events", events)
        metrics?.let { put("metrics", it) }
    }.toString()

    companion object {
        val idPattern = Regex("""[0-9]{8}-[0-9]{6}-[a-z0-9]{6}""")
        private val outcomes = setOf("succeeded", "unverified", "failed", "cancelled", "error")
        private val judgments = setOf("done", "partial", "not_possible", "unknown")
        private val counts = setOf("steps", "inputTokens", "outputTokens", "cachedTokens")
        private val measurements = counts + setOf(
            "totalMs", "firstFeedbackMs", "modelCalls", "lightCalls", "callsWithoutUsage",
            "allCalls", "allHttpCalls", "allInputTokens", "allOutputTokens", "modelMs",
            "retryWaitMs", "observeMs", "actMs", "uiWaitMs", "settleMs", "typeMs", "paceMs",
            "readMs", "shotMs", "ocrMs", "gestureMs", "observeCalls", "actCalls",
        )

        fun metricsEntry(source: JsonObject): Pair<String, JsonObject>? {
            val id = source.string("runId")?.takeIf { idPattern.matches(it) } ?: return null
            return id to buildJsonObject {
                put("runId", id)
                for (key in measurements) source.number(key)?.let { put(key, it) }
            }
        }

        fun fromPending(id: String, payload: JsonObject): LegacyRunMetadata? {
            if (payload.string("run_id") != id) return null
            val run = payload["run"] as? JsonObject ?: return null
            val events = payload.string("events") ?: return null
            val metrics = payload["metrics"]?.let { it as? JsonObject ?: return null }
            return project(id, run, events.lineSequence(), metrics)
        }

        fun project(
            id: String,
            run: JsonObject,
            events: Sequence<String>,
            metrics: JsonObject?,
        ): LegacyRunMetadata? {
            if (!idPattern.matches(id) || run.string("id") != id) return null
            val start = run.number("startedAtMs", 9_999_999_999_999L) ?: return null
            val end = run.number("endedAtMs", 9_999_999_999_999L) ?: return null
            if (end < start) return null
            val summary = buildJsonObject {
                put("id", id)
                put("startedAtMs", start)
                put("endedAtMs", end)
                run.string("outcome")?.takeIf { it in outcomes }?.let { put("outcome", it) }
                run.string("judged")?.takeIf { it in judgments }?.let { put("judged", it) }
                for (key in counts) run.number(key)?.let { put(key, it) }
            }
            val usage = metrics?.let { source ->
                metricsEntry(source)?.takeIf { it.first == id }?.second ?: return null
            }
            // Relay accepts only this exact Settings marker or "". Do not copy the original
            // event or infer its package from arbitrary model text or nested tool JSON.
            val marker = if (events.any(::isSettingsObservation)) settingsMarker else ""
            return LegacyRunMetadata(summary, marker, usage)
        }

        private const val SETTINGS = "com.android.settings"
        private val settingsMarker = buildJsonObject {
            put("type", "observed_metadata")
            put("place", buildJsonObject {
                put("kind", "app")
                put("name", SETTINGS)
            })
        }.toString()

        private fun isSettingsObservation(line: String): Boolean {
            if (line == settingsMarker) return true
            if (line.length > 128 * 1024 || !line.contains(SETTINGS)) return false
            val event = runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: return false
            if (event.string("type") != "observed") return false
            if ("untrusted" in event && event["untrusted"] != JsonPrimitive(false)) return false
            val place = event["place"] as? JsonObject ?: return false
            return place.string("kind") == "app" && place.string("name") == SETTINGS
        }

        private fun JsonObject.string(key: String): String? =
            (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun JsonObject.number(key: String, max: Long = Int.MAX_VALUE.toLong()): Long? =
            (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it in 0L..max }
    }
}
