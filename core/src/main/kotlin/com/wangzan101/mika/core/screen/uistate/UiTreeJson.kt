package com.wangzan101.mika.core.screen.uistate

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** 给模型看的手机窗口层级;节点只留结构与状态位(role/ref/children/交互态),文字、位置、resourceId 都在 elements 里按 ref 对应,省去重复序列化。 */
object UiTreeJson {
    /** Hard character budget for model-facing compact UI tree JSON. */
    const val MAX_TREE_CHARS = 1_500

    private val WRAPPER_ROLES = setOf(
        "View", "ViewGroup", "FrameLayout", "LinearLayout", "RelativeLayout",
        "ConstraintLayout", "CoordinatorLayout", "ScrollView", "HorizontalScrollView",
        "NestedScrollView", "CardView", "MaterialCardView", "ComposeView",
    )

    fun windows(s: ScreenSnapshot): JsonArray = buildJsonArray {
        for (w in s.windows) add(buildJsonObject {
            put("id", w.id)
            put("type", w.type)
            put("layer", w.layer)
            w.title?.let { put("title", it) }
            w.packageName?.let { put("packageName", it) }
            if (w.active) put("active", true)
            if (w.focused) put("focused", true)
            put("nodes", JsonArray(w.nodes.map(::node)))
        })
    }

    /**
     * Pruned, compact UI tree for model prompts:
     * 1. Drops empty, non-interactive container nodes (no text, no ref, no interactive flags, no kept children).
     * 2. Collapses redundant pass-through layout wrappers.
     * 3. Enforces [maxChars] (default 1500 chars) by progressively trimming deeper/lower-priority branches.
     */
    fun compactWindows(s: ScreenSnapshot, maxChars: Int = MAX_TREE_CHARS, visibleElements: JsonArray? = null): JsonArray {
        val visibleRefs = visibleElements?.mapNotNullTo(HashSet()) { it.jsonObject["ref"]?.jsonPrimitive?.content }
        val prunedWindows = s.windows.mapNotNull { w ->
            val nodes = w.nodes.flatMap { prune(it, visibleRefs) }
            if (nodes.isEmpty() && w.title.isNullOrBlank()) null else w.copy(nodes = nodes)
        }
        if (prunedWindows.isEmpty()) return JsonArray(emptyList())

        fun serialize(ws: List<UiWindowTree>): JsonArray = buildJsonArray {
            for (w in ws) add(buildJsonObject {
                put("id", w.id)
                put("type", w.type)
                w.title?.let { put("title", it) }
                w.packageName?.let { put("packageName", it) }
                if (w.focused) put("focused", true)
                put("nodes", JsonArray(w.nodes.map(::node)))
            })
        }

        val full = serialize(prunedWindows)
        if (full.toString().length <= maxChars) return full

        // Step 1: progressively cap tree depth from 6 down to 1.
        for (maxDepth in listOf(6, 4, 3, 2, 1)) {
            val trimmed = prunedWindows.map { w -> w.copy(nodes = w.nodes.map { trimDepth(it, maxDepth) }) }
            val candidate = serialize(trimmed)
            if (candidate.toString().length <= maxChars) return candidate
        }

        // Step 2: keep highest-priority interactive/referenced nodes up to character budget.
        val flat = mutableListOf<JsonObject>()
        fun collectPriority(n: UiTreeNode) {
            if (isInteractive(n) || n.ref != null) flat += shallow(n)
            n.children.forEach(::collectPriority)
        }
        prunedWindows.forEach { w -> w.nodes.forEach(::collectPriority) }

        val topWin = prunedWindows.first()
        val kept = mutableListOf<JsonObject>()
        val envelope = buildJsonObject {
            put("id", topWin.id)
            put("type", topWin.type)
            topWin.packageName?.let { put("packageName", it) }
            put("truncated", true)
            put("nodes", JsonArray(emptyList()))
        }
        var budget = maxChars - envelope.toString().length - 2
        if (budget < 0) return JsonArray(emptyList())
        for (item in flat) {
            val cost = item.toString().length + if (kept.isEmpty()) 0 else 1
            if (cost > budget) continue
            kept += item
            budget -= cost
        }
        return JsonArray(listOf(JsonObject(envelope + ("nodes" to JsonArray(kept)))))
    }

