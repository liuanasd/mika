package com.wangzan101.mika.cloud

import android.os.SystemClock
import com.wangzan101.mika.core.cloud.CloudApi
import com.wangzan101.mika.core.cloud.CloudHttpError
import com.wangzan101.mika.core.model.ModelError
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * This is observation recovery, never native action replay. An old server, an
 * issued proposal, a pending local write or a different page has no fallback.
 * The active engine owns the lease; its in-memory authority is not recreated
 * from the journal after process death. STOP interrupts every wait.
 */
internal class V2PlanRecovery {
    class Round(val frame: PlanFrame, val started: Long, val response: JsonObject)

    private var refreshed = 0

    private fun recoverable(e: Exception): Boolean = when (e) {
        is ModelError.Network -> true
        is CloudHttpError -> when (e.status) {
            429 -> e.code == "MODEL_UPSTREAM_RATE_LIMITED"
            503 -> e.code == "MODEL_UPSTREAM_UNAVAILABLE" || e.code == "MODEL_UNAVAILABLE"
            504 -> e.code == "MODEL_UPSTREAM_TIMEOUT"
            else -> false
        }
        else -> false
    }

    // A dropped STATUS may be read again. Never poll the single-use native
    // preflight (the status call here deliberately has no action ID).
    private suspend fun checkpoint(api: CloudApi, taskId: String, index: Int): Long? = withTimeoutOrNull(12_000) {
        repeat(3) { attempt ->
            val state = try {
                api.planStatusV2(taskId)
            } catch (e: ModelError.Network) {
                if (attempt == 2) return@withTimeoutOrNull null
                delay(1_000L shl attempt)
                return@repeat
            }
            if (planState(state, taskId, index) != "RUNNING") return@withTimeoutOrNull null
            val wait = state["next_observation_in_ms"] as? JsonPrimitive ?: return@withTimeoutOrNull null
            if (wait.isString) return@withTimeoutOrNull null
            return@withTimeoutOrNull wait.longOrNull?.takeIf { it in 0L..595_000L }
        }
        null
    }

    suspend fun plan(
        api: CloudApi, taskId: String, index: Int, initial: PlanFrame, screen: V2PlanScreen,
        expires: Long, mayRefresh: () -> Boolean, submit: suspend (PlanFrame, String?) -> JsonObject,
    ): Round {
        var frame = initial
        var resumeOf: String? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            val started = SystemClock.elapsedRealtime()
            try {
                return Round(frame, started, submit(frame, resumeOf))
            } catch (e: Exception) {
                if (!recoverable(e) || refreshed >= 2 || index !in 1..30 || !mayRefresh()) throw e
                val wait = checkpoint(api, taskId, index) ?: throw e
                if (!mayRefresh() || SystemClock.elapsedRealtime() + wait >= expires) throw e
                delay(wait)
                if (!mayRefresh()) throw e
                val fresh = screen.stable()
                if (!mayRefresh() || !frame.same(fresh) || fresh.id == frame.id) throw e
                resumeOf = frame.id
                frame = fresh
                refreshed++
            }
        }
    }
}
