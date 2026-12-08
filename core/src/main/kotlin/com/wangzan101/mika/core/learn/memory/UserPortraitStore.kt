package com.wangzan101.mika.core.learn.memory

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlin.math.abs

@Serializable
enum class PortraitCategory(val displayName: String, val wire: String) {
    BasicPreference("基础偏好", "basic_preference"),
    AppsAndHabits("常用 App 与习惯", "apps_and_habits"),
    InteractionStyle("交互风格", "interaction_style"),
    OperationTaboos("操作禁忌", "operation_taboos");

    companion object {
        fun fromWireOrNull(raw: String?): PortraitCategory? {
            val k = raw?.trim()?.lowercase() ?: return null
            return entries.firstOrNull {
                it.wire == k || it.name.equals(k, ignoreCase = true) || it.displayName == raw.trim()
            }
        }
    }
}

@Serializable
data class PortraitEntry(
    val id: String,
    val category: PortraitCategory,
    val content: String,
    val confirmCount: Int = 1,
    val createdAtMs: Long,
    val lastConfirmedAtMs: Long,
    val pinned: Boolean = false,
    val explicitInstruction: Boolean = false,
    val inCandidateBuffer: Boolean = false,
) {
    val isCore: Boolean get() = !inCandidateBuffer && (pinned || explicitInstruction || confirmCount >= 2)
    val isCandidate: Boolean get() = inCandidateBuffer && !pinned && !explicitInstruction
}

@Serializable
data class PortraitSnapshot(
    val snapshotId: String,
    val createdAtMs: Long,
    val entries: List<PortraitEntry>,
)

@Serializable
data class PortraitState(
    val entries: List<PortraitEntry> = emptyList(),
    val snapshots: List<PortraitSnapshot> = emptyList(),
    val updatedAtMs: Long = 0L,
) {
    val coreEntries: List<PortraitEntry>
        get() = entries.filter { it.isCore }
            .sortedWith(compareBy<PortraitEntry>({ it.category.ordinal }, { !it.pinned }, { -it.confirmCount }, { it.createdAtMs }))

    val candidates: List<PortraitEntry>
        get() = entries.filter { it.isCandidate }
            .sortedByDescending { it.lastConfirmedAtMs }
}

interface PortraitPersistence {
    fun load(): PortraitState
    fun save(state: PortraitState)
    fun wipe() {}
}

@Serializable
sealed interface PortraitOp {
    @Serializable
    data class Add(
        val category: PortraitCategory,
        val content: String,
        val explicit: Boolean = false,
        val highConfidence: Boolean = false,
    ) : PortraitOp

    @Serializable
    data class Update(
        val targetId: String,
        val category: PortraitCategory? = null,
        val content: String,
    ) : PortraitOp

    @Serializable
    data class Delete(val targetId: String) : PortraitOp

    @Serializable
    data object Noop : PortraitOp
}

sealed interface PortraitMutationResult {
    data class Applied(val entry: PortraitEntry?, val promoted: Boolean = false, val evictedIds: List<String> = emptyList()) : PortraitMutationResult
    data class Rejected(val code: String, val detail: String) : PortraitMutationResult
}

data class PortraitBatchSummary(
    val addedCore: Int = 0,
    val addedCandidate: Int = 0,
    val promoted: Int = 0,
    val updated: Int = 0,
    val deleted: Int = 0,
    val rejectedSensitive: Int = 0,
    val rejectedPinned: Int = 0,
    val evicted: Int = 0,
    val noop: Int = 0,
)

/**
 * 防幻觉端侧精简用户肖像引擎：
 * - 固定 4 栏（基础偏好 / 常用 App 与习惯 / 交互风格 / 操作禁忌）；
 * - 候选缓冲区（confirmCount = 1）：偶发行为不直写人设，二次确认（confirmCount >= 2）或显式指令/手动置顶才进核心肖像；
 * - 严格 ≤ 500 字符硬上限（先自动去重精简，超限时按衰减分优先淘汰最久未确认的非 pinned 条目，pinned 绝对受保护）；
 * - 支持最近 5 份快照一键回滚、敏感信息入库前双重硬拦截、静态无时间戳序列化（最大化 Prompt Cache 命中率）。
 */
