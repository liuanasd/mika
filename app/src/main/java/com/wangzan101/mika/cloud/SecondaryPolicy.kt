package com.wangzan101.mika.cloud

import com.wangzan101.mika.ui.components.FramePacingPolicy
import com.wangzan101.mika.ui.components.PacingSignals
import com.wangzan101.mika.ui.components.PacingWorkload

/** Pure, fail-closed gates, shared by planning and the local island renderer. */
internal object SecondaryPolicy {
    fun available(enabled: Boolean, sdk: Int, hasIsland: Boolean, pairedOrShizuku: Boolean,
                  paused: Boolean, rooted: Boolean, uid: Int?, unlocked: Boolean): Boolean =
        enabled && sdk >= 34 && hasIsland && pairedOrShizuku && !paused && !rooted && uid == 2000 && unlocked

    // This is a budget for the local preview, not an assertion about panel speed.
    fun previewHz(expanded: Boolean, recentAction: Boolean, constrained: Boolean): Int {
        val workload = when {
            !expanded -> PacingWorkload.IDLE
            recentAction -> PacingWorkload.STREAMING
            else -> PacingWorkload.AMBIENT
        }
        // Keep the more conservative side-preview cap, never the producer rate.
        val cap = if (constrained) 5 else if (recentAction) 30 else 8
        return minOf(cap, FramePacingPolicy.targetFps(
            PacingSignals(workload, powerSave = constrained), panelHz = 30f,
        ))
    }

    /** Driven exclusively by actual producer callbacks. Keep the original phase rather than
     * rounding 33.33 ms up on each callback (34 ms can select only every third 60 Hz frame).
     * Drop missed slots after a stall; never schedule a timer or a catch-up burst. */
    class PreviewCadence {
        private var current = 0
        private var nextNs = 0L
        fun reset() { current = 0; nextNs = 0L }
        fun due(nowNs: Long, hz: Int): Boolean {
            if (hz <= 0) { reset(); return false }
            val periodNs = 1_000_000_000L / hz
            if (hz == current && nowNs < nextNs - 500_000L) return false
            nextNs = if (current != hz || nowNs - nextNs >= periodNs / 2)
                nowNs + periodNs else nextNs + periodNs
            current = hz
            return true
        }
    }

    /** Serialized by the output's monitor. A content change invalidates a frame, but
     * must not cancel the pending Binder installation of a freshly opened surface. */
    class PreviewLease {
        class Binding
        class Frame
        private var binding: Binding? = null
        var frame: Frame? = null
            private set

        fun begin(): Binding = Binding().also { binding = it; frame = null }
        fun owns(ticket: Binding) = binding === ticket
        fun installed(ticket: Binding) {
            if (owns(ticket)) frame = Frame()
        }
        fun invalidate() {
            if (frame != null) frame = Frame()
        }
        fun detach() {
            binding = null
            frame = null
        }
    }

    /** Coalesce bursts without losing the final window change between the last
     * check and releasing the worker. No frame data or accessibility events are kept. */
    class InspectionGate {
        private var running = false
        private var again = false

        @Synchronized fun request(): Boolean {
            if (running) { again = true; return false }
            running = true
            return true
        }

        @Synchronized fun next(): Boolean {
            if (again) { again = false; return true }
            running = false
            return false
        }
    }

    enum class Handoff { NOT_BOUND, UNCONFIRMED, CONFIRMED }

    /** The helper can acknowledge a move before Android changes the foreground task.
     * Never select a replacement task, even if it belongs to the same package. */
    fun handoff(display: Int, task: Int?, topForTarget: (Int) -> Int?, move: (Int) -> Boolean): Handoff {
        if (display <= 0 || task == null || task <= 0) return Handoff.NOT_BOUND
        return try {
            when {
                topForTarget(display) != task -> Handoff.NOT_BOUND
                !move(task) || topForTarget(0) != task -> Handoff.UNCONFIRMED
                else -> Handoff.CONFIRMED
            }
        } catch (_: Exception) {
            Handoff.UNCONFIRMED
        }
    }

    data class Proof(
        val display: Int, val task: Int, val window: Int, val epoch: Long,
        val focused: Boolean, val primaryFocused: Boolean, val exclusive: Boolean, val bound: Boolean,
        val publicTree: Boolean,
    ) {
        fun admissible(): Boolean = display > 0 && task > 0 && window >= 0 && focused && primaryFocused &&
            exclusive && bound && publicTree
    }

    /** Both proofs must belong to the same enrollment, target and accessibility epoch.
     * Frames queued before the preview was explicitly opened are never presented. */
    fun show(before: Proof?, after: Proof?, openedAtNs: Long, frameNs: Long, nowNs: Long): Boolean =
        before != null && before.admissible() && before == after && openedAtNs > 0 && frameNs >= openedAtNs &&
            frameNs <= nowNs && nowNs - frameNs <= 250_000_000L
}
