package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.model.TokenEstimate
import com.wangzan101.mika.core.run.trace.RunTrace
import com.wangzan101.mika.core.action.ConfirmDecision
import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelCallHint
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelNeed
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.RequestToolOffers
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.StreamingChatModel
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.model.Usage
import com.wangzan101.mika.core.net.RateLimitGovernor
import com.wangzan101.mika.core.run.record.Redactor
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.tool.ToolDispatcher
import com.wangzan101.mika.core.tool.parseArgs
import kotlinx.coroutines.CancellationException
import com.wangzan101.mika.core.model.usage.ConversationMeter
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 一次模型调用:历史只追加,估算越过触发点才压缩一次([ContextCompressor],完整历史不动)、主模型一时的故障按 [retry] 重试、上下文超长时压得更狠再发一次,
 * lightSteps 打开时按 [router] 在大小模型之间分工(轻量模型出错不重试,这一步直接改问主模型)。每个任务开始时 [reset]。
 *
 * 主模型、轻量模型都可以是模型组([ModelPool]):一次调用按成员能力和策略选一个,失败按 [FailoverPolicy] 换下一个;
 * 每个成员各有一份压缩状态、用量锚点,换成员时用 [viewFor] 去掉别家模型的私有数据。
 */
internal class ModelCaller(
    private val model: ChatModel,
    private val tools: ToolDispatcher,
    private val router: ModelRouter?,
    private val flags: SpeedFlags,
    private val retry: RetryPolicy,
    private val emit: (RunEvent) -> Unit,
    private val now: () -> Long,
    private val autonomous: Boolean = false,
    private val trace: RunTrace? = null,
    /** 主模型的备援(项目 3):主模型这一步失败且 [Failover] 说换,就按序接手;默认没有,行为和原来一样。 */
    private val fallbacks: List<ChatModel> = emptyList(),
    /** 与主模型链平行的服务商 ID，用来判断每日预算是否适用于备援。 */
    private val chainProviderIds: List<String?> = emptyList(),
) {
    /** 每个模型一份压缩状态:各自的上下文、各自发出的那份历史,轻量模型那次压缩不连累主模型的请求前缀。 */
    private val compressors = java.util.IdentityHashMap<ChatModel, ContextCompressor>()
    private fun compressorFor(m: ChatModel) =
        compressors.getOrPut(m) {
            val lean = flags.leanContext
            val effectiveTrigger = if (lean) {
                val cap = minOf(ContextCompressor.LEAN_TRIGGER_TOKENS, (m.capabilities.contextTokens * 0.65).toInt().coerceAtLeast(4_000))
                m.capabilities.compactionTriggerTokens?.let { minOf(it, cap) } ?: cap
            } else m.capabilities.compactionTriggerTokens
            ContextCompressor(
                tools.index,
                keepRecent = if (lean) ContextCompressor.LEAN_KEEP_RECENT else 12,
                structured = flags.structuredCompaction || lean || flags.epochCompaction,
                diffScreens = tools.inlineScreen,
                triggerOverride = effectiveTrigger,
                foldEvery = m.capabilities.compactionEveryRounds ?: if (lean) ContextCompressor.LEAN_FOLD_EVERY else null,
                slidingWindowImages = if (lean) ContextCompressor.DEFAULT_SLIDING_WINDOW_IMAGES else Int.MAX_VALUE,
                screenPruneWindow = if (lean) ContextCompressor.LEAN_SCREEN_PRUNE_WINDOW else null,
                adaptiveOverflow = lean,
                epochSteps = if (flags.epochCompaction) com.wangzan101.mika.core.learn.memory.EpochMemory.DEFAULT_STEPS_PER_EPOCH else null,
            )
        }
    private val compactions = java.util.IdentityHashMap<ChatModel, CompactionState>()
    /** 本任务里已为重试等过的时间(对着 [RetryPolicy.taskWaitBudgetMs])。 */
    private var taskRetryWaitMs = 0L

    /** 主模型链:[model] 加上备援。切过去之后本任务余下都用它(和轻量模型停用一个道理),[reset] 回到主模型。 */
    private val chain: List<ChatModel> = listOf(model) + fallbacks
    private var chainIndex = 0

    /** 本任务里主模型最初的错误、和每个链上模型先犯的错误(整条链失败时的说法用,MK-1 第 2 批);[reset] 清空。 */
    private var headError: ModelError? = null
    private val trialLog = ArrayList<Pair<Int, ModelError>>()

    /** 最近一次主模型调用实际用的模型:切到备援后就是备援;[routed] 按它记账。 */
    var lastMainUsed: ChatModel = model
        private set

    /** 本任务的系统提示词:开工时按发给模型的同一份工具列表拼([SystemPrompt.assemble]),任务内不变。 */
    var systemPrompt: String = ""

    /** leanContext / 中小窗口 / 溢出自愈下缓存已压缩的 (rawPrompt, rawSpecs) -> (compactPrompt, compactSpecs),保证字节级前缀 100% 稳定。 */
    private var cachedRawPrompt: String? = null
    private var cachedCompactPrompt: String? = null
    private var cachedRawSpecs: List<ToolSpec>? = null
    private var cachedCompactSpecs: List<ToolSpec>? = null

    private fun effectivePromptOf(raw: String, compact: Boolean): String {
        if (!compact) return raw
        if (raw == cachedRawPrompt && cachedCompactPrompt != null) return cachedCompactPrompt!!
        return PromptTokenOptimizer.compactSystemPrompt(raw).also {
            cachedRawPrompt = raw
            cachedCompactPrompt = it
        }
    }

    private fun effectiveSpecsOf(raw: List<ToolSpec>, compact: Boolean): List<ToolSpec> {
        if (!compact) return raw
        if (raw == cachedRawSpecs && cachedCompactSpecs != null) return cachedCompactSpecs!!
        return java.util.Collections.unmodifiableList(PromptTokenOptimizer.compactToolSpecs(raw)).also {
            cachedRawSpecs = raw
            cachedCompactSpecs = it
        }
    }

    /** 插件提示词钩子:拼好的系统提示词发模型前过它;为 null 时原样发。 */
    var promptTransform: (suspend (String) -> String)? = null

    /** 最近一次调用在成功那次请求之前花掉的时间(失败的请求、退避、换成员);从第一次真正发出请求起算。 */
    var lastRetryWaitMs = 0L
        private set

    internal class MeasuredStep {
        var imageCount = 0
            private set
        var imageBytes = 0
            private set
        var promptTokens = 0
            private set
        var completionTokens = 0
            private set

        fun request(messages: List<Message>) {
            var count = 0
            for (message in messages) for (part in message.parts) {
                if (part is Part.Image) {
                    count++
                    val data = part.pngBase64
                    val padding = if (data.endsWith("==")) 2 else if (data.endsWith('=')) 1 else 0
                    imageBytes += (data.length * 3 / 4 - padding).coerceAtLeast(0)
                }
            }
            imageCount = maxOf(imageCount, count)
        }

        fun response(usage: Usage) {
            promptTokens += usage.inputTokens
            completionTokens += usage.outputTokens
        }
    }

    private var measuredStep: MeasuredStep? = null

    fun beginMeasuredStep() { measuredStep = MeasuredStep() }

    fun finishMeasuredStep(): MeasuredStep = requireNotNull(measuredStep).also { measuredStep = null }

    /** 每条已进历史的回复是哪个模型给的(按消息身份);换模型时按它去掉别家模型的私有数据。没记到的(任务开始前就在历史里的)视同主模型给的。 */
    private val producers = java.util.IdentityHashMap<Message, ChatModel>()

    /** 带真实用量的回复(按消息身份)和给出它的模型,是量请求大小的锚点([UsageMeter]);压缩改写前缀后清空。 */
    private val anchors = java.util.IdentityHashMap<Message, Pair<ChatModel, UsageMeter.Anchor>>()
    /** 每个模型最近一次请求的固定开销估算;回复进历史时和用量一起记进锚点。 */
    private val lastOverhead = java.util.IdentityHashMap<ChatModel, Int>()

    /** 本任务中曾触发思考耗尽截断的成员：同任务后续常规轮直接以 reasoningEffort="none" 发送，避免连续撞 max_tokens_thinking。 */
    private val thinkingDisabledModels = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<ChatModel, Boolean>())

    fun reset(prompt: String) {
        systemPrompt = prompt
        measuredStep = null
        cachedRawPrompt = null
        cachedCompactPrompt = null
        cachedRawSpecs = null
        cachedCompactSpecs = null
        thinkingDisabledModels.clear()
        compactions.clear()
        taskRetryWaitMs = 0
        chainIndex = 0
        headError = null
        trialLog.clear()
        lastMainUsed = model
        compressors.values.forEach { it.forget() }
        producers.clear()
        anchors.clear()
        lastOverhead.clear()
    }

    /** 回复进了历史:记下是哪个模型给的;有真实 usage 的记成上下文大小的锚点。 */
    fun noteReply(m: Message, used: ChatModel, usage: Usage?) {
        if (m.role == Role.Assistant) producers[m] = used
        val overhead = lastOverhead[used]
        if (usage != null && overhead != null) anchors[m] = used to UsageMeter.Anchor(usage, overhead)
    }

    /** 发给 [using] 的整份请求有多大:最近一条它给的、带真实用量的回复作锚点,没有就全量估算(见 [UsageMeter])。 */
    private fun requestTokens(messages: List<Message>, using: ChatModel, overhead: Int, scale: Double): Int =
        UsageMeter.of(messages, overhead, scale) { m -> anchors[m]?.takeIf { it.first === using }?.second }

    /** 本任务里分工是否在起作用:开关打开、轻量模型能接手机步、没因不可恢复的错误停用。 */
    private val routing: Boolean get() = flags.lightSteps && router?.active == true

    /** 开了分工就在运行记录里记每次调用的模型和角色(停用之后也记,便于对比)。 */
    val recordRoles: Boolean get() = flags.lightSteps && router != null

    fun roleOf(m: ChatModel) = if (router?.isLight(m) == true) ROLE_LIGHT else ROLE_MAIN

    /** 这次调用用的成员属于哪个模型组;单模型为 null。子任务没有 router 时回退到主池。 */
    fun groupOf(m: ChatModel): String? {
        router?.groupOf(m)?.let { return it }
        val mainPool = model.asPool()
        return if (mainPool === m || mainPool.owns(m)) mainPool.groupName else null
    }

    /**
     * 按 [router] 选模型。轻量模型出错、没调工具(不带调用的回复是最终回答,只由主模型给),或要放弃、确认、接管、追问、做不可逆的事,
     * 它的回复不执行(作为 [ROLE_LIGHT_REJECTED] 记下用量),这一步改问主模型,改问前用 [restarted] 报新的起问时刻。
     * 返回回复和实际用的模型。
     */
    suspend fun routed(
        history: List<Message>, specs: List<ToolSpec>, track: StepTrack, step: Int, restarted: (Long) -> Unit,
        onText: ((String) -> Unit)? = null,
        onThinking: ((String) -> Unit)? = null,
    ): Pair<ModelReply, ChatModel> {
        val r = router?.takeIf { routing } ?: return askRouted(history, specs, step, onText = onText, onThinking = onThinking)
        val picked = r.pick(track.context(step, history.any { m -> m.parts.any { it is Part.Image } }).copy(userSpoke = userSpokeSinceReply(history)))
        if (!r.isLight(picked)) return askRouted(history, specs, step, onText = onText, onThinking = onThinking)
        // 轻量模型的上下文可能更小:它报超长、它那次折叠多少,都不连累主模型(压缩状态按模型分开记)
        val asked = now()
        val light = try {
            complete(history, specs, picked.asPool(), RetryPolicy.NONE, step, onText, onThinking = onThinking)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ModelError.TaskBudgetExceeded) {
            // 整个运行共用一份预算；轻量失败后不能再改问主模型。
            throw e
        } catch (e: Exception) {
            // Key、额度、模型名、请求本身不对,重试也没用:本任务余下的步都用主模型
            if (e is ModelError.Auth || e is ModelError.IllegalHeader || e is ModelError.QuotaExceeded || e is ModelError.DailyBudgetExceeded || e is ModelError.ModelNotFound ||
                e is ModelError.ModelNotAvailable || e is ModelError.ToolsUnsupported ||
                e is ModelError.ChatGptLimitReached || e is ModelError.ChatGptNotEligible || e is ModelError.SignInExpired || e is ModelError.AccountPlanNotAllowed ||
                e is ModelError.GroupUnavailable || e is ModelError.GroupExhausted ||
                (e is ModelError.Server && e.status in 400..499)) r.disable()
            null
        }
        val first = light?.first?.parts?.firstActionCall()
        if (light != null && first != null && !needsMain(first)) return light
        r.noteTrouble()
        val reply = light?.first
        val used = light?.second
        val text = reply?.parts?.filterIsInstance<Part.Text>()?.joinToString("") { it.text }?.trim().orEmpty()
        emit(RunEvent.ModelReply(
            now(), step, RunEvent.clip(Redactor.text(text)), first?.name, first?.let { Redactor.args(tools.verb(it.name), it.argsJson, secretField = true) },
            reply?.usage?.inputTokens, reply?.usage?.outputTokens, reply?.usage?.cachedInputTokens, now() - asked,
            used?.name ?: picked.name, ROLE_LIGHT_REJECTED, group = r.groupOf(picked),
        ))
        emit(RunEvent.State(now(), "light_to_main", first?.name ?: if (light == null) "light_error" else "no_tool"))
        onText?.invoke("")
        onThinking?.invoke("")
        restarted(now())
        return askRouted(history, specs, step, onText = onText, onThinking = onThinking)
    }

    /** 最后一条模型回复之后有用户自己的话(插话,见 [Author.User]);开局那句在第一条回复之前,不算。 */
    private fun userSpokeSinceReply(history: List<Message>): Boolean {
        val last = history.indexOfLast { it.role == Role.Assistant }
        return last >= 0 && (last + 1 until history.size).any { history[it].author == Author.User }
    }

    private fun needsMain(call: Part.ToolCall): Boolean =
        ModelRouter.mainOnly(call.name, tools.verb(call.name)) ||
            (!autonomous && ConfirmDecision.mayBeIrreversible(tools, call.name, parseArgs(call.argsJson)))

    /**
     * 问 [using](默认主模型):发出的是给它看的那份历史([viewFor])压缩后的副本。
     * 问主模型时走主模型链:[complete] 放弃(重试耗尽或不可重试)且 [Failover] 说换,就换链上下一个再问;
     * 链用完、或 [Failover] 说不换,原样抛出,失败说法和没有备援时一样。问别的模型照旧单发。
     */
    suspend fun ask(
        history: List<Message>, specs: List<ToolSpec>, step: Int, using: ChatModel = model,
        onText: ((String) -> Unit)? = null, onThinking: ((String) -> Unit)? = null,
    ): ModelReply =
        askRouted(history, specs, step, using, onText, onThinking).first

    /** 同 [ask],返回实际回答的模型(组里可能是任一个成员)。问主模型时同样走主模型链。 */
    suspend fun askRouted(
        history: List<Message>, specs: List<ToolSpec>, step: Int, using: ChatModel = model,
        onText: ((String) -> Unit)? = null, onThinking: ((String) -> Unit)? = null,
    ): Pair<ModelReply, ChatModel> {
        if (using !== model) return complete(viewFor(history, using), specs, using.asPool(), retry, step, onText, onThinking = onThinking)
        // 整条链都失败时的说法(MK-1 第 2 批):以主模型最初的错误为主、附每个备援错在哪(见 [terminalError]);
        // 只试过一个模型就原样交出,和没有备援时一致。每步先把错误记进 [trialLog]:切过去之后,
        // 后面的步直接由备援起问,主模型的错不在手边,靠这份记录才拼得回整条链的说法。
        while (true) {
            val current = chain[chainIndex]
            try {
                val result = complete(
                    viewFor(history, current), specs, current.asPool(), retry, step, onText,
                    hasFallback = chainIndex + 1 < chain.size,
                    onThinking = onThinking,
                )
                lastMainUsed = result.second
                return result
            } catch (e: ModelError) {
                if (trialLog.none { it.first == chainIndex }) trialLog += chainIndex to e
                if (chainIndex == 0 && headError == null) headError = e
                val next = Failover.nextIndex(e, chainIndex, chainProviderIds, chain.size) ?: throw terminalError(e)
                onText?.invoke("")
                onThinking?.invoke("")
                emit(RunEvent.State(now(), "model_switch", "${current.name} -> ${chain[next].name} ${RetryPolicy.label(e)}"))
                chainIndex = next
            }
        }
    }

    /** 链上不再换了,决定交出哪个错误:预算错误原样;只试过一个模型原样;试过整条链包成 [ModelError.ChainFailed]。 */
    private fun terminalError(e: ModelError): ModelError {
        // 当前错误就是预算错误时以它为准;否则链上较早的预算错误优先于包装(审 T-1112-74a8f2 D1):预算错误不包 ChainFailed,原样交出
        if (e is ModelError.TaskBudgetExceeded || e is ModelError.DailyBudgetExceeded) return e
        trialLog.map { it.second }.firstOrNull {
            it is ModelError.TaskBudgetExceeded || it is ModelError.DailyBudgetExceeded
        }?.let { return it }
        return if (trialLog.size < 2) e
        else ModelError.ChainFailed(headError ?: e, trialLog.map { (index, err) -> chain[index].name to err })
    }

    /**
     * 发给 [to] 的历史:不是 [to] 给出的回复去掉思考内容和调用上的私有数据(这些只能原样回给产生它的那个模型)。
     * 没记到来源的回复视同主模型给的:发给主模型(或含主模型的组)时留着,发给轻量模型或备援时都剥。只看字段在不在,不分服务商。
     */
    private fun viewFor(history: List<Message>, to: ChatModel): List<Message> {
        if (producers.isEmpty() && to === model) return history
        return history.map { m ->
            val from = producers[m]
            val foreign = m.role == Role.Assistant && (from?.let { !belongsTo(to, it) } ?: !belongsTo(to, model))
            if (!foreign || m.parts.none { it is Part.Thinking || (it is Part.ToolCall && it.opaque != null) }) m
            else m.copy(parts = m.parts.mapNotNull { p ->
                when {
                    p is Part.Thinking -> null
                    p is Part.ToolCall && p.opaque != null -> p.copy(opaque = null)
                    else -> p
                }
            })
        }
    }

    /** [from] 是不是 [to] 这个池里的成员;单模型按对象相同。 */
    private fun belongsTo(to: ChatModel, from: ChatModel): Boolean =
        (to as? ModelPool)?.owns(from) ?: (to === from)

    /** 一次调用里第一次真正发出请求的时刻;换成员后也保留,等待时长从它起算。 */
    private class AttemptClock { var firstAttemptAt: Long? = null }

    /**
     * 一次调用:按策略排好成员,逐个尝试;成功返回回复和实际用的模型。
     * 组里有多个候选时,同一成员最多只重试一次,把机会留给下一个;单模型保持原来的重试次数。
     * 限流要等的时间超过 [RATE_LIMIT_FAILOVER_WAIT_BUDGET_MS] 时,后面还有成员就不等、直接换;最后一个成员看 [hasFallback](主模型链上还有没有备援,由 [askRouted] 给)。
     */
    private suspend fun complete(
        history: List<Message>, specs: List<ToolSpec>, pool: ModelPool, policy: RetryPolicy, step: Int,
        onText: ((String) -> Unit)? = null, hasFallback: Boolean = false, onThinking: ((String) -> Unit)? = null,
    ): Pair<ModelReply, ChatModel> {
        lastRetryWaitMs = 0
        // 单模型池不看选择条件:不必为它整份估算历史(长对话下这一步很贵)
        val candidates = if (pool is SingleMemberPool) pool.members else pool.ordered(needOf(history, specs))
        if (candidates.isEmpty()) throw ModelError.GroupUnavailable(pool.groupName ?: "", "没有可用成员")
        val clock = AttemptClock()
        var last: Throwable? = null
        for ((index, member) in candidates.withIndex()) {
            val using = member.model
            val memberBegan = now()
            try {
                val reply = attemptMember(
                    viewFor(history, using), specs, using, policy, step, onText, onThinking, clock,
                    maxRetries = if (candidates.size > 1) minOf(policy.maxRetries, 1) else policy.maxRetries,
                    hasNext = index < candidates.lastIndex || hasFallback,
                )
                pool.noteResult(member, now() - memberBegan, null)
                return reply to using
            } catch (e: CancellationException) {
                throw e
            } catch (e: ModelError) {
                last = e
                pool.noteResult(member, now() - memberBegan, e)
                if (!FailoverPolicy.canFailover(e) || index == candidates.lastIndex) throw e
                onText?.invoke("")
                onThinking?.invoke("")
                val next = candidates.getOrNull(index + 1)
                emit(RunEvent.State(
                    now(), "model_route",
                    "${pool.groupName ?: "group"} ${member.label} -> ${next?.label ?: "-"} ${RetryPolicy.label(e)}",
                ))
            } catch (e: Exception) {
                last = e
                pool.noteResult(member, now() - memberBegan, e)
                if (index == candidates.lastIndex) throw e
                onText?.invoke("")
                onThinking?.invoke("")
            }
        }
        throw last ?: ModelError.GroupUnavailable(pool.groupName ?: "")
    }

    /** 对 [using] 的一次完整尝试:压缩、发请求、同成员重试、超长再压。[hasNext]:它放弃之后还有组里下一个成员或链上的备援可换。 */
    private suspend fun attemptMember(
        history: List<Message>, specs: List<ToolSpec>, using: ChatModel, policy: RetryPolicy, step: Int,
        outerText: ((String) -> Unit)?, outerThinking: ((String) -> Unit)?, clock: AttemptClock, maxRetries: Int, hasNext: Boolean,
    ): ModelReply {
        var retries = 0
        val contextTokens = using.capabilities.contextTokens
        val compressor = compressorFor(using)
        var compaction = compactions[using] ?: CompactionState()
        var overflowRetries = 0
        var overflowRewrote = false
        var truncationRetried = false
        var truncationHint: ModelCallHint? = null
        var truncationPrompt: Message? = null
        // A retry can change health, never membership, permission or raw slot.
        val liveProbe = if (specs.any(tools::isLiveOffer)) tools.liveOfferProbe(specs) else null
        while (true) {
            val useCompactPrompt = flags.leanContext
            val effectivePrompt = effectivePromptOf(systemPrompt, useCompactPrompt)
            // Reserve enough room for every policy-eligible tool, including one
            // that could recover during a rate-limit wait or the prompt hook.
            val budgetSpecs = effectiveSpecsOf(specs, useCompactPrompt)
            fun overheadFor(list: List<ToolSpec>) = TokenEstimate.of(effectivePrompt) +
                list.sumOf { TokenEstimate.of(it.name + it.description + it.parametersJsonSchema) }
            val overhead = overheadFor(budgetSpecs)
            var sentOverhead = overhead
            val current = ContextRecovery.ensure(history, compressor.current(history, contextTokens))
            val currentTokens = requestTokens(current, using, overhead, compressor.scale)
            val raw = compressor.compress(
                history, contextTokens, currentTokens, compaction.aggressive, overhead, using.capabilities.maxImages,
                completedSteps = (step - 1).coerceAtLeast(0),
            )
            if (raw.rewritten) anchors.clear()
            val restored = ContextRecovery.ensure(history, raw.messages)
            val sent = if (restored === raw.messages) raw else raw.copy(messages = restored, estimate = TokenEstimate.of(restored))
            val (next, report) = CompactionPolicy.sent(compaction, sent.foldedSteps)
            if (report) emit(RunEvent.Compressed(now(), sent.foldedSteps))
            compaction = next
            compactions[using] = compaction
            try {
                // 差异的 base 被裁掉或折叠时,下一次写操作要发全量
                if (tools.inlineScreen) tools.setVisibleObservations(visibleReads(sent.messages))
                // 撞过 429 的话等全局冷却窗口过去再发(不在冷却立即返回,零开销)
                RateLimitGovernor.awaitClear(using.name)
                // 从第一次发出请求起算:失败的请求、退避和换成员都算重试等待,第一次发出之前的准备不算
                val sentAt = now()
                lastRetryWaitMs = clock.firstAttemptAt?.let { sentAt - it } ?: 0L
                if (clock.firstAttemptAt == null) clock.firstAttemptAt = sentAt
                val inheritedHint = currentCoroutineContext()[ModelCallHint]
                val boundedMaxTokens = inheritedHint?.maxTokens ?: if (flags.leanContext && specs.isNotEmpty() && step >= 2) {
                    ROUTINE_TOOL_MAX_TOKENS
                } else {
                    null
                }
                var effectiveHint = when {
                    truncationHint != null -> truncationHint
                    inheritedHint?.reasoningEffort != null ->
                        (if (boundedMaxTokens != null && inheritedHint.maxTokens == null) inheritedHint.copy(maxTokens = boundedMaxTokens) else inheritedHint)
                            .let { h -> if (outerThinking != null && h.onThinking == null) h.copy(onThinking = outerThinking) else h }
                    specs.isNotEmpty() && using in thinkingDisabledModels -> ModelCallHint(
                        reasoningEffort = "none",
                        autoReasoningEffort = true,
                        maxTokens = boundedMaxTokens,
                        onThinking = outerThinking,
                    )
                    specs.isNotEmpty() && using.capabilities.reasoning -> ModelCallHint(
                        reasoningEffort = "low",
                        autoReasoningEffort = true,
                        maxTokens = boundedMaxTokens,
                        onThinking = outerThinking,
                    )
                    boundedMaxTokens != null || outerThinking != null -> (inheritedHint ?: ModelCallHint()).copy(
                        maxTokens = boundedMaxTokens,
                        onThinking = outerThinking ?: inheritedHint?.onThinking,
                    )
                    else -> inheritedHint
                }
                val callMessages = truncationPrompt?.let { sent.messages + it } ?: sent.messages
                suspend fun invokeModel(
                        onText: ((String) -> Unit)?,
                        onThinking: ((String) -> Unit)?,
                    ): ModelReply {
                    val prompt = promptTransform?.invoke(effectivePrompt) ?: effectivePrompt
                    measuredStep?.request(callMessages)
                    suspend fun callAdapter(offered: List<ToolSpec>): ModelReply =
                        if (onText == null) using.complete(prompt, callMessages, offered)
                        else if (using is StreamingChatModel) using.completeStreaming(prompt, callMessages, offered, onText)
                        else using.complete(prompt, callMessages, offered).also { result ->
                            result.parts.filterIsInstance<Part.Thinking>().joinToString("") { it.text }
                                .takeIf(String::isNotEmpty)?.let { t -> outerThinking?.invoke(t) }
                            result.parts.filterIsInstance<Part.Text>().joinToString("") { it.text }
                                .takeIf(String::isNotEmpty)?.let(onText)
                        }
                    val result = if (liveProbe == null) callAdapter(budgetSpecs) else {
                        // A single adapter call can build several HTTP bodies. Pass
                        // only static specs by default and bind every payload build
                        // to this one request's raw slots, before compacting them.
                        val offers = RequestToolOffers(
                            budgetSpecs.filterNot(tools::isLiveOffer),
                            overhead - TokenEstimate.of(effectivePrompt), liveProbe,
                        ) { live -> effectiveSpecsOf(live, useCompactPrompt) }
                        withContext(offers) { callAdapter(offers.staticOnly) }.also {
                            // Account for the successful payload, not an earlier retry.
                            sentOverhead = overheadFor(offers.latest)
                        }
                    }
                    result.usage?.let { measuredStep?.response(it) }
                    return result
                }
                suspend fun send(
                    onText: ((String) -> Unit)? = outerText,
                    onThinking: ((String) -> Unit)? = outerThinking,
                ): ModelReply {
                    var extraCtx: kotlin.coroutines.CoroutineContext = kotlin.coroutines.EmptyCoroutineContext
                    if (currentCoroutineContext()[ConversationMeter] != null && roleOf(using) == ROLE_MAIN) {
                        extraCtx += ConversationMeter.MainRequest(step)
                    }
                    effectiveHint?.let { extraCtx += it }
                    return if (extraCtx === kotlin.coroutines.EmptyCoroutineContext) invokeModel(onText, onThinking)
                    else withContext(extraCtx) { invokeModel(onText, onThinking) }
                }
                // 后面还有成员或备援(例如免费模型轮询)时,这个模型一直不回复也不能拖到整轮 60 秒无输出被判超时:
                // 超过 [SILENT_FAILOVER_MS] 就当作它一时不可用,交给下面的逻辑换下一个。
                suspend fun bounded(): ModelReply {
                    if (!hasNext) return send()
                    // 只在一直没有任何输出时才放弃:已经开始吐字或思考的慢模型继续等,由整轮等待上限兜底。
                    val progressed = java.util.concurrent.atomic.AtomicBoolean(false)
                    // 思考内容经 ModelCallHint.onThinking 流式回来,也算有输出。
                    effectiveHint?.onThinking?.let { cb ->
                        effectiveHint = effectiveHint?.copy(onThinking = { v -> if (v.isNotBlank()) progressed.set(true); cb(v) })
                    }
                    val watchText: ((String) -> Unit)? = outerText?.let { cb -> { v: String -> if (v.isNotBlank()) progressed.set(true); cb(v) } }
                    val watchThinking: ((String) -> Unit)? = outerThinking?.let { cb -> { v: String -> if (v.isNotBlank()) progressed.set(true); cb(v) } }
                    return kotlinx.coroutines.coroutineScope {
                        val pending = async { send(watchText, watchThinking) }
                        val first = kotlinx.coroutines.withTimeoutOrNull(SILENT_FAILOVER_MS) { pending.await() }
                        when {
                            first != null -> first
                            progressed.get() -> pending.await()
                            else -> {
                                pending.cancel()
                                throw ModelError.Network(SilentModelTimeout(SILENT_FAILOVER_MS))
                            }
                        }
                    }
                }
                val reply = if (trace == null) bounded() else {
                    val change = when {
                        overflowRewrote -> "overflow_compaction folded=" + raw.foldedSteps
                        raw.rewritten && current != sent.messages -> "history_rewritten folded=" + raw.foldedSteps
                        else -> null
                    }
                    overflowRewrote = false
                    trace.modelCall(step, using, tools::verb, change, callMessages) { bounded() }
                }
                val truncatedThinkingOnly = reply.stopReason == StopReason.MaxTokens &&
                    reply.parts.none { it is Part.ToolCall } &&
                    reply.parts.none { it is Part.Text && it.text.isNotBlank() }
                if (truncatedThinkingOnly && !truncationRetried) {
                    truncationRetried = true
                    thinkingDisabledModels += using
                    outerText?.invoke("")
                    outerThinking?.invoke("")
                    emit(RunEvent.State(now(), "model_retry", "${roleOf(using)} max_tokens_thinking #1"))
                    truncationHint = ModelCallHint(
                        reasoningEffort = if (specs.isNotEmpty()) "none" else "low",
                        autoReasoningEffort = true,
                        maxTokens = inheritedHint?.maxTokens,
                        onThinking = outerThinking,
                    )
                    truncationPrompt = Message(
                        Role.User,
                        listOf(Part.Text("Your previous attempt was truncated during thinking without emitting any tool call or text. Stop internal derivation immediately and output the tool call or concise final answer now.")),
                        Author.Mika,
                        uncached = true,
                    )
                    continue
                }
                return reply.also { r ->
                    RateLimitGovernor.reportSuccess(using.name)
                    lastOverhead[using] = sentOverhead
                    r.usage?.let { compressor.calibrate(sent.estimate + sentOverhead, it.inputTokens) }
                }
            } catch (e: ModelError.ContextTooLong) {
                outerText?.invoke("")
                outerThinking?.invoke("")
                val maxOverflow = if (flags.leanContext) CompactionPolicy.MAX_OVERFLOW_RETRIES else 1
                val (after, again) = CompactionPolicy.overflow(compaction, overflowRetries, maxRetries = maxOverflow) {
                    compressor.overflow(history, contextTokens, overhead, lastSentTotalTokens = currentTokens)
                }
                compaction = after
                compactions[using] = compaction
                overflowRetries++
                if (again) { anchors.clear(); overflowRewrote = true }
                if (!again) throw e
            } catch (e: ModelError) {
                if (RetryPolicy.transient(e)) currentCoroutineContext()[ModelWaitEvidence]?.note(e)
                outerText?.invoke("")
                outerThinking?.invoke("")
                // 这个模型一直不回复、后面还有别的可换:不在它身上重试,立刻换下一个。
                if (hasNext && e is ModelError.Network && generateSequence<Throwable>(e) { it.cause }.any { it is SilentModelTimeout }) throw e
                if (e is ModelError.RateLimited) {
                    // 429：记进全局冷却窗口，别的任务/子代理也一起等；没有重试额度、或等待超过 [RATE_LIMIT_FAILOVER_WAIT_BUDGET_MS] 而后面还有成员或备援可换时，立刻交出去切换。
                    val wait = RateLimitGovernor.reportRateLimited(using.name, e.retryAfterMs)
                    // 后面还有成员或备援(例如免费模型轮询)时,限流不等待、不在同一模型上重试,立刻换下一个。
                    if (hasNext) throw e
                    val withinRetryLimit = retries < maxRetries
                    val withinWaitLimit = !hasNext || wait <= RATE_LIMIT_FAILOVER_WAIT_BUDGET_MS
                    if (!withinRetryLimit || !withinWaitLimit || taskRetryWaitMs + wait > policy.taskWaitBudgetMs) throw e
                    retries += 1
                    taskRetryWaitMs += wait
                    emit(RunEvent.State(now(), "model_retry", "${roleOf(using)} rate_limited #$retries ${wait}ms"))
                    continue
                }
                val wait = policy.delayFor(e, retries, taskRetryWaitMs, maxRetries) ?: throw e
                retries += 1
                taskRetryWaitMs += wait
                emit(RunEvent.State(now(), "model_retry", "${roleOf(using)} ${RetryPolicy.label(e)} #$retries ${wait}ms"))
                // 等待中取消任务就此结束
                delay(wait)
            }
        }
    }

    /** 这次请求对成员的要求:要不要工具、有没有图、估算多大。 */
    private fun needOf(history: List<Message>, specs: List<ToolSpec>): ModelNeed {
        val images = history.sumOf { m -> m.parts.count { it is Part.Image } }
        val overhead = TokenEstimate.of(systemPrompt) + specs.sumOf { TokenEstimate.of(it.name + it.description + it.parametersJsonSchema) }
        return ModelNeed(
            toolCalls = specs.isNotEmpty(), vision = images > 0, images = images,
            estimatedTokens = TokenEstimate.of(history) + overhead,
        )
    }

    companion object {
        /** [RunEvent.ModelReply.role] 的取值;分工没起作用时为 null。 */
        const val ROLE_MAIN = "main"
        const val ROLE_LIGHT = "light"
        /** 轻量模型的回复没执行,这一步改问了主模型;仍是一次模型调用,用量照记。 */
        const val ROLE_LIGHT_REJECTED = "light_rejected"
        /** 后面还有组内成员或备援可换时，只给当前模型一次 429 重试机会，避免在单模型冷却里耗尽任务预算。 */
        private const val RATE_LIMIT_FAILOVER_RETRIES = 1
        /** 后面还有模型可换时,单个模型一直不回复最多等多久;要明显短于整轮 60 秒无输出上限,留时间给下一个模型。 */
        internal const val SILENT_FAILOVER_MS = 25_000L
        /** 后面还有组内成员或备援可换时，超过这段 Retry-After 就直接切换。 */
        private const val RATE_LIMIT_FAILOVER_WAIT_BUDGET_MS = 5_000L
        /** 上下文窗口 ≤ 32K 的模型自动启用紧凑提示词、工具 Schema 瘦身与滚动压缩，避免起步即耗尽大半窗口。 */
        const val AUTO_LEAN_CONTEXT_TOKENS = 32_768
        /** 常规动作轮次输出上限（含思考），避免简单点击思考输出过多 tokens 拖慢或误触截断重试。 */
        const val ROUTINE_TOOL_MAX_TOKENS = 3_072
    }
}

/** 发出的历史里还完整可见的读取(按编号):带元素列表的读取结果与带 screen 对象的动作结果。 */
internal fun visibleReads(messages: List<Message>): Set<String> {
    val out = HashSet<String>()
    for (m in messages) for (p in m.parts) {
        if (p !is Part.ToolResult) continue
        val obj = try { Json.parseToJsonElement(p.content) as? JsonObject } catch (e: SerializationException) { null } ?: continue
        val shown = (obj["screen"] as? JsonObject) ?: obj.takeIf(ScreenElementTable::hasRows) ?: continue
        (shown["snapshotId"] as? JsonPrimitive)?.contentOrNull?.let(out::add)
    }
    return out
}

/** 后面还有模型可换时,这个模型在限定时间内一直没有任何输出。 */
internal class SilentModelTimeout(limitMs: Long) : java.net.SocketTimeoutException("model silent for ${limitMs}ms")
