package com.wangzan101.mika.cloud

/** TYPE_SYSTEM is a mixed bucket (including application overlays). No raw owner
 * metadata leaves V33VisualWindow. A touch region alone is never pixel proof. */
internal object V33SystemOverlap {
    enum class Layer { BELOW, SAME, ABOVE }
    enum class Owner { UNREAD, UNKNOWN, OTHER, SELF_UNBOUND, SELF_BANNER }
    enum class Touch { EMPTY, DISJOINT, INTERSECTS }
    enum class Decision { REFUSE, BEHIND_TARGET, MASK_BANNER }

    fun decide(
        exactWindow: Boolean, targetExclusive: Boolean, passive: Boolean, layer: Layer,
        touch: Touch, targetCoversOverlap: Boolean, owner: Owner,
    ): Decision {
        if (!exactWindow || !targetExclusive || !passive || touch == Touch.EMPTY) return Decision.REFUSE
        return when {
            layer == Layer.BELOW && targetCoversOverlap -> Decision.BEHIND_TARGET
            layer == Layer.ABOVE && owner == Owner.SELF_BANNER -> Decision.MASK_BANNER
            else -> Decision.REFUSE
        }
    }
}
