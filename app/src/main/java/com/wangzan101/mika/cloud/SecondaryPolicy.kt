package com.wangzan101.mika.cloud

/** Pure, fail-closed gates, shared by planning and the local island renderer. */
internal object SecondaryPolicy {
    fun available(enabled: Boolean, sdk: Int, hasIsland: Boolean, pairedOrShizuku: Boolean,
                  paused: Boolean, rooted: Boolean, uid: Int?, unlocked: Boolean): Boolean =
        enabled && sdk >= 34 && hasIsland && pairedOrShizuku && !paused && !rooted && uid == 2000 && unlocked

    // The display producer still has a consumer while folded. This is a presentation budget,
    // not a claim about panel refresh rate or that the virtualized app itself goes to sleep.
    fun presentationMs(expanded: Boolean, recentAction: Boolean, constrained: Boolean): Long? = when {
        !expanded -> null
        constrained -> 200L
        recentAction -> 34L
        else -> 125L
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
