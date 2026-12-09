package com.wangzan101.mika.core.supervise

import com.wangzan101.mika.core.agent.TaskState
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** A cancelled single-task request acknowledges only after execution and its slot are both gone. */
object CancellationBarrier {
    enum class Result { CANCELLED, NOT_CANCELLED, SUPERSEDED, UNCONFIRMED }

    suspend fun <T : Any> await(
        original: T,
        state: StateFlow<TaskState>,
        runs: StateFlow<List<T>>,
        sameTask: (T) -> Boolean,
        timeoutMs: Long,
    ): Result {
        val terminal = withTimeoutOrNull(timeoutMs) {
            combine(state, runs) { end, current -> end to current }
                .first { (end, current) -> end is TaskState.Terminal && current.none { it === original } }
                .first
        } ?: return Result.UNCONFIRMED
        // Re-read at the linearization point. A replacement is never cancelled by an old request.
        return classify(terminal, runs.value.any(sameTask))
    }

    fun classify(terminal: TaskState, hasMatchingLive: Boolean): Result = when {
        terminal !== TaskState.Cancelled -> Result.NOT_CANCELLED
        hasMatchingLive -> Result.SUPERSEDED
        else -> Result.CANCELLED
    }
}
