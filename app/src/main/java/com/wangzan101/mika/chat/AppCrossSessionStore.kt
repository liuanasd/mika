package com.wangzan101.mika.chat

import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.learn.memory.CrossSessionDigest
import com.wangzan101.mika.core.learn.memory.CrossSessionStore
import com.wangzan101.mika.core.learn.memory.SessionDigest
import com.wangzan101.mika.core.learn.memory.SessionSearchHit
import com.wangzan101.mika.core.learn.memory.SessionTurnRecord
import com.wangzan101.mika.task.TaskCenterState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 基于本机 [ConversationStore] 与实时 [TaskCenterState] 的跨会话只读存储（零外部依赖）。
 * 自动将前台隐藏子会话的运行状态与进展聚合到所属顶层会话，让任意会话都能像 ChatGPT 一样直接引用其他会话。
 */
class AppCrossSessionStore(
    private val conversations: ConversationStore,
    private val activeStatusOf: (conversationId: String) -> String? = { null },
) : CrossSessionStore {
    constructor(conversations: ConversationStore, taskState: TaskCenterState) : this(
        conversations = conversations,
        activeStatusOf = { topId -> describeActiveStatus(conversations, taskState, topId) },
    )

    override fun recentSessions(excludeConversationId: String?, limit: Int): List<SessionDigest> {
        val excluded = excludeConversationId?.let { conversations.deskParent(it) ?: it }
        val topLevel = runCatching {
            conversations.list(includeArchived = false).filter { conversations.deskParent(it.id) == null }
        }.getOrDefault(emptyList())
        return topLevel
            .filter { it.id != excluded }
            .take(limit.coerceIn(1, 20))
            .map { summary ->
                val turns = runCatching { conversations.turns(summary.id) }.getOrDefault(emptyList())
                val last = turns.lastOrNull { it.userText.isNotBlank() || it.outcome.isNotBlank() }
                SessionDigest(
                    conversationId = summary.id,
                    title = summary.title.ifBlank { last?.userText?.take(32).orEmpty().ifBlank { "未命名会话" } },
                    updatedAt = summary.updatedAt,
                    activeStatus = activeStatusOf(summary.id),
                    lastUserText = last?.userText.orEmpty(),
                    lastOutcome = last?.outcome.orEmpty(),
                )
            }
    }

    override fun search(query: String, excludeConversationId: String?, limit: Int): List<SessionSearchHit> {
        val tokens = tokenize(query)
        if (tokens.isEmpty()) return emptyList()
        val excluded = excludeConversationId?.let { conversations.deskParent(it) ?: it }
        val topLevel = runCatching {
            conversations.list(includeArchived = false).filter { conversations.deskParent(it.id) == null }
        }.getOrDefault(emptyList())
        val hits = ArrayList<SessionSearchHit>()
        for (summary in topLevel) {
            if (summary.id == excluded) continue
            var score = 0
            var snippet = ""
            val titleLower = summary.title.lowercase()
            for (t in tokens) {
                if (t in titleLower) score += 3
            }
            val turns = runCatching { conversations.turns(summary.id) }.getOrDefault(emptyList())
            for (turn in turns.asReversed()) {
                val combined = "${turn.userText}\n${turn.outcome}"
                val lower = combined.lowercase()
                var turnScore = 0
                for (t in tokens) {
                    if (t in lower) turnScore += 2
                }
                if (turnScore > 0) {
                    score += turnScore
                    if (snippet.isEmpty()) {
                        snippet = buildString {
                            if (turn.userText.isNotBlank()) append("用户: ").append(turn.userText.take(100))
                            if (turn.outcome.isNotBlank()) {
                                if (isNotEmpty()) append(" | ")
                                append("Mika: ").append(turn.outcome.take(160))
                            }
                        }
                    }
                }
            }
            if (score > 0) {
                if (snippet.isEmpty()) {
                    val last = turns.lastOrNull()
                    snippet = last?.outcome?.take(160)?.ifBlank { last.userText.take(120) }.orEmpty()
                }
                hits += SessionSearchHit(
                    conversationId = summary.id,
                    title = summary.title.ifBlank { "未命名会话" },
                    updatedAt = summary.updatedAt,
                    activeStatus = activeStatusOf(summary.id),
                    matchedSnippet = snippet,
                    score = score,
                )
            }
        }
        return hits
            .sortedWith(compareByDescending<SessionSearchHit> { it.score }.thenByDescending { it.updatedAt })
            .take(limit.coerceIn(1, 20))
    }

    override fun readConversation(conversationId: String, lastN: Int): List<SessionTurnRecord> {
        val targetId = conversations.deskParent(conversationId) ?: conversationId
        val turns = runCatching { conversations.turns(targetId) }.getOrDefault(emptyList())
        if (turns.isEmpty()) return emptyList()
        val start = (turns.size - lastN.coerceIn(1, 30)).coerceAtLeast(0)
        return turns.subList(start, turns.size).mapIndexed { offset, turn ->
            SessionTurnRecord(
                index = start + offset + 1,
                atMs = turn.atMs,
                userText = turn.userText,
                outcome = turn.outcome,
                status = turn.status,
            )
        }
    }

    /** 供前台 DeskBackground 每轮自动注入的跨会话背景摘要（带超时保护，绝不阻塞回复）。 */
    suspend fun recallForDesk(currentConversationId: String, lastUserText: String, timeoutMs: Long = 1_500L): String? =
        withTimeoutOrNull(timeoutMs) {
            runInterruptible(Dispatchers.IO) {
                val recent = recentSessions(currentConversationId, limit = 5)
                val matched = if (lastUserText.isNotBlank()) search(lastUserText, currentConversationId, limit = 3) else emptyList()
                CrossSessionDigest.render(recent, matched, maxChars = 1_100)
            }
        }

    companion object {
        private val SPLIT = Regex("""[\s,，。！？?!；;：:、/\\|()（）\[\]【】"'`]+""")

        internal fun tokenize(query: String): List<String> {
            val trimmed = query.trim().lowercase()
            if (trimmed.isEmpty()) return emptyList()
            val raw = trimmed.split(SPLIT).filter { it.length >= 2 }.toMutableList()
            // 中文连续词组额外抽取 2 字片段，便于无空格中文短句（如 "刚才boss投递了几个"）准确召回
            if (raw.none { it.length in 2..4 } && trimmed.length >= 2) {
                val cjk = trimmed.filter { it in '\u4e00'..'\u9fff' }
                if (cjk.length >= 2) {
                    for (i in 0 until (cjk.length - 1).coerceAtMost(8)) {
                        raw += cjk.substring(i, i + 2)
                    }
                }
            }
            if (raw.isEmpty()) raw += trimmed
            return raw.distinct().take(10)
        }

        private fun describeActiveStatus(
            conversations: ConversationStore,
            taskState: TaskCenterState,
            topConversationId: String,
        ): String? {
            val matching = taskState.runs.value.filter { run ->
                run.conversationId == topConversationId || conversations.deskParent(run.conversationId) == topConversationId
            }
            val active = matching.lastOrNull() ?: return null
            return when (val s = active.state.value) {
                is TaskState.Running -> "运行中: ${s.narration?.take(40) ?: s.note.take(40).ifBlank { active.goal.take(36) }}"
                is TaskState.Held -> "等待中: ${s.reason.why.take(40)}"
                is TaskState.WaitingInput -> "等你回复: ${s.prompt.take(36)}"
                is TaskState.WaitingConfirmation -> "等你确认"
                is TaskState.WaitingTakeover -> "等你接管"
                else -> null
            }
        }
    }
}
