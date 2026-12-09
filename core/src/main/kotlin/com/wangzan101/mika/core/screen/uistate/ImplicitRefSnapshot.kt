package com.wangzan101.mika.core.screen.uistate

import com.wangzan101.mika.core.tool.ArgError
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.PAGE_REF_RE
import com.wangzan101.mika.core.tool.ToolContext

/** Structural phone refs only. Visual refs and browser actions still require an explicit snapshot. */
internal suspend fun ToolContext.actionRef(a: Args, located: Boolean = false): Pair<String, String>? {
    val ref = a.str("ref")
    if (surface.id != "phone" || ref == null || a.str("snapshotId") != null) return a.ref(located)
    val id = ref.takeIf(PAGE_REF_RE::matches)?.let { session.implicitRefSnapshot(it) }
        ?: throw ArgError("snapshotId", "Unable to verify the latest screen for this ref. Call phone_query and use the returned ref and snapshotId.")
    return ref to id
}

/** Compare visible page content and window identities, not similarity or a reused resource ID. */
internal fun sameImplicitRefPage(before: ScreenSnapshot, now: ScreenSnapshot): Boolean {
    if (before.packageName == null || before.packageName != now.packageName ||
        before.width != now.width || before.height != now.height ||
        before.width <= 0 || before.height <= 0
    ) return false
    fun usable(s: ScreenSnapshot) = s.hasWindow && !s.protected && !s.changedDuringRead &&
        s.captureError == null && s.unreadableApp == null && s.opened == null && s.web == null &&
        s.windows.any { it.packageName == s.packageName && it.nodes.isNotEmpty() }
    if (!usable(before) || !usable(now)) return false
    // Port refs are disposable; names, geometry, focus, and window ordering/IDs must still match.
    fun UiTreeNode.withoutRef(): UiTreeNode = copy(ref = null, children = children.map { it.withoutRef() })
    fun windows(s: ScreenSnapshot) = s.windows.map { it.copy(nodes = it.nodes.map { node -> node.withoutRef() }) }
    return windows(before) == windows(now) &&
        before.elements.map { it.copy(ref = "") } == now.elements.map { it.copy(ref = "") }
}
