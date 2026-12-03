package com.wangzan101.mika.core.learn.replay

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 离线轨迹蒸馏器（Offline Trajectory Distiller）：
 * 在纯界面操作任务成功后异步对原始轨迹做去噪与参数槽位泛化：
 * 1. 剔除纯观察/无状态推进的冗余步骤（observe / list_elements / wait）；
 * 2. 折叠“试探点击后立刻按返回键回到原页面锚点”的死胡同回溯步对；
 * 3. 折叠对同一输入框的重复输入/覆盖重试，仅保留最终有效输入；
 * 4. 将用户原始指令中出现过的输入实参自动抽离为 `{n}` 参数槽位，提高跨指令技能复用命中率。
 */
object TrajectoryDistiller {

    private val REDUNDANT_TOOLS = setOf("observe", "list_elements", "read_screen", "wait", "diagnose")
    private val BACK_KEYS = setOf("back", "KEYCODE_BACK", "4")
    private val SLOT_PATTERN = Regex("\\{\\d+\\}")
    private val json = Json { ignoreUnknownKeys = true }

    data class DistillResult(
        val route: Route,
        val removedSteps: Int,
        val addedSlots: Int,
    )

    fun distill(route: Route): DistillResult {
        val originalCount = route.steps.size
        if (originalCount == 0) return DistillResult(route, 0, 0)

        // 1. 剔除纯只读废步
        val actionable = route.steps.filterNot { it.tool in REDUNDANT_TOOLS }

        // 2. 折叠「点错进入 -> 立刻按返回键回到相同页面锚点」的死胡同回溯
        val noBacktracks = ArrayList<RouteStep>(actionable.size)
        var i = 0
        while (i < actionable.size) {
            val cur = actionable[i]
            val next = actionable.getOrNull(i + 1)
            if (next != null && isBackKey(next) && samePage(cur.before, next.after)) {
                i += 2
                continue
            }
            noBacktracks += cur
            i++
        }

        // 3. 折叠同一目标输入框的连续覆盖输入（保留最后一次有效输入）
        val deduped = ArrayList<RouteStep>(noBacktracks.size)
        for (step in noBacktracks) {
            val prev = deduped.lastOrNull()
            if (prev != null &&
                prev.tool == step.tool &&
                step.tool.contains("type", ignoreCase = true) &&
                prev.target != null &&
                prev.target == step.target &&
                prev.before.packageName == step.before.packageName
            ) {
                deduped[deduped.lastIndex] = step
            } else {
                deduped += step
            }
        }

        val cleanedSteps = if (deduped.isEmpty()) route.steps else deduped

        // 4. 参数槽位自动泛化：若输入参数文本原样出现在任务模板中且尚未槽位化，抽离为 {slot}
        var template = route.template
        var nextSlot = route.slots + 1
        var addedSlots = 0
        val parameterized = cleanedSteps.map { step ->
            val obj = runCatching { json.parseToJsonElement(step.argsJson) as? JsonObject }.getOrNull() ?: return@map step
            val textVal = (obj["text"] as? JsonPrimitive)?.contentOrNull?.trim()
            if (textVal != null && textVal.length in 2..32 && !SLOT_PATTERN.containsMatchIn(textVal) && textVal in template) {
                val placeholder = "{$nextSlot}"
                template = template.replaceFirst(textVal, placeholder)
                nextSlot++
                addedSlots++
                val updatedArgs = JsonObject(obj + ("text" to JsonPrimitive(placeholder))).toString()
                step.copy(argsJson = updatedArgs)
            } else {
                step
            }
        }

        val distilled = route.copy(
            template = template,
            slots = route.slots + addedSlots,
            steps = parameterized,
        )
        return DistillResult(
            route = distilled,
            removedSteps = (originalCount - parameterized.size).coerceAtLeast(0),
            addedSlots = addedSlots,
        )
    }

    private fun isBackKey(step: RouteStep): Boolean {
        if (!step.tool.contains("key", ignoreCase = true)) return false
        val obj = runCatching { json.parseToJsonElement(step.argsJson) as? JsonObject }.getOrNull() ?: return false
        val key = (obj["key"] as? JsonPrimitive)?.contentOrNull?.trim() ?: return false
        return key.lowercase() in BACK_KEYS || key in BACK_KEYS
    }

    private fun samePage(a: Anchors, b: Anchors): Boolean {
        if (a.packageName != null && b.packageName != null && a.packageName != b.packageName) return false
        if (a.texts.isEmpty() || b.texts.isEmpty()) return false
        val overlap = a.texts.count { it in b.texts }
        return overlap >= minOf(2, a.texts.size, b.texts.size)
    }
}