    internal fun prune(n: UiTreeNode, visibleRefs: Set<String>? = null): List<UiTreeNode> {
        val children = n.children.flatMap { prune(it, visibleRefs) }
        val hasBounds = n.bounds.size == 4 && n.bounds[2] > n.bounds[0] && n.bounds[3] > n.bounds[1]
        val ref = n.ref?.takeIf { visibleRefs == null || it in visibleRefs }
        val interactive = isInteractive(n)
        val semanticRole = n.role.substringAfterLast('.') !in WRAPPER_ROLES
        val semanticText = n.ref == null && semanticRole &&
            (!n.text.isNullOrBlank() || !n.description.isNullOrBlank() || !n.hintText.isNullOrBlank())
        val grouping = children.size > 1 && semanticRole
        if (!hasBounds || (ref == null && !interactive && !semanticText && !grouping)) return children
        return listOf(n.copy(ref = ref, children = children))
    }

    private fun isInteractive(n: UiTreeNode): Boolean =
        n.clickable || n.editable || n.scrollable || n.checkable || n.selected || n.focused || n.wheel

    private fun trimDepth(n: UiTreeNode, remaining: Int): UiTreeNode =
        if (remaining <= 0) n.copy(children = emptyList())
        else n.copy(children = n.children.map { trimDepth(it, remaining - 1) })

    private fun node(n: UiTreeNode): JsonObject = JsonObject(shallow(n) +
        (if (n.children.isEmpty()) emptyMap() else mapOf("children" to JsonArray(n.children.map(::node)))))

    private fun shallow(n: UiTreeNode): JsonObject = buildJsonObject {
        put("role", n.role)
        n.ref?.let { put("ref", it) }
        if (n.clickable) put("clickable", true)
        if (n.editable) put("editable", true)
        if (n.scrollable) put("scrollable", true)
        if (n.checkable) put("checked", n.checked)
        if (n.selected) put("selected", true)
        if (!n.enabled) put("enabled", false)
        if (n.focused) put("focused", true)
        if (n.secret) put("secret", true)
        if (n.wheel) put("wheel", true)
    }

    /** 路径按窗口和子节点序号定位;同一路径的属性变化只发该节点,新增节点发完整子树。 */
    fun changes(before: ScreenSnapshot, current: ScreenSnapshot): JsonObject {
        val old = index(before.windows)
        val now = index(current.windows)
        val updated = buildJsonArray {
            for ((path, n) in now) {
                val previous = old[path]
                if (previous == null && parent(path) in now && parent(path) !in old) continue // 新父节点已经带上完整子树
                if (previous == null || shallow(previous) != shallow(n)) add(buildJsonObject {
                    put("path", path)
                    put("node", if (previous == null) node(n) else shallow(n))
                })
            }
        }
        val gone = old.keys.filterTo(LinkedHashSet()) { it !in now }
        val removed = buildJsonArray { for (path in gone) if (parent(path) !in gone) add(JsonPrimitive(path)) }
        return buildJsonObject {
            put("updated", updated)
            put("removed", removed)
        }
    }

    fun sameWindows(a: ScreenSnapshot, b: ScreenSnapshot): Boolean =
        a.windows.map { listOf(it.id, it.type, it.layer, it.title, it.packageName, it.active, it.focused) } ==
            b.windows.map { listOf(it.id, it.type, it.layer, it.title, it.packageName, it.active, it.focused) }

    private fun index(windows: List<UiWindowTree>): LinkedHashMap<String, UiTreeNode> = LinkedHashMap<String, UiTreeNode>().also { out ->
        fun walk(prefix: String, nodes: List<UiTreeNode>) {
            nodes.forEachIndexed { i, node ->
                val path = "$prefix/$i"
                out[path] = node
                walk(path, node.children)
            }
        }
        windows.forEach { walk("w${it.id}", it.nodes) }
    }

    private fun parent(path: String): String = path.substringBeforeLast('/', "")
}
