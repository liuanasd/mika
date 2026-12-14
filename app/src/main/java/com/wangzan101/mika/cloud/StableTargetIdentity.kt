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
    identityOf: (PlanControl) -> StableTargetIdentity?,
): RebindResult {
    if (liveSigningDigest != planned.signingDigest) return RebindResult.Rejected("APP_SIGNING_MISMATCH")
    if (liveDisplayId != planned.displayId || liveWindowId != planned.windowId) return RebindResult.Rejected("STALE_DISPLAY_OR_WINDOW")
    if (liveTaskId != planned.taskId || liveRevisionId != planned.goalRevisionId) return RebindResult.Rejected("STALE_REVISION")
    val matches = liveItems.filter { item ->
        item.clickable && !item.editable && !item.protectedParent && identityOf(item) == planned
    }
    return when (matches.size) {
        1 -> RebindResult.Matched(matches.single())
        0 -> RebindResult.Rejected("TARGET_NOT_FOUND")
        else -> RebindResult.Rejected("AMBIGUOUS_TARGET_REBIND")
    }
}

/** Native-only proof of one observation. Never included in PlanControl.projected().
 * A sibling insertion changes a row's absolute path and refs. Compare the public
 * contents inside the row, not its index or the neighbors in priority-sorted output. */
internal class NativeTapWitness private constructor(
    private val scope: Scope,
    private val items: List<PlanControl>,
    private val roots: Map<String, Root>,
) {
    data class Scope(
        val packageName: String, val signer: String, val versionCode: Long,
        val display: Int, val window: Int, val task: String, val revision: Int,
    )

    data class Root(val path: String, val parentRole: String, val parentResource: String)

    // Hash only if a tap actually races the frame. Never retain native nodes.
    private val identities by lazy { identify(scope, items, roots) }

    fun rebind(ref: String, live: NativeTapWitness): PlanControl? {
        val planned = identities[ref] ?: return null
        if (scope != live.scope || identities.values.count { it == planned } != 1) return null
        val result = rebindUniqueTarget(planned, live.scope.signer, live.scope.display,
            live.scope.window, live.scope.task, live.scope.revision, live.items) { live.identities[it.ref] }
        return (result as? RebindResult.Matched)?.control
    }

    companion object {
        // Length framing prevents values containing ':' or '|' from merging fields.
        private fun seal(parts: List<String>) = planHash(buildString {
            for (part in parts) append(part.length).append(':').append(part)
        }.toByteArray())

        fun capture(scope: Scope, items: List<PlanControl>, rowRoots: Map<String, Root>,
                    complete: Boolean): NativeTapWitness? {
            if (!complete || scope.signer.isBlank() || scope.task.isBlank() || scope.revision <= 0 ||
                scope.versionCode < 0 || rowRoots.isEmpty()) return null
            return NativeTapWitness(scope, items, rowRoots)
        }

        private fun identify(scope: Scope, items: List<PlanControl>, rowRoots: Map<String, Root>): Map<String, StableTargetIdentity> {
            val result = mutableMapOf<String, StableTargetIdentity>()
            val rows = items.groupBy { rowRoots[it.path] }
            for ((root, row) in rows) {
                if (root == null || row.none { it.clickable } ||
                    row.any { it.editable || it.protectedParent }) continue
                val parent = root.path.substringBeforeLast('/', "")
                if (parent.isEmpty()) continue
                val parentHash = seal(listOf(parent, root.parentRole, root.parentResource))
                val rowKey = seal(row.sortedBy { it.path }.flatMap { c ->
                    listOf(c.path.removePrefix(root.path), c.role, c.resource, c.text, c.hint,
                        c.actionLabel, c.surface, c.checked.toString(), c.clickable.toString(), c.scrollable.toString())
                })
                for (c in row) {
                    // A lone repeated action caption is not an item identifier. There
                    // must be a separate visible row label, independent of its index.
                    if (!c.clickable || row.none { it.text.isNotBlank() && it.text != c.text }) continue
                    result[c.ref] = StableTargetIdentity(scope.packageName, scope.signer, scope.versionCode,
                        scope.display, scope.window, scope.task, scope.revision, c.role, 16, c.resource,
                        c.text, rowKey, seal(listOf(c.actionLabel, c.hint, c.surface)), parentHash, c.checked)
                }
            }
            return result
        }
    }
}
