package com.wangzan101.mika.cloud

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*

private const val MAX_GROUP_ITEMS = 64
private const val MAX_GROUP_COUNT = 32
private const val MAX_GROUP_REVISIONS = 32

private val cnDigits = mapOf('零' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)

private fun parsePositiveCount(raw: String): Int? {
    val s = raw.trim()
    if (s.isEmpty()) return null
    s.toIntOrNull()?.let { return it.takeIf { n -> n > 0 } }
    if (s == "十") return 10
    if (s.length == 1) return cnDigits[s[0]]?.takeIf { it > 0 }
    if (s.contains('十')) {
        val parts = s.split('十')
        if (parts.size != 2) return null
        val tens = if (parts[0].isEmpty()) 1 else cnDigits[parts[0].singleOrNull()] ?: return null
        val ones = if (parts[1].isEmpty()) 0 else cnDigits[parts[1].singleOrNull()] ?: return null
        return (tens * 10 + ones).takeIf { it > 0 }
    }
    return null
}

private const val NUM_TOKEN = "[0-9]+|[一二两三四五六七八九十]{1,3}"
private const val GROUP_STEM = "(?:请|帮我)?在我(?:选|选择)的(?:目录|文件夹)(?:中|里)(?:新建|创建)\\s*"
private val groupPrefix = Regex("""$GROUP_STEM(?:$NUM_TOKEN)\s*组空文件夹""")
private val grouped = Regex("""$GROUP_STEM($NUM_TOKEN)\s*组空文件夹\s*[，,:：]?\s*(?:分别(?:为|是)?|每组)?\s*((?:$NUM_TOKEN)\s*个(?:\s*[、，,和与]\s*(?:$NUM_TOKEN)\s*个)+)[。！!]?""")
private val unit = Regex("""($NUM_TOKEN)\s*个""")
private val reduce = Regex("""第\s*($NUM_TOKEN)\s*组改(?:为|成)\s*($NUM_TOKEN)\s*个""")
private val cancel = Regex("""取消第\s*($NUM_TOKEN)\s*组""")
private val append = Regex("""再加\s*(?:1|一)\s*组\s*($NUM_TOKEN)\s*个""")
internal const val SETTLE_GROUPS = "按现状结单"
internal const val GROUP_MODE = "subgoals_v1"

// Do not send a malformed grouped request or archived amended transcript to generic GUI fallback.
internal fun isGroupedFolderWish(text: String) = groupPrefix.matchAt(text.trim(), 0) != null
internal fun folderGroups(text: String): List<Int>? {
    val match = grouped.matchEntire(text.trim()) ?: return null
    val declared = parsePositiveCount(match.groupValues[1]) ?: return null
    val counts = unit.findAll(match.groupValues[2]).mapNotNull { parsePositiveCount(it.groupValues[1]) }.toList()
    return counts.takeIf { it.size == declared && it.size in 2..MAX_GROUP_COUNT && it.sum() in 2..MAX_GROUP_ITEMS }
}

internal fun picksFolder(text: String) = folderCount(text) != null || folderGroups(text) != null

internal data class FolderSubgoal(val required: Int, val id: String = "sg_" + newPlanId(), val cancelled: Boolean = false)

/** Append-only identity/order. Only independent local provider readbacks advance owners.
 * Revision edits never change a previous owner or re-label a previously witnessed object. */
