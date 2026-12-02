package com.wangzan101.mika.core.learn.skills

import com.wangzan101.mika.core.learn.knowledge.FrontMatter
import com.wangzan101.mika.core.learn.knowledge.GuideCatalog
import com.wangzan101.mika.core.learn.knowledge.PERSONAL_KIND
import com.wangzan101.mika.core.learn.memory.SensitiveFilter
import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.tool.ToolIndex
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.workspace.AtomicFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 一次用户行为/纠偏轨迹样本（借鉴 AWM — Agent Workflow Memory）：
 * 记录目标、触达的 App/站点、用户中途纠偏/接管信号以及精简动作轨迹，用于跨轮自动归纳通用 SKILL.md 技能。
 */
@Serializable
data class BehaviorEpisode(
    val runId: String,
    val atMs: Long,
    val goal: String,
    val apps: List<String> = emptyList(),
    val sites: List<String> = emptyList(),
    /** 用户中途插话/纠偏/补充偏好（AWM 最高价值学习信号）。 */
    val userCorrections: List<String> = emptyList(),
    val actionLines: List<String> = emptyList(),
    val outcome: String = "unknown",
    val hadTakeover: Boolean = false,
) {
    /** 用于同场景聚类的主键（优先 App 包名，其次站点主机名）。 */
    fun domainKeys(): Set<String> = (apps.map { "app:$it" } + sites.map { "site:$it" }).toSet()
}

