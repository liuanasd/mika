package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable

/**
 * 超长上下文「锚点增量压缩」状态块（借鉴 Claude Code / pi-mono 锚点迭代摘要 + Letta Working State）：
 * - 每次越过轮数边界只把新增被折掉的轮次增量并入，不从头反复重写摘要，避免信息随压缩次数衰减；
 * - 严格保留用户约束/纠偏（steers）、已完成事实与未完断点，支持跨上百轮长会话不失忆。
 */
@Serializable
data class ConversationAnchor(
    val coveredTurns: Int = 0,
    val goals: List<String> = emptyList(),
    val userConstraints: List<String> = emptyList(),
    val completedFacts: List<String> = emptyList(),
    val openIssues: List<String> = emptyList(),
    /** L2 轻量模型增量润色后的结构化锚点摘要（可选；不可用时退回 L1 确定性渲染）。 */
    val llmSummary: String? = null,
) {
    fun isEmpty(): Boolean = coveredTurns <= 0 ||
        (goals.isEmpty() && userConstraints.isEmpty() && completedFacts.isEmpty() && openIssues.isEmpty() && llmSummary.isNullOrBlank())

    fun render(maxChars: Int = DEFAULT_MAX_CHARS): String? {
        if (isEmpty()) return null
        val text = if (!llmSummary.isNullOrBlank()) {
            "[Anchored checkpoint of earlier turns 1..$coveredTurns]\n${llmSummary.trim()}"
        } else {
            buildString {
                appendLine("[Anchored checkpoint of earlier turns 1..$coveredTurns]")
                if (goals.isNotEmpty()) appendLine("Topics/Goals: ${goals.joinToString(" | ")}")
                if (userConstraints.isNotEmpty()) appendLine("User constraints & corrections: ${userConstraints.joinToString(" | ")}")
                if (completedFacts.isNotEmpty()) {
                    appendLine("Completed / confirmed:")
                    completedFacts.forEach { appendLine("- $it") }
                }
                if (openIssues.isNotEmpty()) {
                    appendLine("Unfinished / stopped:")
                    openIssues.forEach { appendLine("- $it") }
                }
            }.trim()
        }
        return if (text.length <= maxChars) text else text.take(maxChars - 1) + "…"
    }

    companion object {
        const val DEFAULT_MAX_CHARS = 1_600
    }
}

object AnchoredCompactor {
    private const val MAX_GOALS = 6
    private const val MAX_CONSTRAINTS = 8
    private const val MAX_COMPLETED = 10
    private const val MAX_OPEN = 5
    private const val ITEM_CLIP = 110
    const val DEFAULT_REFINE_TIMEOUT_MS = 15_000L

    private val CONSTRAINT_HINTS = listOf(
        "优先", "不要", "别", "只", "必须", "改成", "改为", "换成", "以后", "记住",
        "prefer", "only", "don't", "do not", "must", "always", "never", "instead",
    )

    /**
     * L1 确定性增量合并（0 延迟、0 Token、100% 前缀稳定保 KV 缓存）：
     * 只处理 `turns.subList(anchor.coveredTurns, foldCount)` 的增量部分，将更早轮次压缩进 [ConversationAnchor]。
     */
    fun merge(
        turns: List<Turn>,
        keepRecent: Int,
        existing: ConversationAnchor = ConversationAnchor(),
    ): ConversationAnchor {
        val foldCount = (turns.size - keepRecent.coerceAtLeast(0)).coerceAtLeast(0)
        if (foldCount <= 0) return ConversationAnchor()
        val start = existing.coveredTurns.coerceIn(0, foldCount)
        if (start == foldCount && existing.coveredTurns == foldCount) return existing

        val goals = existing.goals.toMutableList()
        val constraints = existing.userConstraints.toMutableList()
        val completed = existing.completedFacts.toMutableList()
        val open = existing.openIssues.toMutableList()

        for (i in start until foldCount) {
            val t = turns[i]
            if (NoticeTurn.isNotice(t)) continue
            val user = clean(t.userText)
            val outcome = clean(t.outcome)
            if (user.isNotEmpty()) {
                appendUnique(goals, user, MAX_GOALS)
                if (looksLikeConstraint(user)) appendUnique(constraints, user, MAX_CONSTRAINTS)
            }
            for (s in t.steers) {
                val steer = clean(s)
                if (steer.isNotEmpty()) appendUnique(constraints, steer, MAX_CONSTRAINTS)
            }
            val succeeded = t.status == "succeeded" || t.status == "unverified" ||
                (DeskTurn.isDesk(t) && DeskTurn.failure(t) == null)
            val partial = t.result == RunOutcome.Partial.wire || t.result == RunOutcome.NotPossible.wire
            when {
                succeeded && !partial && outcome.isNotEmpty() -> {
                    val label = if (user.isNotEmpty()) "${clip(user, 45)} → ${clip(outcome, 70)}" else clip(outcome, ITEM_CLIP)
                    appendUnique(completed, label, MAX_COMPLETED)
                }
                !succeeded || partial -> {
                    val reason = outcome.ifEmpty { t.status }
                    val label = if (user.isNotEmpty()) "${clip(user, 45)} ($reason)" else clip(reason, ITEM_CLIP)
                    appendUnique(open, label, MAX_OPEN)
                }
            }
        }
        return ConversationAnchor(
            coveredTurns = foldCount,
            goals = goals,
            userConstraints = constraints,
            completedFacts = completed,
            openIssues = open,
            llmSummary = existing.llmSummary,
        )
    }

