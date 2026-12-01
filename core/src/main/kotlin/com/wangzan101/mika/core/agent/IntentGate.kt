package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.model.decision.DecisionModel
import com.wangzan101.mika.core.model.decision.DecisionPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 只在准备调用本轮第一个工具时，独立判断用户是在讨论，还是要读取或操作。 */
internal class IntentGate(
    private val judge: ChatModel,
    private val fallback: ChatModel? = null,
    private val decision: DecisionModel? = null,
    private val onDecision: (String) -> Unit = {},
) {
    enum class Intent { Discuss, Read, Act }

    suspend fun assess(task: String, priorTurns: List<Turn>): Intent? {
        if (isExplicitContinuation(task)) {
            onDecision("selected:Act")
            return Intent.Act
        }
        val prior = Conversation.context(priorTurns, maxTurns = 3, maxTokens = 800)
            ?.parts?.filterIsInstance<Part.Text>()?.joinToString("\n") { it.text }.orEmpty()
        if (decision != null) {
            val picked = try {
                withTimeoutOrNull(DECISION_TIMEOUT_MS) {
                    decision.choose(buildJsonObject {
                        put("currentMessage", task)
                        put("recentContext", prior)
                    }, Prompts.role("intent_decision"), OPTIONS, applicability = null)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            val intent = picked?.takeIf { it.probability.isFinite() && it.probability in DecisionPolicy.MIN_PROBABILITY..1.0 }
                ?.choice?.takeIf { it in OPTIONS }?.let(::parse)
            onDecision(intent?.let { "selected:${it.name}" } ?: "fallback")
            if (intent != null) return intent
        }
        val input = buildString {
            if (prior.isNotEmpty()) appendLine(prior).appendLine()
            append("The user's current message:\n").append(task)
        }
        val messages = listOf(Message(Role.User, listOf(Part.Text(input)), Author.User))
        for (candidate in listOfNotNull(judge, fallback)) {
            val result = try {
                val reply = candidate.complete(Prompts.role("intent_gate"), messages, emptyList())
                parse(reply.parts.filterIsInstance<Part.Text>().joinToString("") { it.text })
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (result != null) return result
        }
        return null
    }

    companion object {
        const val DECISION_TIMEOUT_MS = 10_000L
        private val OPTIONS = linkedMapOf(
            "DISCUSS" to "Explain, assess, plan, or discuss. No current app or website state is needed.",
            "READ" to "Fetch current information from an app, website, file, or other live source. Navigation to read is allowed.",
            "ACT" to "Create, change, send, purchase, schedule, or otherwise perform an action now.",
        )
        fun parse(raw: String): Intent? = when (raw.trim().removePrefix("`").removeSuffix("`").trim().uppercase()) {
            "DISCUSS" -> Intent.Discuss
            "READ" -> Intent.Read
            "ACT" -> Intent.Act
            else -> null
        }

        /**
         * 明确的断点续跑/继续执行指令(如「继续沟通」「从断点继续：继续沟通」「继续做」「接着点」)直接判 Act，
         * 避免误判 Discuss 剥夺所有工具导致模型空口回复「办好了」或泄漏 `<tool_call>` 标记。
         * 排除疑问句/假设句(含「吗/可以/?」)。
         */
        internal fun isExplicitContinuation(task: String): Boolean {
            val t = task.trim()
            if (t.isEmpty() || t.length > 48) return false
            if (t.endsWith("?") || t.endsWith("？") || t.contains("可以") || t.contains("吗") || t.contains("对吧")) return false
            val lower = t.lowercase()
            return t.startsWith("从断点继续") || t.startsWith("继续") || t.startsWith("接着") ||
                t.startsWith("断点继续") || lower == "continue" || lower == "resume" ||
                lower.startsWith("continue ") || lower.startsWith("resume ")
        }
    }
}