class UserPortraitStore(
    private val persistence: PortraitPersistence,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ids: () -> String = { java.util.UUID.randomUUID().toString().take(8) },
    val maxCoreChars: Int = MAX_CORE_CHARS,
    private val maxCandidates: Int = MAX_CANDIDATES,
    private val maxSnapshots: Int = MAX_SNAPSHOTS,
) {
    private val lock = Any()
    private val _state = MutableStateFlow(runCatching { persistence.load() }.getOrDefault(PortraitState()))
    val state: StateFlow<PortraitState> = _state.asStateFlow()

    fun currentState(): PortraitState = _state.value

    /**
     * 序列化用于注入 System Prompt 固定位置的核心肖像正文（无动态时间戳，保证 Prompt Cache 前缀稳定）。
     */
    fun renderCorePortrait(entries: List<PortraitEntry> = _state.value.coreEntries): String {
        val grouped = PortraitCategory.entries.mapNotNull { cat ->
            val items = entries
                .filter { it.isCore && it.category == cat }
                .sortedWith(compareBy<PortraitEntry>({ !it.pinned }, { -it.confirmCount }, { it.createdAtMs }))
            if (items.isEmpty()) null else "[${cat.displayName}] ${items.joinToString("；") { it.content }}"
        }
        return grouped.joinToString("\n")
    }

    fun coreCharCount(): Int = renderCorePortrait().length

    /** 导出为精简 Markdown 文档视图（`USER_PORTRAIT.md`，无动态时间戳）。 */
    fun renderMarkdownDocument(entries: List<PortraitEntry> = _state.value.coreEntries): String {
        val body = renderCorePortrait(entries)
        return buildString {
            appendLine("# USER_PORTRAIT.md - 用户长期偏好与习惯（≤ $maxCoreChars 字）")
            if (body.isBlank()) append("（暂无核心用户肖像）") else append(body)
        }.trim()
    }

    fun addManual(category: PortraitCategory, rawContent: String, pinned: Boolean = true): PortraitMutationResult = synchronized(lock) {
        val clean = normalizeEntryContent(rawContent)
        val validationError = validateContent(clean)
        if (validationError != null) return validationError

        val now = clock()
        val prev = _state.value
        val existingExact = prev.entries.firstOrNull {
            it.category == category && normalizedKey(it.content) == normalizedKey(clean)
        }
        val nextList = prev.entries.toMutableList()
        val entry: PortraitEntry
        if (existingExact != null) {
            entry = existingExact.copy(
                content = clean,
                confirmCount = maxOf(existingExact.confirmCount + 1, 2),
                lastConfirmedAtMs = now,
                pinned = pinned,
                explicitInstruction = true,
                inCandidateBuffer = false,
            )
            nextList[nextList.indexOfFirst { it.id == existingExact.id }] = entry
        } else {
            entry = PortraitEntry(
                id = ids(),
                category = category,
                content = clean,
                confirmCount = 2,
                createdAtMs = now,
                lastConfirmedAtMs = now,
                pinned = pinned,
                explicitInstruction = true,
                inCandidateBuffer = false,
            )
            nextList += entry
        }

        val (compacted, evictedIds) = enforceLimits(nextList, now, protectPinned = true)
        if (compacted == null) {
            return PortraitMutationResult.Rejected("portrait_full", "已置顶核心肖像已满 $maxCoreChars 字，请先精简或取消置顶部分条目。")
        }
        saveWithSnapshot(prev, compacted, now)
        PortraitMutationResult.Applied(entry, promoted = existingExact?.isCandidate == true, evictedIds = evictedIds)
    }

    fun editManual(id: String, category: PortraitCategory, rawContent: String, pinned: Boolean? = null): PortraitMutationResult = synchronized(lock) {
        val clean = normalizeEntryContent(rawContent)
        val validationError = validateContent(clean)
        if (validationError != null) return validationError

        val now = clock()
        val prev = _state.value
        val idx = prev.entries.indexOfFirst { it.id == id }
        if (idx < 0) return PortraitMutationResult.Rejected("not_found", "未找到对应条目")
        val target = prev.entries[idx]
        val updated = target.copy(
            category = category,
            content = clean,
            confirmCount = maxOf(target.confirmCount, 2),
            lastConfirmedAtMs = now,
            pinned = pinned ?: target.pinned,
            explicitInstruction = true,
            inCandidateBuffer = false,
        )
        val nextList = prev.entries.toMutableList().apply { set(idx, updated) }
        val (compacted, evictedIds) = enforceLimits(nextList, now, protectPinned = true)
        if (compacted == null) {
            return PortraitMutationResult.Rejected("portrait_full", "已置顶核心肖像超出 $maxCoreChars 字上限，请精简后再保存。")
        }
        saveWithSnapshot(prev, compacted, now)
        PortraitMutationResult.Applied(updated, promoted = target.isCandidate, evictedIds = evictedIds)
    }

    fun promoteCandidate(id: String, pinned: Boolean = true): PortraitMutationResult = synchronized(lock) {
        val now = clock()
        val prev = _state.value
        val idx = prev.entries.indexOfFirst { it.id == id }
        if (idx < 0) return PortraitMutationResult.Rejected("not_found", "未找到候选条目")
        val target = prev.entries[idx]
        val promoted = target.copy(
            confirmCount = maxOf(target.confirmCount + 1, 2),
            lastConfirmedAtMs = now,
            pinned = pinned,
            explicitInstruction = true,
            inCandidateBuffer = false,
        )
        val nextList = prev.entries.toMutableList().apply { set(idx, promoted) }
        val (compacted, evictedIds) = enforceLimits(nextList, now, protectPinned = true)
        if (compacted == null) {
            return PortraitMutationResult.Rejected("portrait_full", "核心肖像已满 $maxCoreChars 字，无法晋升。")
        }
        saveWithSnapshot(prev, compacted, now)
        PortraitMutationResult.Applied(promoted, promoted = true, evictedIds = evictedIds)
    }

    fun setPinned(id: String, pinned: Boolean): PortraitMutationResult = synchronized(lock) {
        val prev = _state.value
        val idx = prev.entries.indexOfFirst { it.id == id }
        if (idx < 0) return PortraitMutationResult.Rejected("not_found", "未找到对应条目")
        val target = prev.entries[idx]
        val nextEntry = target.copy(pinned = pinned, inCandidateBuffer = false)
        val nextList = prev.entries.toMutableList().apply { set(idx, nextEntry) }
        saveWithSnapshot(prev, nextList, clock())
        PortraitMutationResult.Applied(nextEntry)
    }

    fun deleteEntry(id: String): PortraitMutationResult = synchronized(lock) {
        val prev = _state.value
        val existing = prev.entries.firstOrNull { it.id == id }
            ?: return PortraitMutationResult.Rejected("not_found", "条目不存在")
        val now = clock()
        val next = prev.entries.filterNot { it.id == id }
        saveWithSnapshot(prev, next, now)
        PortraitMutationResult.Applied(existing)
    }

    fun applyBackgroundOps(ops: List<PortraitOp>): PortraitBatchSummary = synchronized(lock) {
        if (ops.isEmpty()) return PortraitBatchSummary()
        val prev = _state.value
        val working = prev.entries.toMutableList()
        val now = clock()

        var addedCore = 0
        var addedCandidate = 0
        var promoted = 0
        var updated = 0
        var deleted = 0
        var rejectedSensitive = 0
        var rejectedPinned = 0
        var totalEvicted = 0
        var noop = 0
        var mutated = false

        for (op in ops) {
            when (op) {
                PortraitOp.Noop -> noop++
                is PortraitOp.Delete -> {
                    val idx = working.indexOfFirst { it.id == op.targetId }
                    if (idx >= 0) {
                        if (working[idx].pinned) {
                            rejectedPinned++
                        } else {
                            working.removeAt(idx)
                            deleted++
                            mutated = true
                        }
                    }
                }
                is PortraitOp.Update -> {
                    val idx = working.indexOfFirst { it.id == op.targetId }
                    if (idx < 0) continue
                    val target = working[idx]
                    if (target.pinned) {
                        rejectedPinned++
                        continue
                    }
                    val clean = normalizeEntryContent(op.content)
                    if (validateContent(clean) != null) {
                        rejectedSensitive++
                        continue
                    }
                    val candidate = target.copy(
                        category = op.category ?: target.category,
                        content = clean,
                        confirmCount = target.confirmCount + 1,
                        lastConfirmedAtMs = now,
                        inCandidateBuffer = target.inCandidateBuffer && !target.explicitInstruction && (target.confirmCount + 1) < 2,
                    )
                    val trial = working.toMutableList().apply { set(idx, candidate) }
                    val (compacted, evictedIds) = enforceLimits(trial, now, protectPinned = true)
                    if (compacted != null) {
                        working.clear()
                        working.addAll(compacted)
                        updated++
                        totalEvicted += evictedIds.size
                        mutated = true
                    }
                }
                is PortraitOp.Add -> {
                    val clean = normalizeEntryContent(op.content)
                    if (validateContent(clean) != null) {
                        rejectedSensitive++
                        continue
                    }
                    // 检查同语义或高度重合条目：核心区刷新计数，候选区晋升入核心
                    val matchIdx = working.indexOfFirst { existing ->
                        existing.category == op.category && isSemanticDuplicate(existing.content, clean)
                    }
                    if (matchIdx >= 0) {
                        val existing = working[matchIdx]
                        if (existing.pinned) {
                            // 后台严禁覆写 pinned 条目文本；仅当显式不改文本时跳过
                            rejectedPinned++
                            continue
                        }
                        val nextCount = existing.confirmCount + 1
                        val wasCandidate = existing.isCandidate
                        val nextContent = if (op.explicit && clean.length <= existing.content.length) clean else existing.content
                        val nextEntry = existing.copy(
                            content = nextContent,
                            confirmCount = nextCount,
                            lastConfirmedAtMs = now,
                            explicitInstruction = existing.explicitInstruction || op.explicit,
                            inCandidateBuffer = false,
                        )
                        val trial = working.toMutableList().apply { set(matchIdx, nextEntry) }
                        val (compacted, evictedIds) = enforceLimits(trial, now, protectPinned = true)
                        if (compacted != null) {
                            working.clear()
                            working.addAll(compacted)
                            if (wasCandidate) promoted++ else updated++
                            totalEvicted += evictedIds.size
                            mutated = true
                        }
                    } else if (op.explicit || op.highConfidence) {
                        val fresh = PortraitEntry(
                            id = ids(),
                            category = op.category,
                            content = clean,
                            confirmCount = 2,
                            createdAtMs = now,
                            lastConfirmedAtMs = now,
                            pinned = false,
                            explicitInstruction = op.explicit,
                            inCandidateBuffer = false,
                        )
                        val trial = (working + fresh).toMutableList()
                        val (compacted, evictedIds) = enforceLimits(trial, now, protectPinned = true)
                        if (compacted != null) {
                            working.clear()
                            working.addAll(compacted)
                            addedCore++
                            totalEvicted += evictedIds.size
                            mutated = true
                        } else {
                            rejectedPinned++
                        }
                    } else {
                        val freshCandidate = PortraitEntry(
                            id = ids(),
                            category = op.category,
                            content = clean,
                            confirmCount = 1,
                            createdAtMs = now,
                            lastConfirmedAtMs = now,
                            pinned = false,
                            explicitInstruction = false,
                            inCandidateBuffer = true,
                        )
                        working += freshCandidate
                        pruneCandidateOverflow(working, now)
                        addedCandidate++
                        mutated = true
                    }
                }
            }
        }

        if (mutated) {
            saveWithSnapshot(prev, working, now)
        }
        PortraitBatchSummary(
            addedCore = addedCore,
            addedCandidate = addedCandidate,
            promoted = promoted,
            updated = updated,
            deleted = deleted,
            rejectedSensitive = rejectedSensitive,
            rejectedPinned = rejectedPinned,
            evicted = totalEvicted,
            noop = noop,
        )
    }

    /** 一键回滚到上一份历史快照（最多保留最近 5 份）。 */
    fun rollback(): PortraitMutationResult = synchronized(lock) {
        val prev = _state.value
        val latest = prev.snapshots.lastOrNull()
            ?: return PortraitMutationResult.Rejected("no_snapshot", "暂无可回滚的历史快照")
        val now = clock()
        val next = PortraitState(
            entries = latest.entries,
            snapshots = prev.snapshots.dropLast(1),
            updatedAtMs = now,
        )
        persistence.save(next)
        _state.value = next
        PortraitMutationResult.Applied(null)
    }

    /** 一键清空肖像与候选缓冲（同时保留最后一次清空前快照以防误触，或彻底 wipe）。 */
    fun clearAll(keepRollbackSnapshot: Boolean = false) = synchronized(lock) {
        val prev = _state.value
        val now = clock()
        val nextSnapshots = if (keepRollbackSnapshot && prev.entries.isNotEmpty()) {
            (prev.snapshots + PortraitSnapshot(ids(), now, prev.entries)).takeLast(maxSnapshots)
        } else {
            emptyList()
        }
        val next = PortraitState(entries = emptyList(), snapshots = nextSnapshots, updatedAtMs = now)
        if (!keepRollbackSnapshot) persistence.wipe()
        persistence.save(next)
        _state.value = next
    }

    private fun saveWithSnapshot(prev: PortraitState, nextEntries: List<PortraitEntry>, now: Long) {
        val nextSnapshots = if (prev.entries == nextEntries) {
            prev.snapshots
        } else {
            (prev.snapshots + PortraitSnapshot(ids(), now, prev.entries)).takeLast(maxSnapshots)
        }
        val next = PortraitState(entries = nextEntries, snapshots = nextSnapshots, updatedAtMs = now)
        persistence.save(next)
        _state.value = next
    }

    private fun validateContent(clean: String): PortraitMutationResult.Rejected? {
        if (clean.isBlank()) return PortraitMutationResult.Rejected("blank", "内容不能为空")
        if ('\n' in clean || '\r' in clean) return PortraitMutationResult.Rejected("multiline", "单条肖像请保持为简洁单句")
        if (clean.length > MAX_SINGLE_ENTRY_CHARS) {
            return PortraitMutationResult.Rejected("too_long", "单条内容最多 $MAX_SINGLE_ENTRY_CHARS 字")
        }
        val sensitive = SensitiveFilter.hitPortrait(clean)
        if (sensitive != null) {
            return PortraitMutationResult.Rejected("sensitive", "检测到敏感隐私信息（$sensitive），已拦截写入")
        }
        return null
    }

    /**
     * 当核心肖像序列化总长度超过 [maxCoreChars]（500 字）时：
     * 1) 先合并精简同类别内可压缩冗余标点与包含子句（不改 pinned 条目正文）；
     * 2) 仍超限时按衰变权重分 `confirmCount / (1 + 0.15 * ageDays) + explicitBonus` 淘汰得分最低的非 pinned 条目。
     */
    private fun enforceLimits(
        list: MutableList<PortraitEntry>,
        nowMs: Long,
        protectPinned: Boolean,
    ): Pair<MutableList<PortraitEntry>?, List<String>> {
        pruneCandidateOverflow(list, nowMs)
        val evicted = mutableListOf<String>()
        if (renderCorePortrait(list).length <= maxCoreChars) {
            return list to evicted
        }

        // Phase 1: 自动精简/吸收同类别非 pinned 子集冗余条目
        val working = list.toMutableList()
        for (cat in PortraitCategory.entries) {
            val coreInCat = working.filter { it.isCore && it.category == cat }
            for (i in coreInCat.indices) {
                val a = coreInCat[i]
                if (a.pinned) continue
                val shorterOrPinnedCover = coreInCat.firstOrNull { b ->
                    b.id != a.id && normalizedKey(b.content).contains(normalizedKey(a.content))
                }
                if (shorterOrPinnedCover != null) {
                    working.removeAll { it.id == a.id }
                    evicted += a.id
                }
            }
        }
        if (renderCorePortrait(working).length <= maxCoreChars) {
            return working to evicted
        }

        // Phase 2: 压缩非 pinned 条目的超长冗词（去除多余修饰头，如“用户平时喜欢” -> 保留核心事实）
        for (i in working.indices) {
            val e = working[i]
            if (!e.isCore || e.pinned) continue
            val compressed = compactPhrase(e.content)
            if (compressed.isNotBlank() && compressed.length < e.content.length) {
                working[i] = e.copy(content = compressed)
            }
        }
        if (renderCorePortrait(working).length <= maxCoreChars) {
            return working to evicted
        }

        // Phase 3: 按时间衰变与确认频次淘汰最久未确认且权重最低的非 pinned 条目
        while (renderCorePortrait(working).length > maxCoreChars) {
            val candidateToDrop = working
                .filter { it.isCore && (!protectPinned || !it.pinned) }
                .minWithOrNull(
                    compareBy<PortraitEntry> { decayScore(it, nowMs) }
                        .thenBy { it.lastConfirmedAtMs }
                        .thenBy { it.createdAtMs },
                ) ?: return null to emptyList()
            working.removeAll { it.id == candidateToDrop.id }
            evicted += candidateToDrop.id
        }
        return working to evicted
    }

    private fun decayScore(entry: PortraitEntry, nowMs: Long): Double {
        val ageDays = ((nowMs - entry.lastConfirmedAtMs).coerceAtLeast(0L)).toDouble() / 86_400_000.0
        val base = entry.confirmCount.toDouble() / (1.0 + 0.20 * ageDays)
        val explicitBonus = if (entry.explicitInstruction) 1.5 else 0.0
        return base + explicitBonus
    }

    private fun pruneCandidateOverflow(list: MutableList<PortraitEntry>, nowMs: Long = clock()) {
        val ttlCutoff = nowMs - CANDIDATE_TTL_MS
        list.removeAll { it.isCandidate && it.lastConfirmedAtMs in 1 until ttlCutoff }
        val candidates = list.filter { it.isCandidate }
        if (candidates.size <= maxCandidates) return
        val toDrop = candidates
            .sortedWith(compareBy<PortraitEntry> { it.confirmCount }.thenBy { it.lastConfirmedAtMs })
            .take(candidates.size - maxCandidates)
            .map { it.id }
            .toSet()
        list.removeAll { it.id in toDrop }
    }

    private fun normalizeEntryContent(raw: String): String =
        raw.trim()
            .replace(MULTI_SPACE, " ")
            .trimEnd('。', '.', '；', ';')

    private fun compactPhrase(s: String): String =
        s.removePrefix("用户平时").removePrefix("用户通常").removePrefix("用户喜欢使用").removePrefix("用户").trim()

    private fun normalizedKey(s: String): String =
        s.lowercase().replace(PUNCT_AND_SPACE, "")

    private fun isSemanticDuplicate(a: String, b: String): Boolean {
        val ka = normalizedKey(a)
        val kb = normalizedKey(b)
        if (ka.isEmpty() || kb.isEmpty()) return false
        if (ka == kb || ka in kb || kb in ka) return abs(ka.length - kb.length) <= maxOf(4, minOf(ka.length, kb.length) / 2)
        val biA = bigrams(ka)
        val biB = bigrams(kb)
        if (biA.isEmpty() || biB.isEmpty()) return false
        val inter = biA.count { it in biB }
        val union = biA.size + biB.size - inter
        return union > 0 && inter.toDouble() / union >= 0.52
    }

    private fun bigrams(s: String): Set<String> {
        if (s.length < 2) return setOf(s)
        val out = HashSet<String>(s.length)
        for (i in 0 until s.length - 1) out += s.substring(i, i + 2)
        return out
    }

    companion object {
        const val MAX_CORE_CHARS = 500
        const val MAX_CANDIDATES = 40
        const val MAX_SNAPSHOTS = 5
        const val MAX_SINGLE_ENTRY_CHARS = 120
        const val CANDIDATE_TTL_MS = 30L * 86_400_000L
        private val MULTI_SPACE = Regex("[ \\t]+")
        private val PUNCT_AND_SPACE = Regex("[\\s\\p{Punct}，。；：！？、“”‘’（）【】]+")
    }
}
