package com.wangzan101.mika.core.learn.memory

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 另一条会话的精简摘要（供跨会话记忆参考与实时状态查询）。 */
data class SessionDigest(
    val conversationId: String,
    val title: String,
    val updatedAt: Long,
    /** 该会话或其子任务此刻的实时运行状态（如 "运行中: 正在筛选岗位"）；空闲为 null。 */
    val activeStatus: String? = null,
    val lastUserText: String = "",
    val lastOutcome: String = "",
)

/** 跨会话关键词检索命中结果。 */
data class SessionSearchHit(
    val conversationId: String,
    val title: String,
    val updatedAt: Long,
    val activeStatus: String? = null,
    val matchedSnippet: String,
    val score: Int = 1,
)

/** 另一条会话里的单轮对话记录（只读片段）。 */
data class SessionTurnRecord(
    val index: Int,
    val atMs: Long?,
    val userText: String,
    val outcome: String,
    val status: String,
)

/**
 * 跨会话共享检索接口（类 ChatGPT Reference Chat History + LangGraph Cross-Thread Store）：
 * 允许当前会话在不切换、不新建会话的情况下，实时感知其他会话的进展并按需检索历史对话。
 */
interface CrossSessionStore {
    fun recentSessions(excludeConversationId: String?, limit: Int = 6): List<SessionDigest>
    fun search(query: String, excludeConversationId: String? = null, limit: Int = 6): List<SessionSearchHit>
    fun readConversation(conversationId: String, lastN: Int = 10): List<SessionTurnRecord>
}

/** 将其他会话的近期摘要与查询命中渲染成紧凑背景块，严格控长以免挤占主上下文。 */
object CrossSessionDigest {
    private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ENGLISH)

    fun render(
        recent: List<SessionDigest>,
        matched: List<SessionSearchHit> = emptyList(),
        maxChars: Int = 1_200,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String? {
        if (recent.isEmpty() && matched.isEmpty()) return null
        val out = StringBuilder()
        fun appendLine(line: String): Boolean {
            val sep = if (out.isEmpty()) "" else "\n"
            if (out.length + sep.length + line.length > maxChars) {
                if (out.isEmpty()) out.append(line.take(maxChars))
                return false
            }
            out.append(sep).append(line)
            return true
        }
        for (s in recent) {
            val time = if (s.updatedAt > 0L) TIME_FMT.format(Instant.ofEpochMilli(s.updatedAt).atZone(zone)) else ""
            val title = s.title.ifBlank { "未命名会话" }.take(36)
            val statusPart = s.activeStatus?.takeIf { it.isNotBlank() }?.let { " [${it.take(50)}]" }.orEmpty()
            val snippet = when {
                s.lastOutcome.isNotBlank() -> s.lastOutcome.replace('\n', ' ').trim().take(90)
                s.lastUserText.isNotBlank() -> s.lastUserText.replace('\n', ' ').trim().take(90)
                else -> ""
            }
            val line = buildString {
                append("- [id=").append(s.conversationId).append("] ")
                append(title)
                if (time.isNotEmpty()) append(" (").append(time).append(')')
                append(statusPart)
                if (snippet.isNotEmpty()) append(": ").append(snippet)
            }
            if (!appendLine(line)) break
        }
        val seenIds = recent.map { it.conversationId }.toSet()
        for (hit in matched) {
            if (hit.conversationId in seenIds && hit.matchedSnippet.length < 40) continue
            val title = hit.title.ifBlank { "未命名会话" }.take(32)
            val statusPart = hit.activeStatus?.takeIf { it.isNotBlank() }?.let { " [${it.take(40)}]" }.orEmpty()
            val snippet = hit.matchedSnippet.replace('\n', ' ').trim().take(120)
            val line = "- [match id=${hit.conversationId}] $title$statusPart: $snippet"
            if (!appendLine(line)) break
        }
        return out.toString().ifBlank { null }
    }
}