    /**
     * L2 轻量模型锚点增量润色（Claude Code / pi-mono 风格）：
     * 在已有锚点基础上增量并入新增折叠轮次；超时或出错时优雅降级返回 L1 确定性锚点，绝不阻塞主流程。
     */
    suspend fun refine(
        turns: List<Turn>,
        keepRecent: Int,
        model: ChatModel,
        existing: ConversationAnchor = ConversationAnchor(),
        timeoutMs: Long = DEFAULT_REFINE_TIMEOUT_MS,
    ): ConversationAnchor {
        val deterministic = merge(turns, keepRecent, existing)
        val foldCount = deterministic.coveredTurns
        if (foldCount <= existing.coveredTurns || foldCount <= 0) return deterministic
        val newlyFolded = turns.subList(existing.coveredTurns.coerceIn(0, foldCount), foldCount)
            .filterNot(NoticeTurn::isNotice)
        if (newlyFolded.isEmpty()) return deterministic
        val deltaText = newlyFolded.mapIndexed { idx, t ->
            val n = existing.coveredTurns + idx + 1
            val steerPart = if (t.steers.isEmpty()) "" else " [user corrections: ${t.steers.joinToString("; ")}]"
            "$n. User: ${clip(clean(t.userText), 140)}$steerPart | Result(${t.status}): ${clip(clean(t.outcome), 180)}"
        }.joinToString("\n")
        val prompt = buildString {
            existing.render(900)?.let {
                appendLine("Existing checkpoint:")
                appendLine(it)
                appendLine()
            }
            appendLine("Newly folded turns to merge:")
            appendLine(deltaText)
            appendLine()
            append("Update the checkpoint incrementally (<= 220 words, keep exact item names/counts/user constraints). Sections: Goals, Constraints, Completed, Open.")
        }
        return try {
            val reply = withTimeout(timeoutMs) {
                model.complete(
                    system = "You maintain a concise, factual rolling conversation checkpoint. Merge new turns into the existing checkpoint without losing constraints, deduplicated completed items, or unfinished state.",
                    messages = listOf(Message(Role.User, listOf(Part.Text(prompt)), Author.Mika)),
                    tools = emptyList(),
                )
            }
            val refined = reply.parts.filterIsInstance<Part.Text>().joinToString("") { it.text }.trim()
            if (refined.isNotBlank()) deterministic.copy(llmSummary = refined.take(ConversationAnchor.DEFAULT_MAX_CHARS))
            else deterministic
        } catch (e: CancellationException) {
            if (e is kotlinx.coroutines.TimeoutCancellationException) deterministic else throw e
        } catch (_: Exception) {
            deterministic
        }
    }

    private fun looksLikeConstraint(text: String): Boolean {
        val lower = text.lowercase()
        return CONSTRAINT_HINTS.any { it in lower }
    }

    private fun appendUnique(target: MutableList<String>, raw: String, limit: Int) {
        val item = clip(raw, ITEM_CLIP)
        if (item.isEmpty()) return
        target.remove(item)
        target.add(item)
        while (target.size > limit) target.removeAt(0)
    }

    private fun clean(s: String): String = s.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()

    private fun clip(s: String, max: Int): String = if (s.length <= max) s else s.take(max - 1) + "…"
}
