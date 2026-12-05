package com.wangzan101.mika.core.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 折叠掉的步骤的结构化摘要:目标 / 已确认的事实 / 进展 / 下一步。每折一轮就在上一份的基础上更新([next])。
 * 内容全从任务原话、工具结果和模型自己说的话里确定性地取,不另调模型:每次压缩都要重算摘要,
 * 调模型既多一次往返,同样的历史也可能得出不同的摘要,请求前缀就不稳了。
 * 各段都有上限(事实每种 [MAX_FACT_VALUES] 个、进展 [MAX_PROGRESS] 行、更早的结局 [MAX_EARLIER_KINDS] 种,每项截到 [CLIP] 字),
 * 步数再多摘要也不会无限变长。
 */
data class StepSummary(
    val goal: String,
    /** 事实种类 → 值(去重,新的在后)。 */
    val facts: Map<String, List<String>> = emptyMap(),
    val progress: List<String> = emptyList(),
    /** 并成计数的更早步骤:结局 → 步数。 */
    val earlier: Map<String, Int> = emptyMap(),
    /** 模型在折叠段里最后说的打算。 */
    val intent: String? = null,
    /** 折叠段里每步记录的思考/进展笔记(去重,新的在后),防止多步批量任务折叠后遗忘已处理条目。 */
    val notes: List<String> = emptyList(),
    /** 任务进行中用户插话/纠偏给出的硬约束(独立于 notes 保留,不会因后续步骤过多被挤掉)。 */
    val constraints: List<String> = emptyList(),
    /** 折叠段内已交互过且生效的非通用目标（如已领取的活动页/已点的列表项），防止折叠后反复重做。 */
    val visitedTargets: List<String> = emptyList(),
) {
    /** 折进一轮:[line] 是这一步的进展行(以「→ 结局」结尾),[results] 是这一轮成功的工具结果,[said] 是模型这一轮说的话。 */
    fun next(line: String, results: List<JsonObject>, said: String?, steers: List<String> = emptyList()): StepSummary {
        val f = facts.toMutableMap()
        for (r in results) for ((key, kind) in FACT_KEYS) {
            val v = (r[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            f[kind] = ((f[kind].orEmpty() - clip(v)) + clip(v)).takeLast(MAX_FACT_VALUES)
        }
        var p = progress + line
        var e = earlier
        while (p.size > MAX_PROGRESS) {
            val kind = p.first().substringAfterLast("→ ").trim()
            // 超出种类上限的新结局都并进 OTHER,而 OTHER 自己也要占一格:先给它留好位置,不然会多出第 6 种
            val outcome = when {
                kind in e -> kind
                e.size + 1 < MAX_EARLIER_KINDS -> kind
                OTHER in e && e.size < MAX_EARLIER_KINDS -> kind
                else -> OTHER
            }
            e = e + (outcome to (e[outcome] ?: 0) + 1)
            p = p.drop(1)
        }
        val clippedSaid = said?.let(::clip)?.takeIf { it.isNotEmpty() }
        val nextNotes = if (clippedSaid != null) ((notes - clippedSaid) + clippedSaid).takeLast(MAX_NOTES) else notes
        var nextConstraints = constraints
        for (rawSteer in steers) {
            val cleaned = clip(rawSteer.removePrefix(AgentLoop.STEER_MARKER).trim())
            if (cleaned.isNotEmpty()) nextConstraints = ((nextConstraints - cleaned) + cleaned).takeLast(MAX_CONSTRAINTS)
        }
        val visited = extractVisitedTarget(line)
        val nextVisited = if (visited != null) ((visitedTargets - visited) + visited).takeLast(MAX_VISITED) else visitedTargets
        return StepSummary(goal, f, p, e, clippedSaid ?: intent, nextNotes, nextConstraints, nextVisited)
    }

    fun render(header: String): String = buildString {
        appendLine(header)
        appendLine("Only the latest user message is the current task, and the tools are still available; earlier user messages are for reference only.")
        appendLine("Goal: $goal")
        if (constraints.isNotEmpty()) {
            appendLine("User constraints / corrections (always honor):")
            constraints.forEach { appendLine("- $it") }
        }
        appendLine("Confirmed facts:")
        if (facts.isEmpty()) appendLine("- (none yet)")
        FACT_KEYS.values.forEach { kind -> facts[kind]?.let { appendLine("- $kind: ${it.joinToString(", ")}") } }
        if (visitedTargets.isNotEmpty()) {
            appendLine("Already visited / attempted targets (do NOT repeat unless explicitly needed):")
            appendLine("- ${visitedTargets.joinToString(", ")}")
        }
        if (notes.isNotEmpty()) {
            appendLine("Working memory (completed / noted):")
            notes.forEach { appendLine("- $it") }
        }
        appendLine("Progress:")
        if (earlier.isNotEmpty()) appendLine("- ${earlier.values.sum()} earlier steps: " + earlier.entries.joinToString(", ") { "${it.key} ${it.value}" })
        progress.forEach { appendLine("- $it") }
        append("Next: continue from the most recent steps kept below")
        intent?.let { append(" (last stated plan before folding: $it)") }
    }

    internal companion object {
        /** 结果里能当事实记下的短字段 → 事实种类。 */
        val FACT_KEYS = linkedMapOf("currentApp" to "apps visited", "url" to "pages opened", "path" to "files read or written")
        const val MAX_FACT_VALUES = 4
        const val MAX_PROGRESS = 15
        const val MAX_NOTES = 24
        const val MAX_CONSTRAINTS = 8
        const val MAX_VISITED = 40
        const val MAX_EARLIER_KINDS = 5
        const val OTHER = "other"
        const val CLIP = 100
        private val INTERACTIVE_PREFIXES = listOf("phone_tap(", "web_click(", "phone_launch_app(", "phone_run(")
        private val COORD_ONLY = Regex("""\d{1,4}\s*,\s*\d{1,4}""")
        private val GENERIC_NAV_TARGETS = setOf(
            "返回", "左上返回", "左上角返回", "返回箭头", "左上返回箭头", "关闭", "弹窗关闭", "取消",
            "确定", "确认", "跳过", "×", "x", "X", "知道了", "我知道了", "同意", "继续", "下一步",
        )

        internal fun extractVisitedTarget(line: String): String? {
            if (!line.endsWith("→ applied")) return null
            val body = line.removePrefix("Step ").substringAfter(' ', "")
            val prefix = INTERACTIVE_PREFIXES.firstOrNull { body.startsWith(it) } ?: return null
            val afterPrefix = body.removePrefix(prefix)
            val closeIdx = afterPrefix.lastIndexOf(')')
            if (closeIdx <= 0) return null
            val target = afterPrefix.substring(0, closeIdx).trim()
            if (target.isEmpty() || COORD_ONLY.matches(target)) return null
            if (target in GENERIC_NAV_TARGETS || target.lowercase() in GENERIC_NAV_TARGETS) return null
            return target
        }

        fun clip(s: String): String {
            val one = s.replace('\n', ' ').trim()
            return if (one.length <= CLIP) one else one.take(CLIP) + "…"
        }
    }
}
