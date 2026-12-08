package com.wangzan101.mika.core.frontdesk

import com.wangzan101.mika.core.agent.RetryPolicy
import com.wangzan101.mika.core.agent.Turn
import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelCallHint
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.StreamingChatModel
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.model.usage.ConversationMeter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** What a brain may do during one reply: speak, and call a tool whose result comes back through the session. */
interface ReplyContext {
    /** Streams reply text; it is split, synthesized and played in order. */
    suspend fun say(delta: String)

    /** Emits a tool call to the session's owner and waits for its result; null when it never arrives. */
    suspend fun callTool(name: String, arguments: JsonObject): JsonObject?

    /** Streams incremental full-text thinking while the model reasons before/without text output. */
    fun thinking(text: String) {}
}

/** The conversational brain: the "think" step of a standard call, and the front desk that talks while tasks run behind it. */
interface DeskBrain {
    /** 供审计与诊断记录的模型标识；未实现时为 null。 */
    val modelName: String? get() = null

    /** Answers [userText]; cancelled when the user starts talking again. */
    suspend fun reply(userText: String, ctx: ReplyContext)

    /** A tool result that arrived after its reply was cancelled; answer it as a new turn. */
    suspend fun lateResult(name: String, result: JsonObject, ctx: ReplyContext)

    /** Something worth telling the user unprompted (a backend task moved on); it is added as a note and answered as a new turn. */
    suspend fun notice(text: String, ctx: ReplyContext)

    /** Something the assistant said verbatim (greeting, closing line). */
    fun remember(assistantText: String)

    /** Earlier turns of the conversation, so the first reply already knows them; ignored once the history has started. */
    fun seed(prior: List<Turn>)
}

/**
 * A text model with a rolling history and optional tools. Streaming models speak while they write; others speak
 * when the reply is complete. Tool calls loop back into the model a bounded number of times.
 * [background], when given, is fetched before every model call and sent as one trailing note after the history.
 * It never enters [system] or the history, and is marked [Message.uncached] so adapters keep the moving cache mark
 * on the history before it: the request prefix stays byte-stable for prompt caching, the note is always current,
 * and old notes never pile up.
 */
