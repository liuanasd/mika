package com.wangzan101.mika.core.learn.memory

import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelJson
import com.wangzan101.mika.core.model.ModelJson.field
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * 会话结束异步用户肖像提炼器（零热路径延迟 + 防幻觉）：
 * - 输入仅限「用户原文发言 + 最终任务结果摘要」，彻底剥离冗长工具 JSON、控件树与报错日志，大幅降低长文幻觉并节省 Token；
 * - 强制要求模型输出结构化增量操作 `ADD / UPDATE / DELETE / NOOP`，一次性杂事直接 `NOOP`；
 * - 对声称显式长期指令（`explicit = true`）的条目在本地复核用户原文措辞，并交由 [MemoryProvider] / [UserPortraitStore] 过双重脱敏门禁与 `pinned` 保护。
 */
class PortraitDistiller(private val model: ChatModel) {

    suspend fun distill(
        userUtterances: List<String>,
        finalSummary: String,
        provider: MemoryProvider,
    ): PortraitBatchSummary {
        val cleanedUtterances = userUtterances
            .map { SensitiveFilter.sanitizeForPortraitPrompt(it.trim()) }
            .filter { it.isNotBlank() }
        if (cleanedUtterances.isEmpty()) return PortraitBatchSummary()

        val conciseSummary = SensitiveFilter.sanitizeForPortraitPrompt(finalSummary.trim())
            .lineSequence()
            .filter { it.isNotBlank() }
            .take(5)
            .joinToString(" ")
            .take(400)

        val state = provider.portraitState()
        val promptInput = buildUserMessage(cleanedUtterances, conciseSummary, state)
        val parsedOps = try {
            ModelJson.completeParsed(
                model = model,
                system = DISTILL_SYSTEM_PROMPT,
                messages = listOf(Message(Role.User, listOf(Part.Text(promptInput)), Author.Mika)),
            ) { raw -> parseOps(raw, state.entries, cleanedUtterances) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        } ?: return PortraitBatchSummary()

        if (parsedOps.isEmpty()) return PortraitBatchSummary()
        return provider.applyOps(parsedOps)
    }

    companion object {
        private val EXPLICIT_USER_RE = PortraitTriggerPolicy.EXPLICIT_USER_RE

        internal const val DISTILL_SYSTEM_PROMPT = """
You maintain a compact, strictly factual Long-Term User Portrait (max 500 characters total across 4 categories).
Input contains ONLY:
1. The user's own utterances from the finished task/session.
2. A short final result summary.
3. Current Core Portrait & Candidate entries (with ids).

Task: Output a single JSON object with incremental memory operations:
{"ops":[{"op":"ADD|UPDATE|DELETE|NOOP","category":"basic_preference|apps_and_habits|interaction_style|operation_taboos","content":"short concise fact under 40 chars","target_id":"id if UPDATE/DELETE","explicit":false}]}

Strict Anti-Hallucination & Privacy Rules:
- Return {"ops":[{"op":"NOOP"}]} for one-off tasks, single-turn queries, temporary parameters ("just this time"), or unremarkable chores.
- NEVER invent preferences or infer details not explicitly stated by the user.
- NEVER store passwords, verification/OTP codes, phone numbers, ID numbers, bank card numbers, or API keys.
- Set "explicit":true ONLY when the user explicitly commands a persistent rule (e.g. "记住以后…", "以后都…", "切勿…").
- NEVER output UPDATE or DELETE targeting any entry marked [PINNED].
- Maximum 4 ops per session. Output valid JSON only.
"""

        internal fun buildUserMessage(
            utterances: List<String>,
            conciseSummary: String,
            state: PortraitState,
        ): String = buildString {
            appendLine("用户原文发言:")
            utterances.takeLast(8).forEachIndexed { idx, line ->
                appendLine("${idx + 1}. ${line.take(240)}")
            }
            if (conciseSummary.isNotBlank()) {
                appendLine()
                appendLine("最终任务结果摘要:")
                appendLine(conciseSummary)
            }
            appendLine()
            appendLine("当前核心肖像:")
            if (state.coreEntries.isEmpty()) {
                appendLine("(空)")
            } else {
                state.coreEntries.forEach { e ->
                    val pinTag = if (e.pinned) " [PINNED]" else ""
                    appendLine("- id=${e.id} [${e.category.wire}]$pinTag: ${e.content}")
                }
            }
            if (state.candidates.isNotEmpty()) {
                appendLine()
                appendLine("待确认候选区(confirmCount=1):")
                state.candidates.take(15).forEach { c ->
                    appendLine("- id=${c.id} [${c.category.wire}] x${c.confirmCount}: ${c.content}")
                }
            }
        }.trimEnd()

        internal fun parseOps(
            rawText: String,
            existingEntries: List<PortraitEntry>,
            userUtterances: List<String>,
        ): List<PortraitOp>? {
            val obj = ModelJson.firstObject(rawText) ?: return null
            val arr = obj.field("ops", "operations") as? JsonArray ?: return null
            val byId = existingEntries.associateBy { it.id }
            val userHadExplicit = userUtterances.any { EXPLICIT_USER_RE.containsMatchIn(it) }

            return arr.take(4).mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val op = ((o["op"] ?: o["action"]) as? JsonPrimitive)?.contentOrNull?.trim()?.uppercase()
                    ?: return@mapNotNull null
                when (op) {
                    "NOOP", "NONE", "SKIP" -> PortraitOp.Noop
                    "ADD" -> {
                        val content = ((o["content"] ?: o["text"]) as? JsonPrimitive)?.contentOrNull?.trim()
                            ?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                        val cat = PortraitCategory.fromWireOrNull(
                            (o["category"] as? JsonPrimitive)?.contentOrNull,
                        ) ?: PortraitCategory.BasicPreference
                        val claimedExplicit = (o["explicit"] as? JsonPrimitive)?.booleanOrNull == true
                        PortraitOp.Add(
                            category = cat,
                            content = content,
                            explicit = claimedExplicit && userHadExplicit,
                        )
                    }
                    "UPDATE" -> {
                        val targetId = ((o["target_id"] ?: o["targetId"] ?: o["id"]) as? JsonPrimitive)?.contentOrNull?.trim()
                            ?: return@mapNotNull null
                        if (byId[targetId]?.pinned == true) return@mapNotNull null
                        val content = ((o["content"] ?: o["text"]) as? JsonPrimitive)?.contentOrNull?.trim()
                            ?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                        val cat = PortraitCategory.fromWireOrNull((o["category"] as? JsonPrimitive)?.contentOrNull)
                        PortraitOp.Update(targetId = targetId, category = cat, content = content)
                    }
                    "DELETE", "REMOVE" -> {
                        val targetId = ((o["target_id"] ?: o["targetId"] ?: o["id"]) as? JsonPrimitive)?.contentOrNull?.trim()
                            ?: return@mapNotNull null
                        if (byId[targetId]?.pinned == true) return@mapNotNull null
                        PortraitOp.Delete(targetId = targetId)
                    }
                    else -> null
                }
            }
        }
    }
}
