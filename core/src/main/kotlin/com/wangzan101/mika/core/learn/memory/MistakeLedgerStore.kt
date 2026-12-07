package com.wangzan101.mika.core.learn.memory

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

@Serializable
data class MistakeEntry(
    val id: String,
    val scene: String,
    val mistakeOrMiss: String,
    val avoidanceRule: String,
    val hitCount: Int = 1,
    val updatedAt: Long,
    val pinned: Boolean = false,
)

@Serializable
data class MistakeLedgerState(
    val entries: List<MistakeEntry> = emptyList(),
    val updatedAtMs: Long = 0L,
)

interface MistakeLedgerPersistence {
    fun load(): MistakeLedgerState
    fun save(state: MistakeLedgerState)
    fun wipe() {}
}

sealed interface MistakeMutationResult {
    data class Applied(val entry: MistakeEntry?, val evictedIds: List<String> = emptyList()) : MistakeMutationResult
    data class Rejected(val code: String, val detail: String) : MistakeMutationResult
}

/**
 * 跨任务轻量级「AI 错题本」存储引擎：
 * - 硬上限：最多 [maxEntries] 条（默认 15）且渲染总字数 <= [maxTotalChars] 字（默认 400）；
 * - 防污染：所有写入/编辑强制经过 [SensitiveFilter.hitPortrait] 拦截密码、验证码、银行卡、手机号、API Key；
 * - 智能淘汰：超出条数或字数时，按 hitCount 与时间衰变评分淘汰非 [MistakeEntry.pinned] 旧条目；
 * - 软参考语义：注入提示词时显式标注为「历史参考经验（非硬性规则）」，支持自由探索跑通后降权淘汰过时错题。
 */
