package com.wangzan101.mika.cloud

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

private const val NUM = "[1-8一二两三四五六七八]"
private fun amount(s: String) = if (s == "两") 2 else s.toIntOrNull() ?: ("一二三四五六七八".indexOf(s) + 1)
private const val GROUP_STEM = "(?:请|帮我)?在我(?:选|选择)的(?:目录|文件夹)(?:中|里)(?:新建|创建) *"
private val groupPrefix = Regex("""$GROUP_STEM[0-9一二两三四五六七八九十]+ *组空文件夹""")
private val grouped = Regex("""$GROUP_STEM($NUM) *组空文件夹 *[，,] *分别(?:为|是)? *($NUM *个(?: *[、，,] *$NUM *个){1,7})[。！!]?""")
private val unit = Regex("""($NUM) *个""")
private val reduce = Regex("""第 *($NUM) *组改(?:为|成) *($NUM) *个""")
private val cancel = Regex("""取消第 *($NUM) *组""")
private val append = Regex("""再加 *[1一] *组 *($NUM) *个""")
internal const val SETTLE_GROUPS = "按现状结单"
internal const val GROUP_MODE = "subgoals_v1"

// Do not send a malformed grouped request or archived amended transcript to generic GUI fallback.
internal fun isGroupedFolderWish(text: String) = groupPrefix.matchAt(text.trim(), 0) != null
internal fun folderGroups(text: String): List<Int>? {
    val match = grouped.matchEntire(text.trim()) ?: return null
    val declared = match.groupValues[1]
    val counts = unit.findAll(match.groupValues[2]).map { amount(it.groupValues[1]) }.toList()
    return counts.takeIf { it.size == amount(declared) && it.sum() <= 8 }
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
        if (revision >= 8 || next == null) return null
        val update = goals.toMutableList()
        val added = append.matchEntire(text)
        if (added != null) {
            if (goals.size >= 8) return null
            update += FolderSubgoal(amount(added.groupValues[1]))
        } else {
            val change = reduce.matchEntire(text)
            val match = change ?: cancel.matchEntire(text) ?: return null
            val i = amount(match.groupValues[1]) - 1
            val g = goals.getOrNull(i)?.takeUnless { it.cancelled } ?: return null
            update[i] = if (change == null) {
                if (done(g) != 0) return null
                g.copy(cancelled = true)
            } else {
                val n = amount(change.groupValues[2])
                if (n >= g.required || n < done(g)) return null
                g.copy(required = n)
            }
        }
        return FolderBatch(update, owners, revision + 1).takeIf { it.required <= 8 }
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
    }
}

/** This window exists only between an authenticated ticket and its single-use preflight.
 * No response means continue unless the owner held it. A held timeout is never consent. */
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
            withTimeoutOrNull(1_800) { answer.await() }
            synchronized(this) {
                if (!held) { closed = true; return null }
            }
            val text = withTimeoutOrNull(35_000) {
                while (!answer.isCompleted) { check(current()); delay(200) }
                answer.await()
            } ?: error("folder edit expired")
            return text.ifEmpty { null }
        } finally {
            synchronized(this) { closed = true }
        }
    }
}
