package com.wangzan101.mika.cloud

/** v4.4 C04-1: a target identity that survives dynamic-list row insertion.
 * The frame-local ordinal ref (eN) is NOT part of identity; rowKey + neighbour
 * signature + parent container hash + app signing digest bind the exact row. */
internal data class StableTargetIdentity(
    val packageName: String,
    val signingDigest: String,
    val versionCode: Long,
    val displayId: Int,
    val windowId: Int,
    val taskId: String,
    val goalRevisionId: Int,
    val role: String,
    val actionCapability: Int,
    val resourceId: String,
    val label: String,
    val rowKey: String,
    val neighborSignature: String,
    val parentContainerHash: String,
    val checked: Boolean?,
)

internal sealed interface RebindResult {
    data class Matched(val control: PlanControl) : RebindResult
    data class Rejected(val code: String) : RebindResult
}

internal fun rebindUniqueTarget(
    planned: StableTargetIdentity,
    liveSigningDigest: String,
    liveDisplayId: Int,
    liveWindowId: Int,
    liveTaskId: String,
    liveRevisionId: Int,
    liveItems: List<PlanControl>,
    identityOf: (PlanControl) -> StableTargetIdentity,
): RebindResult {
    if (liveSigningDigest != planned.signingDigest) return RebindResult.Rejected("APP_SIGNING_MISMATCH")
    if (liveDisplayId != planned.displayId || liveWindowId != planned.windowId) return RebindResult.Rejected("STALE_DISPLAY_OR_WINDOW")
    if (liveTaskId != planned.taskId || liveRevisionId != planned.goalRevisionId) return RebindResult.Rejected("STALE_REVISION")
    val matches = liveItems.filter { item ->
        val cand = identityOf(item)
        item.clickable && !item.protectedParent &&
            cand.packageName == planned.packageName &&
            cand.role == planned.role &&
            cand.resourceId == planned.resourceId &&
            cand.label == planned.label &&
            cand.rowKey == planned.rowKey &&
            cand.neighborSignature == planned.neighborSignature &&
            cand.parentContainerHash == planned.parentContainerHash &&
            cand.checked == planned.checked
    }
    return when (matches.size) {
        1 -> RebindResult.Matched(matches.single())
        0 -> RebindResult.Rejected("TARGET_NOT_FOUND")
        else -> RebindResult.Rejected("AMBIGUOUS_TARGET_REBIND")
    }
}