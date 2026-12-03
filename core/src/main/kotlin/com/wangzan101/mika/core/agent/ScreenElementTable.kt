package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.model.TokenEstimate
import kotlinx.serialization.json.*

/**
 * A model-facing view only; evidence, recordings and the diff source keep the tool's original result.
 *
 * When [lean] is enabled (production speed mode), applies open-source SeeAct / AndroidWorld-style
 * Accessibility Tree pruning at birth:
 * 1. Strips duplicate verbose `"tree"` DOM payload whenever structured `"elements"` are present;
 * 2. Drops nameless, non-interactive decorative layout nodes while keeping 100% of interactive (`@e`) nodes;
 * 3. Clips excessively long static element labels (>180 chars) to curb token inflation;
 * 4. Packs consecutive homogeneous elements into compact columnar `elementTables`.
 */
internal object ScreenElementTable {
    const val KEY = "elementTables"
    private const val MAX_STATIC_TEXT_CHARS = 180
    private val TEXT_KEYS = listOf("name", "text", "label", "desc", "contentDescription", "hint", "value")
    private val INTERACTIVE_BOOL_KEYS = listOf("clickable", "editable", "scrollable", "focusable", "checkable", "checked", "selected")

    fun hasRows(screen: JsonObject) = screen["elements"] is JsonArray || screen[KEY] is JsonArray

    fun text(result: JsonObject, enabled: Boolean, lean: Boolean = false): String {
        val raw = result.toString()
        if ((!enabled && !lean) || raw.length !in 180..2_000_000 || result["ok"] == JsonPrimitive(false)) return raw
        val nested = result["screen"] as? JsonObject
        val screen = nested ?: result
        if (KEY in screen || ("snapshotId" !in screen && "currentApp" !in screen)) return raw

        // 增量差异帧（full=false / base!=null）同样包含庞大的 XPath treeChanges（常占 70% Token）；
        // lean 模式下直接剥离 treeChanges，完整保留 added/removed/changed 结构化元素与 @e 引用。
        if ("base" in screen || screen["full"] == JsonPrimitive(false)) {
            if (!lean || "treeChanges" !in screen) return raw
            val slimDiff = JsonObject(screen - "treeChanges")
            val packedDiff = (if (nested == null) slimDiff else JsonObject(result + ("screen" to slimDiff))).toString()
            return if (packedDiff.length < raw.length && TokenEstimate.of(packedDiff) < TokenEstimate.of(raw)) packedDiff else raw
        }

        val rawElements = screen["elements"] as? JsonArray ?: return raw

        val prunedElements = if (lean) pruneElements(rawElements) else rawElements
        val baseScreen: Map<String, JsonElement> = if (lean && rawElements.isNotEmpty()) {
            screen - "tree" - "treeChanges"
        } else {
            screen
        }

        val view: JsonObject = if (enabled && prunedElements.size >= 3) {
            val tables = packTables(prunedElements)
            if (tables != null) {
                JsonObject(baseScreen - "elements" + (KEY to JsonArray(tables)))
            } else {
                JsonObject(baseScreen + ("elements" to prunedElements))
            }
        } else if (lean) {
            JsonObject(baseScreen + ("elements" to prunedElements))
        } else {
            return raw
        }

        val packed = (if (nested == null) view else JsonObject(result + ("screen" to view))).toString()
        val threshold = if (lean) 0.99 else 0.94
        return if (packed.length <= raw.length * threshold && TokenEstimate.of(packed) < TokenEstimate.of(raw)) packed else raw
    }

    private fun packTables(elements: JsonArray): List<JsonElement>? {
        // Keep consecutive groups separate: a missing field is different from JSON null.
        val tables = mutableListOf<JsonElement>()
        var start = 0
        while (start < elements.size) {
            val keys = (elements[start] as? JsonObject)?.keys?.toList() ?: return null
            var end = start + 1
            while (end < elements.size && (elements[end] as? JsonObject)?.keys?.toList() == keys) end++
            tables += buildJsonObject {
                put("columns", JsonArray(keys.map(::JsonPrimitive)))
                put("rows", JsonArray((start until end).map { JsonArray(elements[it].jsonObject.values.toList()) }))
            }
            start = end
        }
        return tables
    }

    private fun pruneElements(elements: JsonArray): JsonArray {
        val kept = ArrayList<JsonElement>(elements.size)
        for (item in elements) {
            val obj = item as? JsonObject
            if (obj == null) {
                kept += item
                continue
            }
            val interactive = isInteractive(obj)
            val hasText = TEXT_KEYS.any { k -> (obj[k] as? JsonPrimitive)?.contentOrNull?.isNotBlank() == true }
            // Drop empty nameless non-interactive decorative containers (keeps every clickable/editable/scrollable/named node).
            if (!interactive && !hasText) continue

            val editable = (obj["editable"] as? JsonPrimitive)?.booleanOrNull == true
            if (editable) {
                kept += obj
            } else {
                kept += clipLongTextFields(obj)
            }
        }
        return if (kept.isEmpty()) elements else JsonArray(kept)
    }

    private fun isInteractive(obj: JsonObject): Boolean {
        if (INTERACTIVE_BOOL_KEYS.any { k -> (obj[k] as? JsonPrimitive)?.booleanOrNull == true }) return true
        val actions = obj["actions"]
        if (actions is JsonArray && actions.isNotEmpty()) return true
        return false
    }

    private fun clipLongTextFields(obj: JsonObject): JsonObject {
        var changed = false
        for (k in TEXT_KEYS) {
            val v = (obj[k] as? JsonPrimitive)?.contentOrNull
            if (v != null && v.length > MAX_STATIC_TEXT_CHARS) {
                changed = true
                break
            }
        }
        if (!changed) return obj
        val map = LinkedHashMap<String, JsonElement>(obj.size)
        for ((k, v) in obj) {
            val s = if (k in TEXT_KEYS) (v as? JsonPrimitive)?.contentOrNull else null
            map[k] = if (s != null && s.length > MAX_STATIC_TEXT_CHARS) {
                JsonPrimitive(s.take(MAX_STATIC_TEXT_CHARS) + "…")
            } else v
        }
        return JsonObject(map)
    }
}
