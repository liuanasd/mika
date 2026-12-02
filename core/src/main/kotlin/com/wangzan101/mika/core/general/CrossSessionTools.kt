package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.screen.observation.ObsKind
import com.wangzan101.mika.core.screen.observation.Observation
import com.wangzan101.mika.core.tool.AgentTool
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.Concurrency
import com.wangzan101.mika.core.tool.EvidenceLog
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.tool.ToolContext
import com.wangzan101.mika.core.tool.ToolDef
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.tool.fail
import com.wangzan101.mika.core.tool.int
import com.wangzan101.mika.core.tool.ok
import com.wangzan101.mika.core.tool.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

const val CONVERSATION_SEARCH = "conversation_search"
const val CONVERSATION_READ = "conversation_read"

private val CONV_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ENGLISH)
private fun convTime(ms: Long): String = CONV_TIME.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

/** 跨会话检索其他聊天的标题、最新状态与历史片段（类 ChatGPT Reference Chat History）。 */
internal object ConversationSearchTool : AgentTool {
    override val verb = Verb.ConversationSearch
    override val risk = Risk.Read
    override val concurrency = Concurrency.ParallelSafe
    override val def = ToolDef(
        CONVERSATION_SEARCH,
        "Search across other conversations (titles, messages, conclusions, and live running task status) when the user refers to work or context from another chat. Leave query empty to list recent conversations.",
        mapOf(
            "query" to str("Keywords to search across other conversations, 0-120 characters. Empty returns recent conversations."),
            "limit" to int("Maximum number of conversations to return (1-10, default 6).", 1, 10),
        ),
        emptyList(),
    )

    override fun available(ctx: ToolContext) = ctx.config.crossSession != null

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val store = ctx.config.crossSession!!
        val query = a.str("query", min = 0, max = 120)?.trim().orEmpty()
        val limit = a.int("limit", 1, 10) ?: 6
        val currentId = ctx.config.conversationId
        if (query.isEmpty()) {
            val recent = store.recentSessions(currentId, limit)
            return ok {
                put("conversations", JsonArray(recent.map { s ->
                    buildJsonObject {
                        put("id", s.conversationId)
                        put("title", s.title)
                        if (s.updatedAt > 0L) put("updatedAt", convTime(s.updatedAt))
                        s.activeStatus?.let { put("activeStatus", it) }
                        if (s.lastUserText.isNotBlank()) put("lastUser", s.lastUserText.take(160))
                        if (s.lastOutcome.isNotBlank()) put("lastOutcome", s.lastOutcome.take(240))
                    }
                }))
            }
        }
        val hits = store.search(query, currentId, limit)
        return ok {
            put("conversations", JsonArray(hits.map { h ->
                buildJsonObject {
                    put("id", h.conversationId)
                    put("title", h.title)
                    if (h.updatedAt > 0L) put("updatedAt", convTime(h.updatedAt))
                    h.activeStatus?.let { put("activeStatus", it) }
                    put("snippet", h.matchedSnippet.take(280))
                }
            }))
            if (hits.isEmpty()) put("message", "No matching conversations found for that query.")
        }
    }
}

/** 读取指定其他会话的最近 N 轮对话记录，用于跨会话引用和接续讨论。 */
internal object ConversationReadTool : AgentTool {
    override val verb = Verb.ConversationRead
    override val risk = Risk.Read
    override val concurrency = Concurrency.ParallelSafe
    override val def = ToolDef(
        CONVERSATION_READ,
        "Read recent turns from another conversation using an exact conversation id returned by conversation_search.",
        mapOf(
            "conversation_id" to str("Exact conversation id returned by conversation_search. Never guess an id."),
            "last_n" to int("How many recent turns to read (1-20, default 8).", 1, 20),
        ),
        listOf("conversation_id"),
    )

    override fun available(ctx: ToolContext) = ctx.config.crossSession != null

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val store = ctx.config.crossSession!!
        val id = a.str("conversation_id", max = 160)?.trim().orEmpty()
        if (id.isEmpty()) return fail("invalid_id", "conversation_id is required.", recoverable = true)
        val lastN = a.int("last_n", 1, 20) ?: 8
        val turns = store.readConversation(id, lastN)
        if (turns.isEmpty()) {
            return fail("not_found", "Conversation not found or has no saved turns yet.", recoverable = true)
        }
        return ok {
            put("conversation_id", id)
            put("turns", JsonArray(turns.map { t ->
                buildJsonObject {
                    put("turn", t.index)
                    t.atMs?.let { put("at", convTime(it)) }
                    put("status", t.status)
                    put("user", t.userText.take(400))
                    put("assistant", t.outcome.take(600))
                }
            }))
        }
    }

    override fun observations(o: JsonObject, r: ToolExecution, log: EvidenceLog): List<Observation> {
        if (r.content["ok"] != JsonPrimitive(true)) return emptyList()
        val turns = r.content["turns"]?.toString()?.take(1_200) ?: return emptyList()
        return listOf(Observation(ObsKind.Read, turns, source = "cross_session"))
    }
}