class MistakeLedgerStore(
    private val persistence: MistakeLedgerPersistence,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ids: () -> String = { java.util.UUID.randomUUID().toString().take(8) },
    val maxEntries: Int = MAX_ENTRIES,
    val maxTotalChars: Int = MAX_TOTAL_CHARS,
) {
    private val lock = Any()
    private val _state = MutableStateFlow(runCatching { persistence.load() }.getOrDefault(MistakeLedgerState()))
    val state: StateFlow<MistakeLedgerState> = _state.asStateFlow()

    fun currentState(): MistakeLedgerState = _state.value

    fun renderEntryLine(entry: MistakeEntry): String =
        "[${entry.scene}] ${entry.mistakeOrMiss} -> ${entry.avoidanceRule}"

    fun totalCharCount(entries: List<MistakeEntry> = _state.value.entries): Int =
        if (entries.isEmpty()) 0 else entries.joinToString("\n", transform = ::renderEntryLine).length

    fun record(
        scene: String,
        mistakeOrMiss: String,
        avoidanceRule: String,
        pinned: Boolean = false,
    ): MistakeMutationResult = synchronized(lock) {
        val cleanScene = normalizeField(scene, MAX_SCENE_CHARS)
        val cleanMistake = normalizeField(mistakeOrMiss, MAX_MISTAKE_CHARS)
        val cleanRule = normalizeField(avoidanceRule, MAX_RULE_CHARS)
        if (cleanScene.isEmpty() || cleanRule.isEmpty()) {
            return MistakeMutationResult.Rejected("empty_field", "场景与避坑规则不能为空")
        }
        val effectiveMistake = cleanMistake.ifEmpty { "操作失误或漏项" }
        val combined = "$cleanScene $effectiveMistake $cleanRule"
        SensitiveFilter.hitPortrait(combined)?.let { hit ->
            return MistakeMutationResult.Rejected("sensitive_blocked", "命中敏感信息($hit)，已拦截不写入错题本")
        }

        val now = clock()
        val working = _state.value.entries.toMutableList()
        val existingIdx = working.indexOfFirst { sameLesson(it, cleanScene, cleanRule) }
        val target: MistakeEntry
        if (existingIdx >= 0) {
            val prev = working[existingIdx]
            target = prev.copy(
                scene = cleanScene,
                mistakeOrMiss = effectiveMistake,
                avoidanceRule = cleanRule,
                hitCount = (prev.hitCount + 1).coerceAtMost(999),
                updatedAt = now,
                pinned = prev.pinned || pinned,
            )
            working[existingIdx] = target
        } else {
            target = MistakeEntry(
                id = ids(),
                scene = cleanScene,
                mistakeOrMiss = effectiveMistake,
                avoidanceRule = cleanRule,
                hitCount = 1,
                updatedAt = now,
                pinned = pinned,
            )
            working += target
        }

        val (pruned, evicted) = enforceBudget(working, now, protectId = target.id)
            ?: return MistakeMutationResult.Rejected("budget_full", "已置顶错题已占满容量上限，请先清理部分条目")
        val next = MistakeLedgerState(pruned, now)
        persistence.save(next)
        _state.value = next
        MistakeMutationResult.Applied(target, evicted)
    }

    fun updateManual(
        id: String,
        scene: String,
        mistakeOrMiss: String,
        avoidanceRule: String,
    ): MistakeMutationResult = synchronized(lock) {
        val cleanScene = normalizeField(scene, MAX_SCENE_CHARS)
        val cleanMistake = normalizeField(mistakeOrMiss, MAX_MISTAKE_CHARS)
        val cleanRule = normalizeField(avoidanceRule, MAX_RULE_CHARS)
        if (cleanScene.isEmpty() || cleanRule.isEmpty()) {
            return MistakeMutationResult.Rejected("empty_field", "场景与避坑规则不能为空")
        }
        val effectiveMistake = cleanMistake.ifEmpty { "操作失误或漏项" }
        SensitiveFilter.hitPortrait("$cleanScene $effectiveMistake $cleanRule")?.let { hit ->
            return MistakeMutationResult.Rejected("sensitive_blocked", "命中敏感信息($hit)，已拦截不保存")
        }

        val now = clock()
        val working = _state.value.entries.toMutableList()
        val idx = working.indexOfFirst { it.id == id }
        if (idx < 0) return MistakeMutationResult.Rejected("not_found", "未找到对应错题条目")
        val updated = working[idx].copy(
            scene = cleanScene,
            mistakeOrMiss = effectiveMistake,
            avoidanceRule = cleanRule,
            updatedAt = now,
            pinned = true,
        )
        working[idx] = updated
        val (pruned, evicted) = enforceBudget(working, now, protectId = updated.id)
            ?: return MistakeMutationResult.Rejected("budget_full", "错题字数超过 $maxTotalChars 字上限，请精简后再保存")
        val next = MistakeLedgerState(pruned, now)
        persistence.save(next)
        _state.value = next
        MistakeMutationResult.Applied(updated, evicted)
    }

    fun delete(id: String): Boolean = synchronized(lock) {
        val prev = _state.value
        val filtered = prev.entries.filterNot { it.id == id }
        if (filtered.size == prev.entries.size) return false
        val next = MistakeLedgerState(filtered, clock())
        persistence.save(next)
        _state.value = next
        true
    }

    fun clearAll() = synchronized(lock) {
        val next = MistakeLedgerState(emptyList(), clock())
        persistence.wipe()
        persistence.save(next)
        _state.value = next
    }

    /** 按关键词/场景相关性召回最相关的至多 [limit] 条（硬上限 3 条），不浪费无关 Token。 */
    fun retrieveRelevant(
        query: String,
        appHints: List<String> = emptyList(),
        limit: Int = MAX_INJECT_COUNT,
    ): List<MistakeEntry> {
        val entries = _state.value.entries
        if (entries.isEmpty()) return emptyList()
        val tokens = tokenize(query + " " + appHints.joinToString(" "))
        if (tokens.isEmpty()) return emptyList()
        val maxItems = limit.coerceIn(1, MAX_INJECT_COUNT)
        val now = clock()
        return entries.mapNotNull { e ->
            val sceneTokens = tokenize(e.scene)
            val mistakeTokens = tokenize(e.mistakeOrMiss)
            val ruleTokens = tokenize(e.avoidanceRule)
            val sceneHits = tokens.count { it in sceneTokens || e.scene.lowercase().contains(it) }
            val bodyHits = tokens.count { it in mistakeTokens || it in ruleTokens }
            val overlap = sceneHits * 3.0 + bodyHits * 1.5
            if (overlap <= 0.0) null
            else {
                val boost = (e.hitCount.coerceAtMost(5) * 0.25) + (if (e.pinned) 0.4 else 0.0) + recencyScore(e.updatedAt, now) * 0.2
                e to (overlap + boost)
            }
        }
            .sortedWith(compareByDescending<Pair<MistakeEntry, Double>> { it.second }.thenByDescending { it.first.updatedAt })
            .take(maxItems)
            .map { it.first }
    }

    /**
     * 当 AI 自由探索成功绕过/跑通了曾被某条错题认为走不通的路径时，降低该旧错题权重并自然淘汰。
     * 手动 [MistakeEntry.pinned] 条目受保护不自动删除，但仍保持原样由用户决定。
     */
    fun demoteOutdated(ids: Collection<String>): Int = synchronized(lock) {
        if (ids.isEmpty()) return 0
        val idSet = ids.toSet()
        val now = clock()
        var affected = 0
        val nextList = mutableListOf<MistakeEntry>()
        for (entry in _state.value.entries) {
            if (entry.id in idSet && !entry.pinned) {
                affected++
                val nextHit = entry.hitCount - 1
                if (nextHit > 0) {
                    nextList += entry.copy(hitCount = nextHit, updatedAt = now)
                }
            } else {
                nextList += entry
            }
        }
        if (affected > 0) {
            val next = MistakeLedgerState(nextList, now)
            persistence.save(next)
            _state.value = next
        }
        affected
    }

    /** 仅渲染错题条目列表正文（供 `<mistakes_reference>` 包装，无重复标题/说明）。 */
    fun renderSoftReferenceLines(entries: List<MistakeEntry>): String {
        if (entries.isEmpty()) return ""
        return entries.joinToString("\n") { e ->
            "- [${e.scene}] 曾遇：${e.mistakeOrMiss}；参考避坑：${e.avoidanceRule}"
        }
    }

    /** 渲染为 System Prompt 软参考片段：明确标注「历史参考经验（非硬性规则）」，鼓励结合实况自由推翻。 */
    fun renderSoftReferencePrompt(entries: List<MistakeEntry>): String {
        if (entries.isEmpty()) return ""
        return buildString {
            appendLine(SOFT_REFERENCE_HEADER)
            appendLine("注意：以下仅为你过去任务中记录的「历史参考经验（非硬性规则）」。请先结合当前实际界面与环境自行核对是否仍然适用；如果界面已改版、条件已变化或你有更好的路线，允许并鼓励你主动推翻旧经验、继续自由探索。")
            appendLine(renderSoftReferenceLines(entries))
        }.trim()
    }

    /** 导出为可读 Markdown 文档视图（`MISTAKES.md`，≤ 15 条 / ≤ 400 字）。 */
    fun renderMarkdownDocument(entries: List<MistakeEntry> = _state.value.entries): String = buildString {
        appendLine("# MISTAKES.md - 跨任务错误与纠偏参考（${entries.size}/$maxEntries 条 · ${totalCharCount(entries)}/$maxTotalChars 字）")
        if (entries.isEmpty()) {
            append("（暂无错题或纠偏记录）")
        } else {
            entries.forEach { e ->
                val tag = if (e.pinned) "[pinned]" else "[hit:${e.hitCount}]"
                appendLine("- $tag [${e.scene}] ${e.mistakeOrMiss} -> ${e.avoidanceRule}")
            }
        }
    }.trim()

    private fun enforceBudget(
        list: MutableList<MistakeEntry>,
        nowMs: Long,
        protectId: String,
    ): Pair<List<MistakeEntry>, List<String>>? {
        val evicted = mutableListOf<String>()
        while (list.size > maxEntries || totalCharCount(list) > maxTotalChars) {
            val victim = list
                .filter { !it.pinned && it.id != protectId }
                .minWithOrNull(compareBy<MistakeEntry> { decayScore(it, nowMs) }.thenBy { it.updatedAt })
                ?: list
                    .filter { !it.pinned }
                    .minWithOrNull(compareBy<MistakeEntry> { decayScore(it, nowMs) }.thenBy { it.updatedAt })
                ?: return null
            list.removeAll { it.id == victim.id }
            evicted += victim.id
        }
        return list.sortedByDescending { it.updatedAt } to evicted
    }

    private fun decayScore(entry: MistakeEntry, nowMs: Long): Double =
        entry.hitCount * 2.0 + recencyScore(entry.updatedAt, nowMs)

    private fun recencyScore(updatedAtMs: Long, nowMs: Long): Double {
        val ageDays = ((nowMs - updatedAtMs).coerceAtLeast(0L)).toDouble() / 86_400_000.0
        return 1.0 / (1.0 + ageDays / 7.0)
    }

    private fun sameLesson(existing: MistakeEntry, scene: String, rule: String): Boolean =
        normalizedKey(existing.scene) == normalizedKey(scene) &&
            (normalizedKey(existing.avoidanceRule) == normalizedKey(rule) ||
                normalizedKey(existing.avoidanceRule) in normalizedKey(rule) ||
                normalizedKey(rule) in normalizedKey(existing.avoidanceRule))

    private fun normalizeField(raw: String, maxChars: Int): String =
        raw.trim().replace(MULTI_SPACE, " ").replace('\n', ' ').take(maxChars).trimEnd('。', '.', '；', ';')

    private fun normalizedKey(s: String): String =
        s.lowercase().replace(PUNCT_AND_SPACE, "")

    private fun tokenize(text: String): Set<String> {
        val lower = text.lowercase()
        val out = LinkedHashSet<String>()
        ASCII_WORD.findAll(lower).forEach { m ->
            if (m.value.length >= 2) out += m.value
        }
        val cjk = CJK_RUN.findAll(lower).map { it.value }.toList()
        for (seg in cjk) {
            if (seg.length == 1) out += seg
            else {
                if (seg.length <= 6) out += seg
                for (i in 0 until seg.length - 1) {
                    out += seg.substring(i, i + 2)
                }
            }
        }
        return out
    }

    companion object {
        const val MAX_ENTRIES = 15
        const val MAX_TOTAL_CHARS = 400
        const val MAX_INJECT_COUNT = 3
        const val MAX_SCENE_CHARS = 24
        const val MAX_MISTAKE_CHARS = 42
        const val MAX_RULE_CHARS = 52
        const val SOFT_REFERENCE_HEADER = "## Historical Lessons (Soft Reference Only — Not Rigid Rules)"

        private val MULTI_SPACE = Regex("[ \\t]+")
        private val PUNCT_AND_SPACE = Regex("[\\s\\p{Punct}，。；：！？、“”‘’（）【】]+")
        private val ASCII_WORD = Regex("[a-z0-9_]{2,}")
        private val CJK_RUN = Regex("[\\u4e00-\\u9fff]+")
    }
}
