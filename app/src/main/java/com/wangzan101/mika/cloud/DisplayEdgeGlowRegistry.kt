package com.wangzan101.mika.cloud

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** v4.4 C06-1: collapsible public live progress shared by home canvas and capsule.
 * Reaching a terminal state auto-collapses both entries simultaneously. */
internal data class LiveProgressUiState(
    val taskId: String,
    val planSummary: String,
    val currentAction: String,
    val lastResult: String,
    val nextStep: String,
    val blocker: String?,
    val isTerminal: Boolean,
    val expanded: Boolean,
) {
    fun onTerminalReached(): LiveProgressUiState =
        copy(isTerminal = true, expanded = false)
}

/** One device lease, one visible rim. A reservation starts before handing a
 * task to the secondary display and outlives revocation until teardown. Thus
 * neither launch latency nor a protected-screen pause can relight display 0. */
internal class DisplayEdgeGlowRegistry {
    private val reservation = MutableStateFlow<Int?>(null)
    private val glowing = MutableStateFlow<Int?>(null)
    val secondary = reservation.asStateFlow()
    val activeDisplay = glowing.asStateFlow()

    @Synchronized fun reserve(displayId: Int): Boolean {
        if (displayId <= 0 || reservation.value != null) return false
        reservation.value = displayId
        glowing.value = null
        return true
    }

    @Synchronized fun setGlow(displayId: Int, active: Boolean) {
        if (displayId < 0) return
        if (!active) {
            if (glowing.value == displayId) glowing.value = null
            return
        }
        val bound = reservation.value
        if (bound != null && bound != displayId) return
        if (displayId == 0 && (glowing.value ?: 0) > 0) return
        glowing.value = displayId
    }

    /** Called from Binder death / cancellation as well as normal admission. */
    @Synchronized fun setBoundGlow(displayId: Int, active: Boolean) {
        if (displayId > 0 && reservation.value == displayId) setGlow(displayId, active)
    }

    @Synchronized fun release(displayId: Int) {
        if (reservation.value != displayId) return
        glowing.value = null
        reservation.value = null
    }

    fun isGlowActive(displayId: Int): Boolean = glowing.value == displayId
    @Synchronized fun clearAll() {
        glowing.value = null
        reservation.value = null
    }
}