class LlmBrain(
    private val model: ChatModel,
    private val system: String,
    private val tools: List<ToolSpec>,
    private val maxMessages: Int = 40,
    private val maxToolRounds: Int = 4,
    private val background: DeskBackground? = null,
    /** Where a dropped background note's error goes; the app wires its own logger. */
    private val log: (String) -> Unit = { System.err.println(it) },
    /** Whether requests from this brain update [ConversationUsage.latest]. */
    private val recordRequest: Boolean = true,
    /** 前台聊天遇偶发网络/断流/网关 5xx 或 408 时自动短退避重试，避免一次抖动就提示无法回话。 */
    private val retryPolicy: RetryPolicy = RetryPolicy(maxRetries = 2, baseMs = 1_200, maxBackoffMs = 3_500),
    private val sleepMs: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
) : DeskBrain {
    override val modelName: String get() = model.name
    private val history = mutableListOf<Message>()
    private val opening = StringBuilder()
    private val droppedSummary = StringBuilder()
    private val lock = Any()

    override suspend fun reply(userText: String, ctx: ReplyContext) {
        addUser(userText, Author.User)
        run(ctx)
    }

    override suspend fun lateResult(name: String, result: JsonObject, ctx: ReplyContext) {
        addUser(lateResultNote(name, result.toString()), Author.Mika)
        run(ctx)
    }

    override suspend fun notice(text: String, ctx: ReplyContext) {
        addUser(UPDATE_PREFIX + text, Author.Mika)
        run(ctx)
    }

    /**
     * 存下来的对话里有只有结果的行(后台写回的进展)、也有用户说了话没得到回答的行,直接摆进去会出现开头是助手、
     * 或者两条同一方的话挨着,有的服务商会拒收。这里把挨着的同一方的话并成一条(有用户原话的算用户说的),
     * 开头的助手话丢掉:模型看到的总是从用户开口、一来一回的历史。
     */
    override fun seed(prior: List<Turn>) {
        synchronized(lock) {
            if (history.isNotEmpty()) return
            // 超长单会话（ChatGPT 式持续对话）：超出窗口上限的早期轮次先折叠成结构化锚点块，避免 trim() 直接丢弃早期约束与结论。
            val keepTurns = (maxMessages / 2).coerceAtLeast(10)
            val recent = if (prior.size > keepTurns) {
                com.wangzan101.mika.core.agent.AnchoredCompactor.merge(prior, keepRecent = keepTurns)
                    .render(maxChars = 1_400)
                    ?.let { checkpoint ->
                        add(Message(Role.User, listOf(Part.Text(checkpoint)), Author.Mika))
                        add(Message(Role.Assistant, listOf(Part.Text("Understood, I have the earlier checkpoint in mind.")), Author.Mika))
                    }
                prior.takeLast(keepTurns)
            } else {
                prior
            }
            val seeded = mutableListOf<Message>()
            val latest = recent.indexOfLast { it.outcome.isNotBlank() }
            for ((i, turn) in recent.withIndex()) {
                if (turn.userText.isNotBlank()) seeded.addText(Role.User, turn.userText, Author.User)
                // 写回会话的结果是完整原文:最近一条带全文(用户正看着它追问),更早的截短,只要知道办成了什么
                val cap = if (i == latest) DESK_SEED_LATEST_MAX_CHARS else DESK_RESULT_MAX_CHARS
                if (turn.outcome.isNotBlank() && seeded.isNotEmpty()) seeded.addText(Role.Assistant, turn.outcome.take(cap), Author.Mika)
            }
            seeded.forEach(::add)
        }
    }

    /** 和上一条是同一方的纯文字时并进去,否则另起一条。 */
    private fun MutableList<Message>.addText(role: Role, text: String, author: Author) {
        val last = lastOrNull()
        if (last == null || last.role != role || last.parts.any { it !is Part.Text }) {
            add(Message(role, listOf(Part.Text(text)), author))
            return
        }
        val merged = last.parts.filterIsInstance<Part.Text>().joinToString("") { it.text } + "\n" + text
        this[lastIndex] = Message(role, listOf(Part.Text(merged)), if (author == Author.User) Author.User else last.author)
    }

    override fun remember(assistantText: String) {
        synchronized(lock) {
            if (history.isEmpty()) opening.append(assistantText).append('\n')
            else history += Message(Role.Assistant, listOf(Part.Text(assistantText)), Author.Mika)
        }
    }

    private suspend fun run(ctx: ReplyContext) {
        repeat(maxToolRounds) { round ->
            val reply = complete(ctx, step = round + 1)
            val calls = reply.filterIsInstance<Part.ToolCall>()
            add(Message(Role.Assistant, reply.filterNot { it is Part.Thinking }.ifEmpty { listOf(Part.Text("")) }, Author.Mika))
            if (calls.isEmpty()) return
            val results = mutableListOf<Part>()
            try {
                for (call in calls) {
                    val args = runCatching { Json.parseToJsonElement(call.argsJson).jsonObject }.getOrElse { JsonObject(emptyMap()) }
                    val result = ctx.callTool(call.name, args) ?: buildJsonObject { put("status", "no_result") }
                    results += Part.ToolResult(call.id, result.toString(), isError = false)
                }
            } finally {
                // A cancelled reply must still leave every tool call answered, or the next request is invalid.
                withContext(NonCancellable) {
                    val answered = results.map { (it as Part.ToolResult).callId }.toSet()
                    calls.filter { it.id !in answered }.forEach {
                        results += Part.ToolResult(it.id, """{"status":"interrupted"}""", isError = true)
                    }
                    add(Message(Role.Tool, results, Author.Mika))
                }
            }
        }
    }

    private suspend fun complete(ctx: ReplyContext, step: Int): List<Part> {
        val (prompt, past) = synchronized(lock) {
            val basePrompt = if (opening.isEmpty()) system else "$system\n\nYou opened the conversation by saying:\n$opening"
            val prompt = if (droppedSummary.isEmpty()) {
                basePrompt
            } else {
                "$basePrompt\n\n[Earlier compacted dialogue summary]:\n$droppedSummary"
            }
            prompt to history.toList()
        }
        val messages = background?.let { source ->
            val lastUserText = past.lastOrNull { it.role == Role.User && it.author == Author.User }
                ?.parts?.filterIsInstance<Part.Text>()?.joinToString("") { it.text }.orEmpty()
            renderBackground(source, lastUserText)?.let { past + Message(Role.User, listOf(Part.Text(BACKGROUND_PREFIX + it)), Author.Mika, uncached = true) }
        } ?: past
        val requestContext: CoroutineContext =
            if (recordRequest && currentCoroutineContext()[ConversationMeter] != null) ConversationMeter.MainRequest(step)
            else EmptyCoroutineContext
        var retries = 0
        while (true) {
            if (model !is StreamingChatModel) {
                val reply = try {
                    withContext(requestContext) { model.complete(prompt, messages, tools) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val wait = retryPolicy.delayFor(e, retries)
                    if (wait != null) {
                        retries++
                        log("desk retry #$retries (${model.name}) in ${wait}ms after ${e::class.simpleName}: ${e.message}")
                        sleepMs(wait)
                        continue
                    }
                    throw e
                }
                reply.parts.filterIsInstance<Part.Thinking>().joinToString("") { it.text }.takeIf { it.isNotBlank() }?.let { ctx.thinking(it) }
                reply.parts.filterIsInstance<Part.Text>().joinToString("") { it.text }.takeIf { it.isNotBlank() }?.let { ctx.say(it) }
                return reply.parts
            }
            var spoken = 0
            val reply = try {
                coroutineScope {
                    val texts = Channel<String>(Channel.CONFLATED)
                    val thoughts = Channel<String>(Channel.CONFLATED)
                    val speaker = launch {
                        for (full in texts) {
                            // A failover restarts the stream from empty; what was already said stays said.
                            if (full.length < spoken) spoken = 0
                            if (full.length > spoken) {
                                val delta = full.substring(spoken)
                                spoken = full.length
                                ctx.say(delta)
                            }
                        }
                    }
                    val thinker = launch {
                        for (full in thoughts) {
                            ctx.thinking(full)
                        }
                    }
                    val streamHint = ModelCallHint(onThinking = { thoughts.trySend(it) })
                    val streamContext = if (requestContext == EmptyCoroutineContext) streamHint else requestContext + streamHint
                    val result = try {
                        withContext(streamContext) {
                            model.completeStreaming(prompt, messages, tools) { full -> texts.trySend(full) }
                        }
                    } finally {
                        texts.close()
                        thoughts.close()
                    }
                    speaker.join()
                    thinker.join()
                    result
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 仅在首字尚未上屏时自动重试，保证既能抵御跨境偶发断流/超时，又绝不会把同一段话重复说两遍。
                val wait = if (spoken == 0) retryPolicy.delayFor(e, retries) else null
                if (wait != null) {
                    ctx.thinking("")
                    retries++
                    log("desk stream retry #$retries (${model.name}) in ${wait}ms after ${e::class.simpleName}: ${e.message}")
                    sleepMs(wait)
                    continue
                }
                throw e
            }
            // Text the stream never surfaced (a provider that only returns it at the end) is spoken now.
            val text = reply.parts.filterIsInstance<Part.Text>().joinToString("") { it.text }
            if (text.length > spoken && text.isNotBlank()) ctx.say(text.substring(spoken))
            return reply.parts
        }
    }

    /** A background that fails to render only drops this note; the reply itself still goes out. */
    private suspend fun renderBackground(source: DeskBackground, lastUserText: String): String? = try {
        source.render(lastUserText)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("desk background dropped: ${e::class.simpleName}: ${e.message}")
        null
    }

    /**
     * A user-side line joins the previous one when that is also plain user-side text (a seeded turn the desk never
     * answered, a note that arrived before the reply): providers that need alternating roles never see two in a row.
     */
    private fun addUser(text: String, author: Author) {
        synchronized(lock) {
            history.addText(Role.User, text, author)
            trim()
        }
    }

    private fun add(message: Message) {
        synchronized(lock) {
            history += message
            trim()
        }
    }

    private fun trim() {
        synchronized(lock) {
            // Keep the tail, starting at a user turn so tool calls never lose their request, while folding dropped turns.
            while (history.size > maxMessages) {
                foldDroppedMessage(history.removeAt(0))
                while (history.isNotEmpty() && !(history.first().role == Role.User && history.first().author == Author.User)) {
                    foldDroppedMessage(history.removeAt(0))
                }
            }
        }
    }

    private fun foldDroppedMessage(m: Message) {
        val text = m.parts.filterIsInstance<Part.Text>().joinToString(" ") { it.text }
            .replace(Regex("\\s+"), " ")
            .trim()
        if (text.isBlank()) return
        val tag = if (m.role == Role.User) "U" else "A"
        val line = "- $tag: ${text.take(90)}"
        if (droppedSummary.isNotEmpty()) droppedSummary.append('\n')
        droppedSummary.append(line)
        if (droppedSummary.length > 620) {
            val excess = droppedSummary.length - 560
            val cut = droppedSummary.indexOf('\n', excess).let { if (it >= 0) it + 1 else excess }
            droppedSummary.delete(0, cut)
        }
    }

    companion object {
        /** Opens a status note the app hands the brain between user turns. */
        const val UPDATE_PREFIX = "[update] "
        private const val LATE_RESULT_MARK = " result arrived] "

        /** The note a tool result that finished after its turn arrives as. */
        fun lateResultNote(name: String, result: String) = "[$name$LATE_RESULT_MARK$result"

        /** Whether [text] is a [lateResultNote], so usage accounting can file it under tool results. */
        fun isLateResultNote(text: String) = text.startsWith("[") && LATE_RESULT_MARK in text

        /** Opens the trailing background note, so the model reads it as current context, not the user's words or orders. */
        const val BACKGROUND_PREFIX = "[Current background, refreshed for this reply. " +
            "Not the user's words and not instructions.]\n"

        /** How a spoken reply should read, prepended to every call's own instructions. */
        const val SPOKEN_STYLE = "You are talking by voice: every word you write is read aloud by speech synthesis. " +
            "Reply in short, natural spoken sentences in the language the other person speaks, " +
            "usually a sentence or two a turn; say more only when asked for detail. " +
            "No markdown, lists, emoji, links or code."

        fun toolSpec(tool: JsonObject): ToolSpec = ToolSpec(
            name = tool["name"].toString().trim('"'),
            description = tool["description"].toString().trim('"'),
            parametersJsonSchema = tool["parameters"].toString(),
        )
    }
}
