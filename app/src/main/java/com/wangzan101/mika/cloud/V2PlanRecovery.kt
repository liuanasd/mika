package com.wangzan101.mika.cloud

import android.os.SystemClock
import com.wangzan101.mika.core.cloud.CloudApi
import com.wangzan101.mika.core.cloud.CloudHttpError
import com.wangzan101.mika.core.model.ModelError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.io.IOException

/**
 * Cloud SQLite is the durable source of truth. Reconnect by task + checkpoint;
 * never replay an HTTP POST carrying a stale frame or consume preflight twice.
 * A checkpoint is NOT a reusable grant after the local device lease is lost.
 */
internal class V2PlanRecovery(
    private val task: String,
    startedAt: Long,
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
) {
    companion object {
        // Controller and Relay independently cap the entire transcript at 3072 code points.
        const val MAX_REVISIONS = 3072
        private const val SESSION_MS = 8 * 60 * 60_000L
        private const val RENEW_LEAD_MS = 32 * 60_000L
    }

    // Local monotonic watchdog, never compared with Relay wall time. A fresh
    // grant can renew it only while valid; a STATUS poll or a replay cannot.
    var expires = startedAt + SESSION_MS
        private set
    private var lastGrantAt = startedAt

    var checkpoint = ""
        private set
    var revision = 1
        private set
    var acceptedStep = 0
        private set
    var note = ""
        private set
    private var retry = 0
    @Volatile var maxRetries = 24

    fun enqueue(text: String) {
        if (text.isBlank()) return
        note = listOf(note, text).filter(String::isNotBlank).joinToString("；")
        require(note.codePointCount(0, note.length) <= 512 && revision < MAX_REVISIONS)
    }

    fun accept(value: JsonObject, index: Int, requireRevision: Boolean, grantedAt: Long? = null): Boolean {
        require(value["task_id"] == JsonPrimitive(task) && value["step"] == JsonPrimitive(index))
        val cp = value["checkpoint_id"] as? JsonPrimitive ?: error("missing checkpoint")
        require(cp.isString && Regex("cp_[a-f0-9]{32}").matches(cp.content))
        val number = value["goal_revision_id"] as? JsonPrimitive ?: error("missing revision")
        val next = requireNotNull(number.intOrNull)
        val revised = next == revision + 1
        require(!number.isString && index > 0 && index - acceptedStep in 0..1 && next in 1..MAX_REVISIONS &&
            (next == revision && !requireRevision || revised && note.isNotEmpty()))
        if (grantedAt != null) {
            require(grantedAt in lastGrantAt until expires && cp.content != checkpoint)
            if (acceptedStep > 0 && index > acceptedStep && expires - grantedAt <= RENEW_LEAD_MS) {
                expires = grantedAt + SESSION_MS
            }
            lastGrantAt = grantedAt
        }
        if (revised) note = ""
        acceptedStep = index
        revision = next
        checkpoint = cp.content
        return revised
    }

    fun progressed() { retry = 0 }

    internal fun recoverable(e: Exception): Boolean = when (e) {
        is CancellationException -> false
        is IOException, is ModelError.Network -> true
        is CloudHttpError -> when (e.status) {
            408, 502, 503, 504 -> true
            422 -> e.code in setOf("INVALID_PLAN_REPLY", "MODEL_PROPOSAL_REJECTED")
            429 -> e.code == "MODEL_UPSTREAM_RATE_LIMITED"
            409 -> e.code in setOf("PLAN_CHANGED_OR_EXPIRED", "PLAN_BUSY", "TASK_BUSY", "PLANNING_IN_PROGRESS",
                "STALE_CHECKPOINT", "CHECKPOINT_MISMATCH", "PLAN_PENDING")
            else -> false
        }
        else -> false
    }

    suspend fun backoff(e: Exception, update: () -> Unit) {
        currentCoroutineContext().ensureActive()
        if (!recoverable(e) || retry >= maxRetries.coerceIn(4, 60)) throw e
        update()
        delay(650L shl (retry++).coerceAtMost(4))
    }

    data class Status(val step: Int, val mode: String, val state: String, val revised: Boolean, val wait: Long)

    suspend fun status(api: CloudApi, expires: Long, current: () -> Boolean, update: () -> Unit): Status {
        var poll = 0
        while (current() && elapsedRealtime() < expires) {
            currentCoroutineContext().ensureActive()
            val value = try {
                api.planStatusV2(task)
            } catch (e: Exception) {
                if (e is CloudHttpError && e.status == 404 && checkpoint.isEmpty())
                    return Status(1, "NEW", "RUNNING", false, 0)
                if (!recoverable(e)) throw e
                update()
                // Poll STATUS only, no new model call or native action while offline.
                delay(800L shl (poll++).coerceAtMost(5))
                continue
            }
            val state = planState(value, task)
            val index = requireNotNull((value["step"] as? JsonPrimitive)?.intOrNull)
            val mode = (value["checkpoint_mode"] as? JsonPrimitive)?.content.orEmpty()
            require(index > 0 && mode in setOf("REPLAN", "RECEIPT", "HELD", "TERMINAL", "BLOCKED"))
            val revised = accept(value, index, false)
            val wait = (value["next_observation_in_ms"] as? JsonPrimitive)?.longOrNull ?: 0L
            return Status(index, mode, state, revised, wait.coerceIn(0, 75_000))
        }
        throw PlanHalt("SESSION_CHANGED", "任务已停止或已过期。")
    }
}
