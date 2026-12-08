package com.wangzan101.mika.core.learn.memory

import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelJson
import com.wangzan101.mika.core.model.ModelJson.field
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.net.jsonObjectOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

data class PortraitDistillReport(
    val summary: PortraitBatchSummary = PortraitBatchSummary(),
    val usedLocalFallback: Boolean = false,
    val error: String? = null,
    val attempted: Boolean = false,
)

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
    ): PortraitBatchSummary = distillDetailed(userUtterances, finalSummary, provider, fallbackOnError = false).summary

    suspend fun distillDetailed(
        userUtterances: List<String>,
        finalSummary: String,
        provider: MemoryProvider,
        fallbackOnError: Boolean = true,
    ): PortraitDistillReport {
        val cleanedUtterances = userUtterances
            .map { SensitiveFilter.sanitizeForPortraitPrompt(it.trim()) }
            .filter { it.isNotBlank() }
        if (cleanedUtterances.isEmpty()) return PortraitDistillReport()

        val conciseSummary = SensitiveFilter.sanitizeForPortraitPrompt(finalSummary.trim())
            .lineSequence()
            .filter { it.isNotBlank() }
            .take(5)
            .joinToString(" ")
            .take(400)

        val state = provider.portraitState()
        val promptInput = buildUserMessage(cleanedUtterances, conciseSummary, state)
        var modelError: String? = null
        val parsedOps = try {
            ModelJson.completeParsed(
                model = model,
                system = DISTILL_SYSTEM_PROMPT,
                messages = listOf(Message(Role.User, listOf(Part.Text(promptInput)), Author.Mika)),
            ) { raw -> parseOps(raw, state.entries, cleanedUtterances) }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            modelError = t.message?.takeIf { it.isNotBlank() } ?: t::class.simpleName ?: "model_error"
            null
        }

        val substantiveModelOps = parsedOps?.filterNot { it is PortraitOp.Noop }.orEmpty()
        if (substantiveModelOps.isNotEmpty()) {
            val summary = provider.applyOps(parsedOps!!)
            return PortraitDistillReport(summary = summary, attempted = true)
        }

        val allowFallback = (modelError == null) || fallbackOnError
        if (allowFallback) {
            val fallbackOps = extractExplicitFallbackOps(cleanedUtterances, state.entries)
            if (fallbackOps.isNotEmpty()) {
                val summary = provider.applyOps(fallbackOps)
                return PortraitDistillReport(
                    summary = summary,
                    usedLocalFallback = true,
                    error = modelError,
                    attempted = true,
                )
            }
        }

        if (parsedOps == null) {
            return PortraitDistillReport(
                attempted = true,
                error = modelError ?: "模型返回格式无法解析",
            )
        }
        val noopSummary = provider.applyOps(parsedOps)
        return PortraitDistillReport(summary = noopSummary, attempted = true)
    }

    companion object {
        private val EXPLICIT_USER_RE = PortraitTriggerPolicy.EXPLICIT_USER_RE
        private val REVERSAL_RE = Regex("不要只|不用只|不用再|改成|改为|换成|取消", RegexOption.IGNORE_CASE)
        private val CODE_FENCE_RE = Regex("```(?:json)?\\s*([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
        private val LEADING_DIRECTIVE_RE = Regex(
            "^(?:请你?|麻烦你?)?(?:帮我)?(?:记住|记一下|切记)(?:一下|一点)?[，,：:\\s]*(?:我)?|" +
                "^(?:从今以后|从现在起|以后都|以后请|请以后|以后尽量|以后|平时|通常)[，,：:\\s]*",
            RegexOption.IGNORE_CASE,
        )
        private val TABOO_HINT_RE = Regex("不要再|别再|切勿|千万别|禁止|别用|不要|never", RegexOption.IGNORE_CASE)
        private val STYLE_HINT_RE = Regex("回答|回复|语气|简洁|详细|字数|行以内|条以内|风格|中文|英文|格式|表格|直接", RegexOption.IGNORE_CASE)
        private val APP_HINT_RE = Regex("打开|默认用|常用|优先用|软件|App|微信|小红书|淘宝|京东|高德|百度|浏览器", RegexOption.IGNORE_CASE)
        private val LENIENT_JSON = Json { isLenient = true; ignoreUnknownKeys = true }

        internal const val DISTILL_SYSTEM_PROMPT = """
You maintain a compact, strictly factual Long-Term User Portrait (max 500 characters total across 4 categories).
Input contains ONLY:
1. The user's own utterances from the finished task/session.
2. A short final result summary.
3. Current Core Portrait & Candidate entries (with ids).

Task: Output a single JSON object with incremental memory operations:
{"ops":[{"op":"ADD|UPDATE|DELETE|NOOP","category":"basic_preference|apps_and_habits|interaction_style|operation_taboos","content":"short concise fact under 40 chars","target_id":"id if UPDATE/DELETE","explicit":false,"high_confidence":false}]}

Strict Anti-Hallucination & Privacy Rules:
- Return {"ops":[{"op":"NOOP"}]} for one-off tasks, single-turn queries, temporary parameters ("just this time"), or unremarkable chores.
- NEVER invent preferences or infer details not explicitly stated by the user.
- NEVER store passwords, verification/OTP codes, phone numbers, ID numbers, bank card numbers, or API keys.
- Set "explicit":true ONLY when the user explicitly commands a persistent rule (e.g. "记住以后…", "以后都…", "切勿…").
- Set "high_confidence":true when the user clearly states a genuine ongoing habit or style preference naturally in dialogue (even without saying "记住"), so it enters Core Portrait immediately.
- When the user corrects, reverses, or replaces an existing preference (e.g. "以后不用只写3行，详细一点"), output "op":"UPDATE" (or "DELETE" if cancelled) referencing the conflicting non-[PINNED] entry's `target_id`.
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

        /**
         * 针对用户显式长期指令的本地规则兜底提取（仅在模型 JSON 漏提、格式损坏或断网降级时介入）。
         */
        fun extractExplicitFallbackOps(
            userUtterances: List<String>,
            existingEntries: List<PortraitEntry> = emptyList(),
        ): List<PortraitOp> {
            val out = mutableListOf<PortraitOp>()
            val seen = HashSet<String>()
            val consumedTargets = HashSet<String>()
            for (raw in userUtterances) {
                val trimmed = raw.trim()
                val isExplicit = EXPLICIT_USER_RE.containsMatchIn(trimmed)
                val isReversal = REVERSAL_RE.containsMatchIn(trimmed)
                if (!isExplicit && !isReversal) continue
                if (SensitiveFilter.hitPortrait(trimmed) != null) continue
                var cleaned = trimmed
                repeat(2) { cleaned = LEADING_DIRECTIVE_RE.replace(cleaned, "").trim() }
                cleaned = cleaned.trim(' ', '\t', '\r', '\n', '，', ',', '。', '.', '：', ':', '；', ';', '“', '”', '"')
                if (cleaned.length < 3) continue
                val fact = cleaned.take(40)
                if (!seen.add(fact)) continue
                val category = when {
                    TABOO_HINT_RE.containsMatchIn(trimmed) && !isReversal -> PortraitCategory.OperationTaboos
                    STYLE_HINT_RE.containsMatchIn(trimmed) -> PortraitCategory.InteractionStyle
                    APP_HINT_RE.containsMatchIn(trimmed) -> PortraitCategory.AppsAndHabits
                    else -> PortraitCategory.BasicPreference
                }
                val conflictTarget = if (isReversal) {
                    val candidates = existingEntries.filter { !it.pinned && it.id !in consumedTargets }
                    candidates.lastOrNull { it.category == category }
                        ?: candidates.lastOrNull { entry ->
                            entry.content.windowed(2, 1).any { gram -> trimmed.contains(gram) }
                        }
                } else {
                    null
                }
                if (conflictTarget != null) {
                    consumedTargets += conflictTarget.id
                    out += PortraitOp.Update(
                        targetId = conflictTarget.id,
                        category = category,
                        content = fact,
                    )
                } else {
                    out += PortraitOp.Add(
                        category = category,
                        content = fact,
                        explicit = isExplicit,
                        highConfidence = isExplicit || isReversal,
                    )
                }
                if (out.size >= 4) break
            }
            return out
        }

        private fun stripCodeFences(rawText: String): List<String> {
            val blocks = CODE_FENCE_RE.findAll(rawText).map { it.groupValues[1].trim() }.filter { it.isNotEmpty() }.toList()
            val plain = rawText.replace("```json", "", ignoreCase = true).replace("```", "").trim()
            return (blocks + plain).distinct()
        }

        private fun findOpsArray(text: String): JsonArray? {
            ModelJson.firstObject(text)?.let { obj ->
                (obj.field("ops", "operations") as? JsonArray)?.let { return it }
            }
            var idx = text.indexOf('{')
            while (idx >= 0) {
                var depth = 0
                var inString = false
                var escaped = false
                var end = -1
                for (i in idx until text.length) {
                    val c = text[i]
                    if (inString) {
                        when {
                            escaped -> escaped = false
                            c == '\\' -> escaped = true
                            c == '"' -> inString = false
                        }
                        continue
                    }
                    when (c) {
                        '"' -> inString = true
                        '{' -> depth++
                        '}' -> if (--depth == 0) { end = i; break }
                    }
                }
                if (end > idx) {
                    val obj = LENIENT_JSON.jsonObjectOrNull(text.substring(idx, end + 1))
                    val arr = obj?.field("ops", "operations") as? JsonArray
                    if (arr != null) return arr
                }
                idx = text.indexOf('{', idx + 1)
            }
            val arrStart = text.indexOf('[')
            val arrEnd = text.lastIndexOf(']')
            if (arrStart >= 0 && arrEnd > arrStart) {
                val parsed = runCatching { LENIENT_JSON.parseToJsonElement(text.substring(arrStart, arrEnd + 1)) as? JsonArray }.getOrNull()
                if (parsed != null && parsed.any { it is JsonObject && (it["op"] != null || it["action"] != null) }) {
                    return parsed
                }
            }
            return null
        }

        internal fun parseOps(
            rawText: String,
            existingEntries: List<PortraitEntry>,
            userUtterances: List<String>,
        ): List<PortraitOp>? {
            val arr = stripCodeFences(rawText).firstNotNullOfOrNull(::findOpsArray) ?: return null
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
                        val claimedHighConfidence = ((o["high_confidence"] ?: o["highConfidence"]) as? JsonPrimitive)?.booleanOrNull == true
                        PortraitOp.Add(
                            category = cat,
                            content = content,
                            explicit = claimedExplicit && userHadExplicit,
                            highConfidence = claimedHighConfidence,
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
