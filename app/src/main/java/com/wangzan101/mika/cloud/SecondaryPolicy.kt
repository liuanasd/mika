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