/** 持久化本机行为样本池（有界保存最近 60 条，全量隐私脱敏，原子落盘）。 */
class BehaviorEpisodeStore(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    @Synchronized
    fun all(): List<BehaviorEpisode> {
        if (!file.isFile) return emptyList()
        return runCatching {
            json.decodeFromString(ListSerializer(BehaviorEpisode.serializer()), file.readText())
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun record(episode: BehaviorEpisode): List<BehaviorEpisode> {
        val current = all().filterNot { it.runId == episode.runId }
        val next = (current + episode).takeLast(MAX_EPISODES)
        file.parentFile?.mkdirs()
        runCatching {
            AtomicFiles.write(file, json.encodeToString(ListSerializer(BehaviorEpisode.serializer()), next), durable = false)
        }
        return next
    }

    companion object {
        const val MAX_EPISODES = 60
    }
}

/**
 * 基于 AWM（Agent Workflow Memory）+ Agent Skills (`SKILL.md`) 标准的用户行为自动技能合成器：
 * 1. 用户中途纠偏/接管即教学：不再因中途停止或接管丢弃轨迹，反而重点提炼「用户纠偏约束 + 正确步骤」；
 * 2. 高频行为自动聚类：当同一 App/站点在多轮运行中积累了可复用操作轨迹时，自动归纳生成标准个人技能草稿（进入待确认列表，一键启用）。
 */
class BehaviorSkillSynthesizer(
    private val model: ChatModel,
    private val store: BehaviorEpisodeStore? = null,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    /** 从单次运行的事件与用户纠偏中抽取脱敏行为样本。 */
    fun extractEpisode(
        runId: String,
        goal: String,
        events: List<RunEvent>,
        tools: ToolIndex,
        userCorrections: List<String>,
        outcome: String,
    ): BehaviorEpisode {
        val digest = ActionDigest.of(events, tools, maxLines = 36)
        val apps = linkedSetOf<String>()
        val sites = linkedSetOf<String>()
        for (line in digest) {
            val where = line.where ?: continue
            if (where.startsWith("网站 ")) sites += where.removePrefix("网站 ").trim()
            else if ('.' in where) apps += where.trim()
        }
        val literals = SkillRedactor.literals(goal, emptyList())
        val safeCorrections = userCorrections
            .map { SkillRedactor.redact(it.replace('\n', ' ').trim(), literals).take(160) }
            .filter { it.isNotBlank() && SensitiveFilter.hit(it) == null }
            .distinct()
        val hadTakeover = events.any { it is RunEvent.Takeover }
        val renderedActions = digest
            .filter { it.error == null }
            .map { line -> ActionDigest.render(listOf(line)) }
            .take(24)
        return BehaviorEpisode(
            runId = runId,
            atMs = events.lastOrNull()?.atMs ?: System.currentTimeMillis(),
            goal = SkillRedactor.redact(goal.replace('\n', ' ').trim(), literals).take(160),
            apps = apps.toList(),
            sites = sites.toList(),
            userCorrections = safeCorrections,
            actionLines = renderedActions,
            outcome = outcome,
            hadTakeover = hadTakeover,
        )
    }

    /**
     * 判断当前样本 + 历史同域样本是否达到 AWM 技能归纳阈值：
     * - 规则 1（纠偏/接管学习）：本轮有用户显式纠偏（或接管示范）且有效动作 >= 2 步；
     * - 规则 2（高频习惯聚类）：同 App/站点累计 >= 2 轮且有效动作总数 >= 4 步。
     */
    fun selectCluster(current: BehaviorEpisode, history: List<BehaviorEpisode>): List<BehaviorEpisode> {
        val keys = current.domainKeys()
        val sameDomain = if (keys.isEmpty()) emptyList() else history.filter { ep ->
            ep.runId != current.runId && ep.domainKeys().any { it in keys }
        }.takeLast(MAX_CLUSTER_HISTORY)
        val cluster = sameDomain + current
        val guidedSignal = (current.userCorrections.isNotEmpty() || current.hadTakeover) && current.actionLines.size >= MIN_GUIDED_ACTIONS
        val repeatedHabit = cluster.size >= MIN_HABIT_EPISODES && cluster.sumOf { it.actionLines.size } >= MIN_HABIT_ACTIONS
        return if (guidedSignal || repeatedHabit) cluster else emptyList()
    }

    /**
     * 记录本轮行为样本；若命中 AWM 纠偏/习惯聚类阈值，则合成一份符合 Mika 规范的标准 `SKILL.md` 草稿。
     */
    suspend fun recordAndSynthesize(
        episode: BehaviorEpisode,
        toolNames: Set<String>,
        tools: ToolIndex,
        existing: PersonalSkills,
        catalog: GuideCatalog,
    ): DraftResult {
        if (episode.actionLines.isEmpty() && episode.userCorrections.isEmpty()) {
            return DraftResult.Dropped("empty_behavior")
        }
        val history = store?.record(episode) ?: listOf(episode)
        val cluster = selectCluster(episode, history)
        if (cluster.isEmpty()) return DraftResult.Dropped("below_awm_threshold")

        val prompt = buildSynthesisRequest(cluster, toolNames, existing)
        val reply = try {
            withTimeout(timeoutMs) {
                model.complete(
                    system = SYNTHESIS_SYSTEM_PROMPT,
                    messages = listOf(Message(Role.User, listOf(Part.Text(prompt)), Author.Mika)),
                    tools = emptyList(),
                )
            }
        } catch (e: CancellationException) {
            if (e is kotlinx.coroutines.TimeoutCancellationException) return DraftResult.Dropped("timeout")
            throw e
        } catch (_: Exception) {
            return DraftResult.Dropped("model_error")
        }

        val rawText = SkillDrafter.stripFence(reply.parts.filterIsInstance<Part.Text>().joinToString("") { it.text })
        if (SensitiveFilter.hit(rawText) != null) return DraftResult.Dropped("sensitive")

        val keepDigits = catalog.items
            .filter { it.kind != PERSONAL_KIND }
            .flatMap { listOf(it.name, it.display) + it.aliases }
            .flatMap { Regex("\\d{2,}").findAll(SkillRedactor.norm(it)).map { m -> m.value }.toList() }
            .toSet()
        val updates = (FrontMatter.parse(rawText).first["updates"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val md = PersonalSkills.withoutField(SkillRedactor.scrubNumbers(rawText, keepDigits), "updates")
        SkillDrafter.validate(md, toolNames, tools.nameOf(Verb.RunBundledScript), catalog.runnableScripts())?.let {
            return DraftResult.Dropped(it)
        }

        val meta = FrontMatter.parse(md).first
        val name = meta["name"] as String
        val pending = updates?.let { u -> existing.drafts().entries.firstOrNull { it.value.name == u } }
        val updateOf = if (pending != null) pending.value.replacesDraftOf else updates?.takeIf { existing.get(it) != null }
        if (pending == null && updateOf == null &&
            (existing.get(name) != null || existing.pending().any { it.name == name } || catalog.items.any { it.name == name })) {
            return DraftResult.Dropped("name_taken")
        }
        val finalName = pending?.value?.name ?: updateOf ?: name
        val finalMd = PersonalSkills.withField(PersonalSkills.withName(md, finalName), "learned_from", episode.runId)
        val skill = PersonalSkill(
            name = finalName,
            markdown = finalMd,
            status = SkillStatus.pending,
            learnedFrom = episode.runId,
            replacesDraftOf = updateOf,
            createdAt = episode.atMs,
            outcomes = emptyList(),
            baseHash = updateOf?.let { n -> existing.get(n)?.markdown?.let { PersonalSkills.fingerprint(it) } },
        )
        return DraftResult.Draft(skill, updateOf, pending?.key)
    }

    private fun buildSynthesisRequest(
        cluster: List<BehaviorEpisode>,
        toolNames: Set<String>,
        existing: PersonalSkills,
    ): String = buildString {
        appendLine("以下是用户在同一场景下的多次行为/纠偏记录（共 ${cluster.size} 次），请按 AWM 方式抽象成一份通用可复用的个人技能文档（去掉具体实例参数，保留用户规则、筛选条件与避坑点）：")
        cluster.forEachIndexed { idx, ep ->
            appendLine("\n### 记录 ${idx + 1} (${ep.outcome}${if (ep.hadTakeover) " · 含用户接管" else ""})")
            appendLine("- 目标: ${ep.goal}")
            if (ep.apps.isNotEmpty()) appendLine("- 涉及 App: ${ep.apps.joinToString(", ")}")
            if (ep.sites.isNotEmpty()) appendLine("- 涉及网站: ${ep.sites.joinToString(", ")}")
            if (ep.userCorrections.isNotEmpty()) {
                appendLine("- 用户纠偏与偏好规则:")
                ep.userCorrections.forEach { appendLine("  * $it") }
            }
            if (ep.actionLines.isNotEmpty()) {
                appendLine("- 关键动作轨迹:")
                ep.actionLines.take(15).forEach { appendLine("  $it") }
            }
        }
        appendLine("\n可用工具: ${toolNames.sorted().joinToString(", ")}")
        val existingLines = (existing.list().sortedBy { it.name } + existing.pending().sortedBy { it.name }).map { s ->
            val m = FrontMatter.parse(s.markdown).first
            "- ${s.name}(${m["display"] as? String ?: s.name}): ${m["description"] as? String ?: ""}"
        }
        appendLine("已有的个人技能(含待确认草稿，若属同类请写 updates: <技能名>):")
        append(if (existingLines.isEmpty()) "无" else existingLines.joinToString("\n"))
    }

    companion object {
        const val MIN_GUIDED_ACTIONS = 2
        const val MIN_HABIT_EPISODES = 2
        const val MIN_HABIT_ACTIONS = 4
        const val MAX_CLUSTER_HISTORY = 4
        const val DEFAULT_TIMEOUT_MS = 25_000L

        private val SYNTHESIS_SYSTEM_PROMPT = """
            你是 Mika 的技能归纳器（基于 Agent Workflow Memory 与 SKILL.md 规范）。
            根据用户多次操作轨迹、接管示范和中途纠偏规则，输出一份简洁、参数化、可复用的中文 Markdown 技能文档（不要输出代码块以外的解释）。
            必须包含 YAML Frontmatter：
            ---
            name: <小写字母/数字/连字符组成的唯一英文标识，例如 boss-cpp-apply>
            display: <简短中文显示名>
            description: <一句话触发场景与作用描述>
            updates: <可选，仅当更新已有个人技能时填写其精确 name>
            ---
            正文必须严格包含以下 5 个二级标题：
            ## 入口
            ## 步骤
            ## 容易出错的地方
            ## 怎样算办成
            ## 什么时候停下交给用户
            约束：
            1. 优先把用户的中途纠偏和偏好（如筛选条件、优先级、禁止项）明确写进「步骤」和「容易出错的地方」。
            2. 反引号中只能出现「可用工具」列表里真实存在的工具名；不得包含隐私信息（手机号/密码/具体人名）。
            3. 总字数不超过 3000 字。
        """.trimIndent()
    }
}
