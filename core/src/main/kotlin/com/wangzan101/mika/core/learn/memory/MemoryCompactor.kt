package com.wangzan101.mika.core.learn.memory

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max

data class MemoryCompactionReport(
    val beforeCount: Int,
    val afterCount: Int,
    val mergedDuplicates: Int,
    val prunedStale: Int,
) {
    val changed: Boolean get() = mergedDuplicates > 0 || prunedStale > 0 || afterCount < beforeCount
}

/**
 * 长期记忆去重与价值衰减压缩器（Mem0 + Letta 风格）：
 * 1. 对同类 active 条目按 bigram Jaccard + 包含度（兼顾数字/专名一致防误并）合并近重复记忆，累加 useCount 并保留最新/置顶属性；
 * 2. 超出容量上限时优先保留 `pinned`、`pending` 与高复用/近期记忆（时间指数衰减），避免 `memory_full` 阻断写入。
 */
object MemoryCompactor {
    private val SPACE_RE = Regex("\\s+")
    private val PUNCT_RE = Regex("[，。！？、；：\"'“”‘’（）()\\[\\]【】,.!?;:·\\-_~]+")
    private val NUMBER_RE = Regex("\\d+")
    private const val DAY_MS = 86_400_000.0
    private const val DECAY_HALF_LIFE_DAYS = 45.0

    fun normalize(text: String): String =
        PUNCT_RE.replace(SPACE_RE.replace(text.trim().lowercase(), " "), "")

    private fun numbersOf(text: String): List<String> =
        NUMBER_RE.findAll(text).map { it.value }.toList()

    private fun bigrams(normalized: String): Set<String> {
        if (normalized.isEmpty()) return emptySet()
        if (normalized.length == 1) return setOf(normalized)
        val out = LinkedHashSet<String>(normalized.length)
        for (i in 0 until normalized.length - 1) {
            out += normalized.substring(i, i + 2)
        }
        return out
    }

    fun similarity(a: String, b: String): Double {
        val na = normalize(a)
        val nb = normalize(b)
        if (na.isEmpty() || nb.isEmpty()) return 0.0
        if (na == nb) return 1.0
        val ba = bigrams(na)
        val bb = bigrams(nb)
        val inter = ba.count { it in bb }
        if (inter == 0) return 0.0
        val union = ba.size + bb.size - inter
        val jaccard = inter.toDouble() / union.coerceAtLeast(1)
        val minSize = minOf(ba.size, bb.size).coerceAtLeast(1)
        val containment = inter.toDouble() / minSize
        return max(jaccard, containment * 0.92)
    }

    fun findDuplicate(
        items: List<MemoryItem>,
        kind: MemoryKind,
        content: String,
        threshold: Double = 0.72,
    ): MemoryItem? {
        val targetNorm = normalize(content)
        if (targetNorm.length < 4) {
            return items.firstOrNull {
                it.kind == kind && it.status == MemoryStatus.active && normalize(it.content) == targetNorm
            }
        }
        val targetNums = numbersOf(content)
        var best: MemoryItem? = null
        var bestScore = 0.0
        for (item in items) {
            if (item.kind != kind || item.status != MemoryStatus.active) continue
            if (numbersOf(item.content) != targetNums) continue
            val score = similarity(item.content, content)
            if (score >= threshold && score > bestScore) {
                best = item
                bestScore = score
            }
        }
        return best
    }

    fun retentionScore(item: MemoryItem, nowMs: Long): Double {
        if (item.pinned) return Double.POSITIVE_INFINITY
        val refMs = item.lastUsedAt ?: item.updatedAt
        val ageDays = ((nowMs - refMs).coerceAtLeast(0L)).toDouble() / DAY_MS
        val usageWeight = 1.0 + ln(1.0 + item.useCount.coerceAtLeast(0).toDouble())
        val decay = exp(-ageDays / DECAY_HALF_LIFE_DAYS)
        return usageWeight * decay
    }

    fun compact(
        items: List<MemoryItem>,
        nowMs: Long,
        targetMax: Int = 180,
        dedupThreshold: Double = 0.72,
    ): Pair<List<MemoryItem>, MemoryCompactionReport> {
        if (items.isEmpty()) {
            return emptyList<MemoryItem>() to MemoryCompactionReport(0, 0, 0, 0)
        }
        val beforeCount = items.size
        val deduped = ArrayList<MemoryItem>(items.size)
        var mergedCount = 0

        for (item in items) {
            if (item.status != MemoryStatus.active) {
                deduped += item
                continue
            }
            val matchIdx = findMergeCandidateIndex(deduped, item, dedupThreshold)
            if (matchIdx < 0) {
                deduped += item
            } else {
                deduped[matchIdx] = mergeItems(deduped[matchIdx], item)
                mergedCount++
            }
        }

        var prunedCount = 0
        val finalList = if (targetMax > 0 && deduped.size > targetMax) {
            val protected = deduped.filter { it.pinned || it.status == MemoryStatus.pending }
            val unpinnedActive = deduped.filter { !it.pinned && it.status == MemoryStatus.active }
            val keepSlots = (targetMax - protected.size).coerceAtLeast(0)
            if (unpinnedActive.size > keepSlots) {
                val keptIds = unpinnedActive
                    .sortedByDescending { retentionScore(it, nowMs) }
                    .take(keepSlots)
                    .mapTo(HashSet()) { it.id }
                prunedCount = unpinnedActive.size - keptIds.size
                deduped.filter { it.pinned || it.status == MemoryStatus.pending || it.id in keptIds }
            } else {
                deduped
            }
        } else {
            deduped
        }

        return finalList to MemoryCompactionReport(
            beforeCount = beforeCount,
            afterCount = finalList.size,
            mergedDuplicates = mergedCount,
            prunedStale = prunedCount,
        )
    }

    private fun findMergeCandidateIndex(
        existing: List<MemoryItem>,
        candidate: MemoryItem,
        threshold: Double,
    ): Int {
        val norm = normalize(candidate.content)
        val candNums = numbersOf(candidate.content)
        for (i in existing.indices) {
            val e = existing[i]
            if (e.kind != candidate.kind || e.status != MemoryStatus.active) continue
            if (norm == normalize(e.content)) return i
            if (norm.length >= 4 && normalize(e.content).length >= 4 && numbersOf(e.content) == candNums) {
                if (similarity(e.content, candidate.content) >= threshold) return i
            }
        }
        return -1
    }

    private fun mergeItems(a: MemoryItem, b: MemoryItem): MemoryItem {
        val preferB = when {
            b.pinned != a.pinned -> b.pinned
            b.content.length != a.content.length -> b.content.length > a.content.length
            else -> b.updatedAt >= a.updatedAt
        }
        val winner = if (preferB) b else a
        val loser = if (preferB) a else b
        val mergedKeywords = (winner.keywords + loser.keywords)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(12)
        val maxLastUsed = listOfNotNull(a.lastUsedAt, b.lastUsedAt).maxOrNull()
        return winner.copy(
            keywords = mergedKeywords,
            pinned = a.pinned || b.pinned,
            createdAt = minOf(a.createdAt, b.createdAt),
            updatedAt = maxOf(a.updatedAt, b.updatedAt),
            lastUsedAt = maxLastUsed,
            useCount = a.useCount + b.useCount,
            replaces = winner.replaces ?: if (loser.content != winner.content) loser.content else null,
        )
    }
}