internal class FolderBatch private constructor(
    val goals: List<FolderSubgoal>, val owners: List<String>, val revision: Int,
) {
    private fun done(item: FolderSubgoal) = owners.count { it == item.id }
    val required get() = goals.sumOf { if (it.cancelled) 0 else it.required }
    val next get() = goals.firstOrNull { !it.cancelled && done(it) < it.required }
    val verdict get() = when {
        goals.all { it.cancelled } -> "CANCELLED"
        next == null -> "VERIFIED_DONE"
        goals.any { !it.cancelled && done(it) == it.required } -> "PARTIAL_DONE"
        else -> "FALSE_DONE"
    }
    val summary get() = goals.mapIndexed { i, g -> "第${i + 1}组 " +
        if (g.cancelled) "已取消" else "${done(g)}/${g.required}" }.joinToString("、")

    val finalMessage get() = when (verdict) {
        "VERIFIED_DONE" -> "已逐组核实 ${owners.size} 个新建空文件夹。$summary。"
        "PARTIAL_DONE" -> "部分完成。$summary。已按现状结单，没有继续创建。"
        "CANCELLED" -> "所有分组已取消，未创建文件夹。"
        else -> "没有一组全部达标。$summary。已按现状结单，没有继续创建。"
    }

    fun observed() = FolderBatch(goals, owners + requireNotNull(next).id, revision)

    fun revise(text: String): FolderBatch? {
        if (revision >= MAX_GROUP_REVISIONS || next == null) return null
        val update = goals.toMutableList()
        val added = append.matchEntire(text.trim())
        if (added != null) {
            if (goals.size >= MAX_GROUP_COUNT) return null
            val n = parsePositiveCount(added.groupValues[1]) ?: return null
            update += FolderSubgoal(n)
        } else {
            val trimmed = text.trim()
            val change = reduce.matchEntire(trimmed)
            val match = change ?: cancel.matchEntire(trimmed) ?: return null
            val i = (parsePositiveCount(match.groupValues[1]) ?: return null) - 1
            val g = goals.getOrNull(i)?.takeUnless { it.cancelled } ?: return null
            update[i] = if (change == null) {
                if (done(g) != 0) return null
                g.copy(cancelled = true)
            } else {
                val n = parsePositiveCount(change.groupValues[2]) ?: return null
                if (n >= g.required || n < done(g)) return null
                g.copy(required = n)
            }
        }
        return FolderBatch(update, owners, revision + 1).takeIf { it.required <= MAX_GROUP_ITEMS }
    }

    fun signingSuffix(operation: String, pending: String) = listOf(operation, pending,
        goals.joinToString(",") { "${it.id}:${it.required}:${if (it.cancelled) 1 else 0}" }, owners.joinToString(","))

    fun fields(builder: JsonObjectBuilder, operation: String, pending: String) = with(builder) {
        put("mode", GROUP_MODE); put("operation", operation); put("pending", pending)
        put("goals", JsonArray(goals.map { g -> buildJsonObject {
            put("id", g.id); put("required", g.required); put("cancelled", g.cancelled)
        } }))
        put("owners", JsonArray(owners.map { JsonPrimitive(it) }))
    }

    companion object {
        fun from(goal: String) = folderGroups(goal)?.let { counts ->
            FolderBatch(counts.map { FolderSubgoal(it) }, emptyList(), 1)
        }

        fun ofCounts(counts: List<Int>): FolderBatch? {
            if (counts.isEmpty() || counts.size > MAX_GROUP_COUNT || counts.any { it <= 0 } || counts.sum() > MAX_GROUP_ITEMS) return null
            return FolderBatch(counts.map { FolderSubgoal(it) }, emptyList(), 1)
        }
    }
}

/** This window exists only between an authenticated ticket and its single-use preflight.
 * When not held, continue immediately with zero artificial delay. When held by the owner,
 * wait cleanly until the owner submits an edit/resume or the task stops—never kill on a
 * short fixed pause timer. */
internal class FolderEditWindow(val batch: FolderBatch) {
    val id = newPlanId()
    private val answer = CompletableDeferred<String>()
    private var held = false
    private var closed = false

    @Synchronized fun hold(): Boolean {
        if (closed || answer.isCompleted) return false
        held = true
        return true
    }

    @Synchronized fun submit(note: String?): Boolean {
        if (closed || answer.isCompleted || !held) return false
        if (note != null && note != SETTLE_GROUPS && batch.revise(note) == null) return false
        return answer.complete(note.orEmpty())
    }

    suspend fun await(current: () -> Boolean): String? {
        try {
            synchronized(this) {
                if (!held) {
                    closed = true
                    return null
                }
            }
            while (!answer.isCompleted) {
                check(current())
                delay(100)
            }
            val text = answer.await()
            return text.ifEmpty { null }
        } finally {
            synchronized(this) { closed = true }
        }
    }
}
