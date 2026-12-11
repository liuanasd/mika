package com.wangzan101.mika.core.screen.uistate

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

object ScreenJson {
    const val DEFAULT_COMPACT_MAX_ELEMENTS = 45
    const val DEFAULT_COMPACT_MAX_CHARS = 2_400
    private const val COMPACT_NAME_MAX_CHARS = 60
    private val layoutWhitespace = Regex("[\\s\\p{Zs}]+")

    /** observe 的元素数组;center 换成与 tap 坐标相同的 0–999(像素只在端口内部用);bounds 换成 size=[宽,高](同一网格,省两个冗余角坐标);返回数组与被截掉的元素数。 */
    fun elements(s: ScreenSnapshot, maxElements: Int): Pair<JsonArray, Int> {
        val all = s.elements.filter { it.meaningful }
        val arr = buildJsonArray {
            for (e in all.take(maxElements)) add(buildJsonObject {
                put("ref", e.ref)
                put("role", e.role)
                put("name", e.name)
                put("center", buildJsonObject { put("x", normalize(e.centerX, s.width)); put("y", normalize(e.centerY, s.height)) })
                if (e.bounds.size == 4) put("size", JsonArray(listOf(JsonPrimitive(e.bounds[2] - e.bounds[0]), JsonPrimitive(e.bounds[3] - e.bounds[1]))))
                e.resourceId?.let { put("resourceId", it) }
                if (e.hint) put("hint", true)
            })
        }
        return arr to (all.size - arr.size).coerceAtLeast(0)
    }

    /**
     * 手机端精简元素表:
     * 1. 优先保留可交互元素(clickable/editable/scrollable/hint),再补齐有意义的文本节点,并维持原屏顺序;
     * 2. 截断超长文本、去掉非交互纯文本节点的冗余 size/resourceId;
     * 3. 严格控制元素数与总字符预算(默认 <= 45 项且 <= 2400 字符),避免单步工具结果膨胀到 8K-15K 字符。
     */
    fun elementsCompact(
        s: ScreenSnapshot,
        maxElements: Int = DEFAULT_COMPACT_MAX_ELEMENTS,
        maxChars: Int = DEFAULT_COMPACT_MAX_CHARS,
    ): Pair<JsonArray, Int> {
        val indexed = s.elements.withIndex().filter { it.value.meaningful }
        if (indexed.isEmpty() || maxElements <= 0 || maxChars <= 2) return JsonArray(emptyList()) to indexed.size
        val interactive = indexed.filter { (_, e) -> e.clickable || e.editable || e.scrollable || e.hint }
        val passive = indexed.filterNot { (_, e) -> e.clickable || e.editable || e.scrollable || e.hint }
        val safeAnchorIds = if (!s.protected && !s.changedDuringRead && s.captureError == null && s.hasWindow && s.unreadableApp == null) {
            s.modelResourceIds
        } else {
            emptySet()
        }
        fun isContractAnchor(e: UiElement): Boolean = !e.editable && !e.hint && !e.secret && e.resourceId in safeAnchorIds &&
            s.packageName?.let { pkg -> e.resourceId?.startsWith("$pkg:id/") } == true
        val anchors = indexed.filter { (_, e) -> isContractAnchor(e) }
        val prioritized = (anchors + interactive + passive).distinctBy { it.index }.take(maxElements)

        // Interactable elements get the budget first. Restore screen order after selection.
        val selected = ArrayList<Pair<Int, kotlinx.serialization.json.JsonObject>>(prioritized.size)
        var usedChars = 2 // "[]"
        for ((origIdx, e) in prioritized) {
            val isInteractive = e.clickable || e.editable || e.scrollable || e.hint
            val name = layoutWhitespace.replace(e.name, " ").trim().let {
                if (it.length <= COMPACT_NAME_MAX_CHARS) it else it.take(COMPACT_NAME_MAX_CHARS) + "…"
            }
            val obj = buildJsonObject {
                put("ref", e.ref)
                put("role", e.role)
                put("name", name)
                if (isContractAnchor(e)) e.resourceId?.let { put("resourceId", it) }
                if (e.semanticNavigation && s.trustedSettingsFrame != null) put("navigation", "system_information_page")
                put("center", buildJsonObject { put("x", normalize(e.centerX, s.width)); put("y", normalize(e.centerY, s.height)) })
                if (isInteractive && e.bounds.size == 4) {
                    put("size", JsonArray(listOf(JsonPrimitive(e.bounds[2] - e.bounds[0]), JsonPrimitive(e.bounds[3] - e.bounds[1]))))
                }
                if (name.isEmpty()) {
                    if (e.editable) put("editable", true)
                    if (e.scrollable) put("scrollable", true)
                    if (e.clickable) put("clickable", true)
                }
                if (e.hint) put("hint", true)
            }
            val addLen = obj.toString().length + if (selected.isEmpty()) 0 else 1
            if (usedChars + addLen > maxChars) continue
            selected += origIdx to obj
            usedChars += addLen
        }
        val ordered = selected.sortedBy { it.first }.map { it.second }
        return JsonArray(ordered) to (indexed.size - ordered.size).coerceAtLeast(0)
    }
}
