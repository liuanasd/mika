package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.tool.fail
import com.wangzan101.mika.core.tool.failCode
import com.wangzan101.mika.core.run.trace.RunTrace
import com.wangzan101.mika.core.safety.guard.OperationGuards
import com.wangzan101.mika.core.safety.guard.GuardVerdict
import com.wangzan101.mika.core.screen.observation.Place
import com.wangzan101.mika.core.screen.observation.tag
import com.wangzan101.mika.core.prompt.Feedback
import com.wangzan101.mika.core.prompt.PromptVersion
import com.wangzan101.mika.core.tool.parseArgs
import com.wangzan101.mika.core.action.ActionExecutor
import com.wangzan101.mika.core.action.ActionOutcome
import com.wangzan101.mika.core.action.ActionRecorder
import com.wangzan101.mika.core.action.OutwardPacing
import com.wangzan101.mika.core.action.ApprovalSettings
import com.wangzan101.mika.core.action.ConfirmChoice
import com.wangzan101.mika.core.action.FollowUp
import com.wangzan101.mika.core.action.Origin
import com.wangzan101.mika.core.action.Presented
import com.wangzan101.mika.core.action.Refusals
import com.wangzan101.mika.core.device.access.AppAccessDenied
import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.safety.gate.ConfirmationGate
import com.wangzan101.mika.core.safety.gate.ConfirmationRequest
import com.wangzan101.mika.core.learn.knowledge.AppKindLookup
import com.wangzan101.mika.core.learn.knowledge.ChannelFacts
import com.wangzan101.mika.core.learn.knowledge.KnowledgeStore
import com.wangzan101.mika.core.learn.knowledge.GuideCatalog
import com.wangzan101.mika.core.learn.memory.ProfileEntry
import com.wangzan101.mika.core.learn.memory.MemoryStore
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.proactive.ObservedContext
import com.wangzan101.mika.core.run.record.Redactor
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.run.record.RunSink
import com.wangzan101.mika.core.run.RunEventBus
import com.wangzan101.mika.core.run.RunInbox
import com.wangzan101.mika.core.run.RunSpec
import com.wangzan101.mika.core.run.SKIPPED_FOR_NEW_MESSAGE
import com.wangzan101.mika.core.run.RunProvenance
import com.wangzan101.mika.core.run.RunOrigin
import com.wangzan101.mika.core.run.Interaction
import com.wangzan101.mika.core.run.LocalInteraction
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.model.usage.RunUsageTally
import com.wangzan101.mika.core.tool.HandBack
import com.wangzan101.mika.core.tool.HandBackOutcome
import com.wangzan101.mika.core.tool.Outcome
import com.wangzan101.mika.core.tool.AskPort
import com.wangzan101.mika.core.tool.ToolDispatcher
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.learn.replay.RouteMatcher
import com.wangzan101.mika.core.learn.replay.SafeTrajectoryReplayer
import com.wangzan101.mika.core.safety.gate.SensitiveActionRules
import com.wangzan101.mika.core.screen.map.ScreenMapStore
import com.wangzan101.mika.core.screen.uistate.interfaces
import com.wangzan101.mika.core.safety.verify.Verifier
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.time.ZoneId
import com.wangzan101.mika.core.screen.user.UserScreenSource

/** 批做完后另看的一眼:内容和画面同一时刻。 */
internal fun batchViewNote(content: String) = Feedback.format("batch_view_note", "screen" to content)

/** 进度块取出后，其余文字保持一条助手消息；调用及其私有数据原样保留。 */
internal fun cleanReplyParts(parts: List<Part>, text: String): List<Part> {
    var textWritten = false
    return parts.mapNotNull { part ->
        if (part !is Part.Text) part else if (textWritten) null else {
            textWritten = true
            Part.Text(text).takeIf { text.isNotEmpty() }
        }
    }
}

/**
 * 写、改 Mika 自己的记忆不先问「是讨论还是要操作」。那个判断管的是要不要去读、去动 App 和网站;这两个工具只动 Mika 自己的记忆,
 * 各有校验(引文必须出自用户这一轮的话,改删还要话里明说了要改、要删,见 MemoryTools),改动在结果卡上可以撤销。
 * 交给它判的话,「总结一下写进记忆」「把那几条改得简洁一点」这样的话在真机上都被判成了讨论:调用被丢掉、改成不带工具重问,
 * 模型只好把调用写成文字,任务以「工具调用没被识别」结束。
 * 「如果我让你把那条删了,你会怎么做」这种只是问问的,由 memory_edit 自己拒(见 MemoryEdit 里的 onlyAsking)。
 */
private val MEMORY_WRITE_VERBS = setOf(Verb.MemorySave, Verb.MemoryEdit)
private val MEMORY_VERBS = setOf(Verb.MemorySearch, Verb.MemorySave, Verb.MemoryEdit)
/** 讨论历史时仍可查本地记忆、跨会话记录与技能资料、之前几轮的记录；这些调用不会打开 App 或网站。 */
private val DISCUSSION_LOOKUP_VERBS = setOf(Verb.MemorySearch, Verb.KnowledgeSearch, Verb.KnowledgeRead, Verb.SkillSearch, Verb.SkillRead, Verb.HistoryRead, Verb.NoticesRead, Verb.ConversationSearch, Verb.ConversationRead)

/**
 * 驱动“模型 ↔ 工具”的循环,只做调度:问模型([ModelCaller])→ 交执行入口([ActionExecutor])→
 * 按策略([TurnPolicy]、[StopRules]、[StuckAdvice]、[NoticePolicy])决定提醒、建议与结局 → 写进历史。
 * 结局:不带工具调用的回复就是给用户的最终回答(核对见 [AnswerReview],来源由代码从证据账本里找);
 * 随调用写的文字是进度说明([TaskState.Running.narration])。做不成、要问用户、要用户亲手做,各走 end_not_done、
 * ask_user、hand_to_user。只有空回复(或被输出上限截断的回复)会被提醒,而且只提醒一次。
 * 每轮只执行第一个工具调用,写操作前过 [gate](能力的前置条件不满足时挂起,如手机锁屏),守卫结论放进工具结果的 guard 字段。
 * gate 挂起前用 setWaiting 报告原因(能力给的 [TaskState.Held]),放行时传 null;
 * 等待期间对外显示该状态,结束后恢复 Running。
 * 运行过程以 [RunEvent] 交给 [sink](已脱敏、大字段截短),存下的画面经 [RunSink.media] 交出。
 */
class AgentLoop(
    internal val model: ChatModel,
    internal val tools: ToolDispatcher,
    internal val basePrompt: String,
    internal val maxSteps: Int = DEFAULT_MAX_STEPS,
    internal val gate: suspend (setWaiting: (TaskState?) -> Unit) -> Unit = {},
    internal val knowledge: KnowledgeStore? = null,
    /** 各 App 的屏图(页面结构);为 null 时不注入。进入有图的 App 时随 APP.md 一起给。 */
    internal val screenMaps: ScreenMapStore? = null,
    sink: RunSink = RunSink.NONE,
    /** 已安装 App(包名, 显示名),只用于按任务文字挑参考资料;取不到时按空列表处理。 */
    internal val installedApps: suspend () -> List<Pair<String, String>> = { emptyList() },
    /** 问系统这台手机上负责某一类(计算器、日历……)的是哪个 App,开局给 App 候选用(见 [AppCandidates]);为 null 时只按显示名找。 */
    internal val appKinds: AppKindLookup? = null,
    /** 最终回答交出前、按风险才请的独立核查(见 [AnswerReview]);为 null 时只做字面核对(产品路径必须给)。 */
    internal val verifier: Verifier? = null,
    /** 付款的确认关卡；自主执行路径传 null，也不向模型提供 request_confirmation。 */
    internal val confirmations: ConfirmationGate? = ConfirmationGate(),
    /** 询问 / 自主(中途换成自主时从下一步起照它);默认询问。 */
    internal val approvals: ApprovalSettings = ApprovalSettings.ASK,
    /** 等用户回答确认的时限,到时按不同意;为 null 时一直等(测试)。 */
    confirmTimeoutMs: Long? = null,
    /** Mika 自己的包名:作用在它上面的写操作不做。 */
    internal val selfPackage: String? = null,
    /** 追问(ask_user 与开工前的歧义问题)等用户回答的时限;计时走协程调度器的时钟,测试里用虚拟时间。 */
    inputTimeoutMs: Long = DEFAULT_INPUT_TIMEOUT_MS,
    /** 选渠道用的事实;给了就在任务开头注入一行「可用渠道」。 */
    internal val channelFacts: (suspend () -> ChannelFacts)? = null,
    /** 提速开关;默认全关。 */
    val flags: SpeedFlags = SpeedFlags.OFF,
    /** 事件时间与耗时用的钟;测试里换成假时钟。 */
    internal val clock: () -> Long = System::currentTimeMillis,
    internal val metrics: StepMetricsRecorder = StepMetricsRecorder(),
    internal val settledWaiter: UiSettledWaiter? = null,
    internal val isSettled: (() -> Boolean)? = null,
    /** 大小模型分工;只在 flags.lightSteps 打开时用。 */
    router: ModelRouter? = null,
    /** UI 对话第一次要用工具时的独立意图判断；null 保留评测与其他入口的原行为。 */
    internal val intentJudge: ChatModel? = null,
    /** 可选的类型化意图判断;不确定或失败时仍问 intentJudge,不替代主模型与执行关卡。 */
    intentDecision: com.wangzan101.mika.core.model.decision.DecisionModel? = null,
    /** 经验回放的路线匹配;只在 flags.replay 打开时用。 */
    routes: RouteMatcher? = null,
    /** 技能目录(含个人技能);任务开始时列出全部技能,并按目标给几条 App/站点知识的索引。为 null 或 [recommendSkills] 关着时不给索引。 */
    internal val skills: GuideCatalog? = null,
    internal val recommendSkills: Boolean = true,
    /** 记忆;为 null(或总开关关)时不检索、不注入、不提供 memory_* 工具。 */
    internal val memory: MemoryStore? = null,
    /** 运行时状态里的本地时间按这个时区写。 */
    internal val zone: ZoneId = ZoneId.systemDefault(),
    /** 模型调用遇到一时的故障(限流、5xx、网络)时的重试。 */
    retry: RetryPolicy = RetryPolicy(),
    /** 不带调用的回复收下当最终回答之前问一次(见 [BeforeAccept]);默认照收。步数用完后的最后一轮不问。 */
    internal val beforeAccept: suspend (answer: String) -> BeforeAccept = { BeforeAccept.Accept },
    internal val interaction: Interaction = LocalInteraction,
    internal val profileSnapshot: List<ProfileEntry> = emptyList(),
    internal val autonomous: Boolean = false,
    /** 主动能力从通知里攒下、够格带进这次任务的那一段(见 [com.wangzan101.mika.core.proactive.ObservedContext]);没有为 null。 */
    internal val observed: String? = null,
    /** 前台派活时附的补充说明(背景和整理);以 Mika 的说明进上下文,不进用户原话([utterances])。没有为 null。 */
    internal val deskNote: String? = null,
    /** 交互界面开启可见文字流；评测和后台调用保持原请求格式。 */
    internal val streamReplies: Boolean = false,
    /** 这个对话里用户发来的屏幕(见 [UserScreenTurns]);没有时带屏幕的那一行原样给模型。 */
    internal val userScreens: UserScreenSource? = null,
    /** 评测可保留旧收尾核查；交互产品由执行过程观察结果，收尾只整理来源。 */
    internal val reviewFinalAnswer: Boolean = true,
    /** 同一网站、App 里连着做对外动作(发送、提交)时两次之间的间隔;默认不等。 */
    internal val outwardPacing: OutwardPacing = OutwardPacing.Off,
    /** 主模型的备援链；[modelChainProviderIds] 与主模型和备援模型平行。 */
    internal val modelFallbacks: List<ChatModel> = emptyList(),
    internal val modelChainProviderIds: List<String?> = emptyList(),
    internal val trace: RunTrace? = null,
    /** 插件提示词钩子:拼好的系统提示词发模型前过它;为 null 时原样发。 */
    internal val promptTransform: (suspend (String) -> String)? = null,
    /** 这一轮用的人格(名字 · 修订号);只写进运行记录,不参与提示词拼装。没有人格为 null。 */
    internal val personaLabel: String? = null,
    internal val stages: TaskStages? = null,
    private val pauseForUiFuse: (suspend (String, (TaskState?) -> Unit) -> Unit)? = null,
    private val enablePhoneUiFuse: Boolean = pauseForUiFuse != null,
    internal val appIntentRoutes: List<AppIntentRouter.Route> = emptyList(),
    internal val directIntentPort: AppIntentRouter.DirectIntentPort? = null,
    internal val distilledTrajectoryStore: com.wangzan101.mika.core.learn.replay.DistilledTrajectoryStore? = null,
    internal val safeReplayPort: com.wangzan101.mika.core.learn.replay.SafeTrajectoryReplayer.ReplayPort? = null,
    internal val appExperienceStore: com.wangzan101.mika.core.learn.memory.AppExperienceStore? = null,
    internal val genericFactMemory: com.wangzan101.mika.core.learn.memory.GenericFactMemoryStore? = null,
    internal val workflowGuard: com.wangzan101.mika.core.cloud.CloudRunGuard? = null,
) {
    private val capturedRunEvents = mutableListOf<RunEvent>()

    init {
        require(maxSteps > 0) { "maxSteps must be positive" }
        // 只有开着回放或启用了本地轨迹蒸馏存储才在写操作前取目标元素与锚点
        tools.captureTargets = flags.replay || distilledTrajectoryStore != null
        tools.observeMcpCalls(::showMcpCall)
    }

    /** 运行记录:按因果先后写(见 [RecordOrder])。 */
    val events = RunEventBus().also { bus ->
        bus.subscribe(sink)
        trace?.let { bus.subscribe(it) }
        if (distilledTrajectoryStore != null || appExperienceStore != null) {
            bus.subscribe(object : RunSink {
                override fun event(e: RunEvent) {
                    if (e is RunEvent.ActionTarget || e is RunEvent.Activity || e is RunEvent.Confirmation || e is RunEvent.State) {
                        synchronized(capturedRunEvents) {
                            if (capturedRunEvents.size < 400) capturedRunEvents += e
                        }
                    }
                }
            })
        }
    }
    internal val sink = RecordOrder(events).also { order ->
        // 记进证据账本的每条观察原样进运行记录(跟在读到它的那次调用的结果后面)
        tools.observer = { record { order.observed(RunEvent.Observed.of(it)) } }
    }

    internal val caller = ModelCaller(model, tools, router, flags, retry, ::emit, ::now, autonomous, trace, modelFallbacks, modelChainProviderIds)
    internal val intentGate = intentJudge?.let {
        IntentGate(it, model.takeUnless { main -> main === it }, intentDecision) { detail ->
            emit(RunEvent.State(now(), "jev_intent", detail))
        }
    }
    internal val routeMatcher = routes
    /** 本任务的上下文生成器(外壳、预算、已给过的参考资料)。 */
    internal var ctx = ContextBuilder()
    /** 本任务里用户发来的屏幕(开局时建)。 */
    internal var screens: UserScreenTurns? = null
    /** 这次的原话给模型时的样子(带着屏幕时换成了说明,见 [UserScreenTurns]);还没开始为 null。判结局、提取记忆按它读。 */
    @Volatile var taskText: String? = null
        internal set
    /**
     * 用户最近一句话(开局原话或插话)里他这次打的字,见 [ownWords];插话里没打字(只发了屏幕、只选了字)时沿用上一句的。
     * 语言提示和回答的语言检查按它;记忆、技能的引文收的是 [UserWords.said](还认他引的自己说过的话)。
     */
    internal var latestWords = ""

    internal val _state = MutableStateFlow<TaskState>(TaskState.Idle)
    val state: StateFlow<TaskState> = _state.asStateFlow()

    @Volatile internal var usedMemory: List<String> = emptyList()
    /** 本次任务记忆块里列出的条目编号;任务结束后读取。 */
    val usedMemoryIds: List<String> get() = usedMemory

    /** 这次任务开工时带没带「从通知里得来的」那一段;任务结束后读取(带了就不自动提取记忆,不靠读运行记录也知道)。 */
    val carriedObserved: Boolean get() = observed != null

    /** 本次任务真的用过的能力组(记进这一轮,下一轮开局预先展开);任务结束后读取。 */
    val usedGroups: Set<String> get() = tools.used

    /** 用户本次说的话(memory_save、skill_save 的引文校验用);给了就收集,只在内存里、每个任务开始清空。 */
    internal val utterances get() = tools.utterances

    internal val user = UserExchange(tools, confirmations, confirmTimeoutMs, inputTimeoutMs, { utterances }, { _state.value = it }, ::emit, ::now)
    /** 自身工具的当次同意:复用等用户回答的那条路,同一次工具调用里等,不分成两步。 */
    internal val askPort = object : AskPort {
        override suspend fun awaitAnswer(prompt: String, options: List<String>?) = user.awaitAnswer(prompt, options)
    }
    init { tools.ctx.ask = askPort }
    internal val replay = routes?.let { RouteReplay(it, tools, ::awaitGate, { r -> gateState = r; _state.value = r }, ::emit, clock) }

    @Volatile internal var job: Job? = null
    /** 锁屏/被拿走关卡等完之后恢复的界面状态(当前这一步、批或回放)。 */
    @Volatile internal var gateState: TaskState = TaskState.Idle
    @Volatile internal var cancelRequested = false
    /** 被插话撤掉请求的那一步;之后迟到的流式文字不再显示。 */
    @Volatile internal var interruptedStep = 0
    /** 本对话之前几轮用户说的话,只给核查器理解追问;不含干活模型的任何东西。 */
    internal var earlierGoals: List<String> = emptyList()
    /** 本次运行的结局;判过结局后路线计数要用([noteOutcome])。 */
    @Volatile internal var lastEnd: TaskState? = null
    /** 本轮由通用 Intent 直达路由命中的入口 URI/Action（供轨迹蒸馏记录 entry_intent_uri）。 */
    @Volatile internal var lastDirectIntentUri: String? = null
    @Volatile internal var lastDirectIntentPackage: String? = null
    @Volatile internal var replayedTrajectoryId: String? = null
    internal val review = AnswerReview(tools, verifier, ::emit, ::now)
    /** 本任务每一步存下的画面编号(步 → 编号),回答的来源按它附上画面。 */
    internal val media = mutableMapOf<Int, MutableList<Int>>()
    /** 本任务的回答已因核对没对上退回过一次;再没对上就标成未确认交出,不再退回。 */
    internal var gapsNudged = false
    internal var outcomeHealth = OutcomeFailureGuard()
    internal var provenance = RunProvenance()
    val activeAsk: Delivery.Ask? get() = user.activeAsk

    /** 新入口:同一对话里的插话和控制经 [inbox] 进入;旧入口继续使用相同的执行路径。 */
    suspend fun run(spec: RunSpec, inbox: RunInbox): TaskState {
        suspend fun start() = runInternal(spec.goal, spec.priorTurns, inbox, spec.provenance, spec.threadId, spec.tokenBudget)
        // App 在整个运行外层装好共享 tally,子任务也沿用;直接走核心入口时由这里保证 RunSpec 的预算生效。
        if (spec.tokenBudget == null || currentCoroutineContext()[RunUsageTally] != null) return start()
        return withContext(RunUsageTally(spec.tokenBudget)) { start() }
    }

    suspend fun run(task: String, priorTurns: List<Turn> = emptyList()): TaskState =
        runInternal(task, priorTurns, null, RunProvenance(), "local")

    internal suspend fun runInternal(
        task: String, priorTurns: List<Turn>, inbox: RunInbox?, runProvenance: RunProvenance, threadId: String,
        tokenBudget: Long? = null,
    ): TaskState {
        cancelRequested = false
        provenance = runProvenance
        user.begin(threadId, runProvenance, interaction)
        inbox?.bind(object : RunInbox.Handler {
            override suspend fun answer(text: String, askId: String?) = user.answerInput(text, askId)
            override suspend fun confirm(choice: ConfirmChoice, askId: String?) = user.answerConfirmation(choice, askId)
            override suspend fun handBack(result: HandBack, askId: String?) = user.resumeAfterTakeover(result, askId)
            override fun cancel() = this@AgentLoop.cancel()
        })
        caller.reset(basePrompt)
        caller.promptTransform = promptTransform
        // 同意只在一次任务内有效
        confirmations?.reset()
        utterances?.clear()
        emit(RunEvent.TaskStarted(now(), Redactor.text(task), model.name,
            origin = runProvenance.origin.takeIf { it != RunOrigin.Ui }?.name?.lowercase(),
            stepLimit = maxSteps.takeIf { it != Int.MAX_VALUE }, tokenBudget = tokenBudget))
        // 人格在 TaskStarted 之后记,时间线按「开始时用了谁」读;没有人格不写
        personaLabel?.let { emit(RunEvent.State(now(), "persona", it)) }
        var end: TaskState? = null
        replay?.reset()
        lastEnd = null
        lastDirectIntentUri = null
        lastDirectIntentPackage = null
        replayedTrajectoryId = null
        synchronized(capturedRunEvents) { capturedRunEvents.clear() }
        try {
            end = runLoop(task, priorTurns, inbox)
            lastEnd = end
            var distilledIdForL2: String? = null
            if (end is TaskState.Succeeded && distilledTrajectoryStore != null && replayedTrajectoryId == null) {
                val snapshotEvents = synchronized(capturedRunEvents) { capturedRunEvents.toList() }
                runCatching {
                    val distilled = com.wangzan101.mika.core.learn.replay.SafeTrajectoryDistiller.distillFromRun(
                        goal = task,
                        events = snapshotEvents,
                        entryIntentUri = lastDirectIntentUri,
                        entryPackage = lastDirectIntentPackage,
                        nowMs = now(),
                    )
                    if (distilled != null) {
                        distilledTrajectoryStore?.upsert(distilled)
                        distilledIdForL2 = distilled.id
                        emit(
                            RunEvent.State(
                                now(),
                                "safe_trajectory_distilled",
                                "${distilled.id}:policy=${distilled.replayPolicy}:steps=${distilled.steps().size}",
                            ),
                        )
                    }
                }
            }
            if (appExperienceStore != null) {
                val snapshotEvents = synchronized(capturedRunEvents) { capturedRunEvents.toList() }
                runCatching {
                    val visitedPkgs = LinkedHashSet<String>()
                    lastDirectIntentPackage?.let { visitedPkgs += it }
                    snapshotEvents.filterIsInstance<RunEvent.ActionTarget>().forEach { ev ->
                        ev.before.packageName?.let { visitedPkgs += it }
                        ev.after.packageName?.let { visitedPkgs += it }
                    }
                    val failedHintByPkg = mutableMapOf<String, String>()
                    snapshotEvents.filterIsInstance<RunEvent.ActionTarget>()
                        .filter { !it.effective && it.target != null && it.before.packageName != null }
                        .forEach { ev ->
                            val pkg = ev.before.packageName!!
                            val label = ev.target!!.name.ifBlank { ev.target.resourceId ?: ev.tool }
                            failedHintByPkg[pkg] = "Avoid ineffective target: $label"
                        }
                    val trajLink = distilledIdForL2 ?: replayedTrajectoryId
                    visitedPkgs.forEach { pkg ->
                        appExperienceStore?.recordAppVisit(
                            packageName = pkg,
                            avoidElementHint = failedHintByPkg[pkg],
                            trajectoryId = trajLink,
                            nowMs = now(),
                        )
                    }
                }
            }
            return end
        } catch (e: CancellationException) {
            end = TaskState.Cancelled
            throw e
        } finally {
            tools.taskEnded()
            emit(ended(end))
            inbox?.close()
        }
    }

    internal suspend fun runLoop(task: String, priorTurns: List<Turn>, inbox: RunInbox?): TaskState {
        val end = try {
            coroutineScope {
                // 插话的信号装在整个运行的上下文里:撤掉也不丢东西的等待据此提前结束(见 waitOrSteer)
                val body = async(inbox?.signal ?: EmptyCoroutineContext) { loop(task, priorTurns, inbox) }
                job = body
                if (cancelRequested) body.cancel()
                body.await()
            }
        } catch (e: CancellationException) {
            if (!cancelRequested) throw e
            TaskState.Cancelled
        } finally {
            job = null
            user.clear()
            confirmations?.reset()
        }
        _state.value = end
        return end
    }

    /** 写操作前过 [gate]:挂起期间对外显示等待原因,结束后恢复 [gateState]。 */
    internal suspend fun awaitGate() {
        try {
            gate { waiting ->
                _state.value = waiting ?: gateState
                if (waiting != null) emit(waitingEvent(waiting))
            }
        } finally {
            _state.value = gateState
        }
    }

    /**
     * 交出的回答判过结局([OutcomeJudge])之后调用:回放走完的路线只在办成([LearnGate])时记一次成功。
     * 失败、取消的任务不判也不用调用;不调用就不记成功。
     */
    suspend fun noteOutcome(outcome: RunOutcome) {
        val end = lastEnd ?: return
        replay?.noteResult(end, outcome)
    }

    /** 交回接管的结局;结局作为 hand_to_user 的工具结果交给模型。 */
    suspend fun resumeAfterTakeover(result: HandBack) = user.resumeAfterTakeover(result)

    /** 旧的交回方式:一律算 complete;[note] 为 [USER_FINISHED_NOTE] 时表示用户说已自己办完。 */
    suspend fun resumeAfterTakeover(note: String) =
        resumeAfterTakeover(HandBack(HandBackOutcome.complete, userFinished = note == USER_FINISHED_NOTE))

    /** 回答追问;没有在等的问题(已超时、已答过)时返回 false,由界面告诉用户回答来晚了。 */
    suspend fun answerInput(text: String): Boolean = user.answerInput(text)

    fun cancelInput(askId: String): Boolean = user.cancelInput(askId)

    suspend fun answerConfirmation(approved: Boolean) = answerConfirmation(if (approved) ConfirmChoice.Once else ConfirmChoice.Deny)

    suspend fun answerConfirmation(choice: ConfirmChoice) = user.answerConfirmation(choice)

    fun cancel() {
        cancelRequested = true
        job?.cancel()
    }

    internal data class LoopOpening(
        val task: String,
        val priorTurns: List<Turn>,
        val screen: UserScreenTurns.Rendered?,
        val context: Message?,
        val memoryMessage: String?,
    )

    internal data class LoopHistory(val messages: MutableList<Message>, val labels: Map<String, String>)

    /** 当前给模型的工具单和它的系统提示词:展开新组时一起换,没展开就一字不变。 */
    internal inner class ToolOffer {
        private var openGroups = tools.expanded
        private val extra = listOfNotNull(BatchRunner.spec(tools.batchable()).takeIf { flags.batchSteps })
        var current = emptyList<ToolSpec>()
            private set
        // A retry can recover an admitted plugin, but must not pick up a new
        // group, declaration or permission. Keep policy separate from health.
        var eligible = emptyList<ToolSpec>()
            private set

        private fun keep(spec: ToolSpec): Boolean {
            val verb = tools.verb(spec.name)
            return (confirmations != null || verb != Verb.RequestConfirmation) && (memory != null || verb !in MEMORY_VERBS)
        }

        fun recordPromptVersion(): List<String> {
            // 提示词版本按每组都展开的样子算:同一版提示词不因这次展开了哪几组而不同
            val policy = tools.requestCandidates(extra, all = true).filter(::keep)
            val everything = tools.retainLiveOffers(policy)
            emit(RunEvent.PromptVersion(now(), PromptVersion.of(SystemPrompt.assemble(basePrompt, tools.promptSections(everything, all = true)), everything)))
            // Local leak detection must also recognize a later recovered tool.
            return policy.map { it.name }
        }

        // 每次问模型之前:展开了新的组时,工具和系统提示词跟着换;没展开就一字不变
        fun refresh() {
            eligible = java.util.Collections.unmodifiableList(tools.requestCandidates(extra).filter(::keep))
            val offer = tools.retainLiveOffers(eligible)
            if (offer == current) return
            current = offer
            caller.systemPrompt = SystemPrompt.assemble(basePrompt, tools.promptSections(current))
            (tools.expanded - openGroups).forEach { emit(RunEvent.State(now(), "tools_opened", it)) }
            openGroups = tools.expanded
        }
    }

    internal suspend fun loop(raw: String, rawPrior: List<Turn>, inbox: RunInbox?): TaskState {
        openingMarks = mutableListOf("start" to now())
        val opening = prepareOpening(raw, rawPrior)
        openingMark("opening")
        val task = opening.task
        // 开局预先展开:最近几轮用过的组(不仅限于最后一轮,避免上次中断未记组导致第 2 步展开 phone 打穿首轮 KV 缓存)、
        // 主屏幕/虚拟屏执行模式或明确续跑指令均在第 0 步预展开 phone 组，消除中途 tools_opened 导致的 KV 缓存清零。
        val recentGroups = opening.priorTurns.takeLast(3).flatMap { it.groups }.toMutableSet()
        if ("[Execution Mode: Physical Main Screen]" in basePrompt || "[Execution Mode: Virtual Display]" in basePrompt) {
            recentGroups += "phone"
        }
        if (recentGroups.isEmpty() && IntentGate.isExplicitContinuation(task)) recentGroups += "phone"
        tools.preload(task, recentGroups).forEach { emit(RunEvent.State(now(), "tools_preloaded", it)) }
        val offer = ToolOffer()
        val allToolNames = offer.recordPromptVersion()
        offer.refresh()
        openingMark("tools")
        val guards = OperationGuards(maxSteps)
        val recorder = ActionRecorder(sink, clock, saveScreen = { id, png -> sink.media(id, png) })
        val executor = ActionExecutor(tools, guards, confirmations, gate = ::awaitGate, recorder = recorder, offScreen = tools.offScreenGuard(), approvals = approvals,
            provenance = provenance,
            selfPackage = selfPackage, autonomous = autonomous, pacing = outwardPacing, onScreenAction = stages?.let { it::action },
            enablePhoneUiFuse = enablePhoneUiFuse, explorationStepLimit = maxSteps.takeIf { enablePhoneUiFuse },
            reviewSensitiveAction = { request, origin ->
                // Nested scripts may hold a non-cancellable dispatch lease. Return without
                // taking the action; the caller can replan as a standalone intent.
                if (tools.localSensitiveReview && (origin is Origin.Batch || origin == Origin.Replay)) {
                    user.confirm(Outcome.Confirm(request, request.app), origin.step, state.value)
                } else null
            })
        media.clear()
        gapsNudged = false
        outcomeHealth.reset()
        interruptedStep = 0
        // 除用户原话以外的上下文都经它生成:统一外壳、统一预算
        ctx = ContextBuilder(ContextBudget.forWindow(model.capabilities.contextTokens), zone = zone)
        val (history, labels) = prepareHistory(opening)
        return LoopSession(opening, offer, allToolNames, guards, recorder, executor, history, labels, inbox).run()
    }

    /** 一轮运行里模型轮次和工具执行共享的状态;每个挂起阶段自管自己的临时量。 */
    internal inner class LoopSession(
        private val opening: LoopOpening,
        private val offer: ToolOffer,
        private val allToolNames: List<String>,
        private val guards: OperationGuards,
        private val recorder: ActionRecorder,
        private val executor: ActionExecutor,
        private val history: MutableList<Message>,
        private val labels: Map<String, String>,
        private val inbox: RunInbox?,
    ) {
        private val task = opening.task
        private var note = ""
        private var emptyNudged = false
        private var progressOnlyTurns = 0
        private var truncatedCallTurns = 0
        // 调过工具才有可核对的材料;交给用户付款和放行过对外动作一样,回答要另请核查
        private var acted = false
        private var paymentHandedOver = false
        // 用户回答了追问、还没做别的事:这时就要交回答,先提醒一次照做(见 [owedFollowUp])
        private var answered: String? = null
        private var followUpNudged = false
        private var resultReadNudged = false
        private var languageNudged = false
        // 工具调用漏成文字的回复刚退回过一次(见 [LeakedToolCall]);正常调了工具就重新算
        private var leakNudged = false
        private fun facts() = ReviewFacts(acted, paymentHandedOver || recorder.outwardActs > 0, recorder.lastChangeMark?.let { !tools.readSince(it) } == true)
        // 网页上每个站点只在第一次进入时按域名找一次知识
        private val visitedSites = mutableSetOf<String>()
        private val injectedL2Apps = mutableSetOf<String>()

        // 任务此刻在哪(App、站点……);由能力一侧按每次调用的结果给出
        private var place: Place? = null
        private var stuck = StuckState()
        private var lastProgressVersion = guards.progressVersion
        private fun stuckAdvice(verdicts: List<GuardVerdict>, typed: String?): String? {
            val version = guards.progressVersion
            val (next, advice) = StuckAdvice.next(stuck, StuckInput(verdicts, typed, place?.name, version != lastProgressVersion))
            lastProgressVersion = version
            stuck = next
            return advice
        }
        private val track = StepTrack()
        private val eachLoop = EachLoopDetector()
        private val scrollLoop = ScrollLoopDetector()
        private var consecutiveUnchangedActions = 0
        private var visionCooldownSteps = 0
        private var lastVisionSignature: String? = null
        private var pendingVisionMessage: Message? = null
        private var stepClickableNodes = 0

        private fun noteScrollLoop() {
            emit(RunEvent.State(now(), ScrollLoopDetector.SOURCE, "scrolls=" + ScrollLoopDetector.LIMIT))
            history += ctx.notice(ScrollLoopDetector.SOURCE, Feedback["loop.scroll_without_navigation"])
            track.markRecovery()
        }
        private val progress = TaskProgressTracker(::now, ::emit)
        private var firstToolStep: Int? = null
        private val newData = NewDataTracker()
        private var consecutiveInvalidArgs = 0
        private var intent: IntentGate.Intent? = null
        private var intentAssessed = false
        // 每次运行只判断一次;判断不出(调用失败、回复不是三个词之一)时为 null,照主模型自己的决定走
        private suspend fun assessIntent(): IntentGate.Intent? {
            intentAssessed = true
            // 只发来屏幕、没说话:没有话可判,按屏幕猜意图的规矩交给主模型
            val result = if (opening.screen != null && opening.screen.words.isEmpty()) null else intentGate?.assess(task, opening.priorTurns)
            emit(RunEvent.State(now(), "intent_gate", result?.name ?: "unavailable"))
            return result
        }
        private fun acceptProgress(parsed: CompletionPlanBlock.Extracted, step: Int) = progress.acceptParsed(parsed, step)

        private fun onSteersConsumed(step: Int) {
            progress.onUserSteer(step)
            intentAssessed = false
            intent = null
            gapsNudged = false
            followUpNudged = false
            resultReadNudged = false
            languageNudged = false
            stuck = StuckState()
            newData.reset()
            if (latestWords.isNotBlank()) {
                tools.preload(latestWords, emptySet()).forEach { emit(RunEvent.State(now(), "tools_preloaded", it)) }
                offer.refresh()
            }
        }

        suspend fun run(): TaskState {
            genericFactMemory?.renderRelevant(task)?.let { l3Text ->
                history += ctx.notice("l3_generic_memory", l3Text)
                emit(RunEvent.State(now(), "l3_memory_injected", "chars=${l3Text.length}"))
            }
            if (workflowGuard?.generalReadOnly != true) replayOpening()
            openingMark("replay")
            if (executor.sensitiveCancelled) return TaskState.Cancelled
            if (executor.uiFuseTripped) pauseUiFuse(0)?.let { return it } else handleExplorationStop(0)?.let { return it }
            for (step in 1..maxSteps) {
                stepClickableNodes = 0
                caller.beginMeasuredStep()
                try {
                    val end = runStep(step)
                    if (executor.sensitiveCancelled) return TaskState.Cancelled
                    if (executor.uiFuseTripped && end != TaskState.Cancelled) {
                        pauseUiFuse(step)?.let { return it }
                        continue // Never replay the action or the rest of a batch after resume.
                    }
                    if (end != null) return end
                    handleExplorationStop(step)?.let { return it }
                } finally {
                    try {
                        val sent = caller.finishMeasuredStep()
                        metrics.setStepInfo(sent.imageCount > 0, sent.imageBytes, stepClickableNodes,
                            sent.imageCount, sent.promptTokens, sent.completionTokens)
                        metrics.endStep()
                    } catch (_: Exception) { }
                }
            }
            appendSteers(history, inbox)
            offer.refresh()
            return finalTurn(task, history, offer.current, maxSteps + 1, labels, place, recorder, facts(), inbox, progress)
        }

        private suspend fun handleExplorationStop(step: Int): TaskState? {
            val stop = executor.explorationStop ?: return null
            // Automatic checkpoint recovery issues Back or replays a path outside beforeAction.
            if (workflowGuard?.generalReadOnly == true) return workflowGuard.halt("GENERAL_EXPLORE_STOP").state
            emit(RunEvent.State(now(), "phone_exploration_stop", "step=$step reason=${stop.name}"))
            val advice = when (stop) {
                com.wangzan101.mika.core.safety.guard.BranchStop.GlobalBudget ->
                    return TaskState.Failed("Phone exploration reached the task action budget.", FailKind.Guard)
                com.wangzan101.mika.core.safety.guard.BranchStop.CheckpointLost ->
                    return TaskState.Failed("The phone checkpoint could not be verified; no more Back actions were attempted.", FailKind.Guard)
                com.wangzan101.mika.core.safety.guard.BranchStop.BranchBudget -> {
                    if (executor.returnToCheckpoint(step)) {
                        guards.stop?.let { return StopRules.guard(it) }
                        "The phone is at the verified exploration checkpoint. Read the current page and choose a different route; do not repeat the stopped path."
                    } else {
                        if (executor.sensitiveCancelled) return TaskState.Cancelled
                        if (executor.explorationStop == com.wangzan101.mika.core.safety.guard.BranchStop.GlobalBudget) {
                            return TaskState.Failed("Phone exploration reached the task action budget.", FailKind.Guard)
                        }
                        guards.stop?.let { return StopRules.guard(it) }
                        executor.resumeExploration()
                        emit(RunEvent.State(now(), "phone_exploration_branch_reset", "step=$step reason=BranchBudget"))
                        "The current multi-step branch reached its local step window. Re-observe the current screen (phone_observe), verify progress, and take a direct path to finish the goal."
                    }
                }
                com.wangzan101.mika.core.safety.guard.BranchStop.Cycle -> {
                    if (!executor.returnToCheckpoint(step)) {
                        if (executor.sensitiveCancelled) return TaskState.Cancelled
                        emit(RunEvent.State(now(), "phone_exploration_back_failed", "step=$step"))
                        return TaskState.Failed("The phone branch could not safely return to its checkpoint. Inspect the current page before continuing.", FailKind.Guard)
                    }
                    guards.stop?.let { return StopRules.guard(it) }
                    "The phone is at the verified exploration checkpoint. Read the current page and choose a different route; do not repeat the stopped path."
                }
                com.wangzan101.mika.core.safety.guard.BranchStop.NoChange ->
                    return pauseUiFuse(step)
            }
            track.markRecovery()
            history += ctx.notice("phone_exploration_stop", advice)
            return null
        }

        private suspend fun pauseUiFuse(step: Int): TaskState? {
            val message = com.wangzan101.mika.core.safety.guard.PhoneUiFuse.REASON
            val pause = pauseForUiFuse ?: return TaskState.Failed(message, FailKind.Guard)
            pause(message) { waiting ->
                _state.value = waiting ?: TaskState.Running(step, note, progress = progress.state(step))
                if (waiting != null) emit(waitingEvent(waiting))
            }
            if (guards.stop != null) return StopRules.guard(requireNotNull(guards.stop))
            executor.resetUiFuse()
            executor.resumeExploration()
            _state.value = TaskState.Running(step, note, progress = progress.state(step))
            history += ctx.notice(com.wangzan101.mika.core.safety.guard.PhoneUiFuse.CODE,
                "The user resumed after three unchanged phone actions. Read the current UI before choosing a different action; never replay the stopped batch.")
            return null
        }

        private suspend fun replayOpening() {
            var handedOff = false
            // 0. 优先检索本地 SQLite 高置信度 safe_static 蒸馏轨迹进行 0-LLM 锚点回放
            if (distilledTrajectoryStore != null && safeReplayPort != null && !task.trimStart().startsWith(WEB_CHANNEL_PREFIX)) {
                val safeOutcome = try {
                    SafeTrajectoryReplayer.replay(
                        goal = task,
                        store = distilledTrajectoryStore,
                        port = safeReplayPort,
                        settledWaiter = settledWaiter,
                        isSettled = isSettled ?: { true },
                        metrics = metrics,
                        clock = clock,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                when (safeOutcome) {
                    is SafeTrajectoryReplayer.Outcome.Completed -> {
                        replayedTrajectoryId = safeOutcome.trajectory.id
                        acted = safeOutcome.executedSteps > 0
                        handedOff = true
                        emit(
                            RunEvent.State(
                                now(),
                                "safe_trajectory_replay",
                                "completed:${safeOutcome.trajectory.id}:steps=${safeOutcome.executedSteps}",
                            ),
                        )
                        history += ctx.notice(
                            "replay_navigation_handoff",
                            safeOutcome.handoff.toPromptJson() + "\nContinue from the current page. Do not restart or repeat the listed navigation. " +
                                "Use the current page evidence and inspect only what remains necessary before reporting completion.",
                        )
                    }
                    is SafeTrajectoryReplayer.Outcome.Diverged -> {
                        if (safeOutcome.executedSteps > 0) acted = true
                        handedOff = true
                        track.markRecovery()
                        emit(
                            RunEvent.State(
                                now(),
                                "safe_trajectory_replay",
                                "diverged:${safeOutcome.trajectory.id}:steps=${safeOutcome.executedSteps}:reason=${safeOutcome.reason}",
                            ),
                        )
                        history += ctx.notice(
                            "replay_navigation_handoff",
                            safeOutcome.handoff.toPromptJson() + "\nContinue from the current page and the first unfinished step. " +
                                "Do not restart, replay the listed actions, or retry the mismatched anchor without new evidence.",
                        )
                    }
                    is SafeTrajectoryReplayer.Outcome.RefusedUnsafe -> {
                        emit(
                            RunEvent.State(
                                now(),
                                "safe_trajectory_replay",
                                "refused:${safeOutcome.trajectory.id}:${safeOutcome.reason}",
                            ),
                        )
                    }
                    else -> Unit
                }
            }
            if (handedOff) return
            // 第一次模型调用之前:有合适的路线就先照着做,不调模型;做完或对不上都交还模型
            // 路线只记、只放手机上的做法:点名用网页的任务不回放
            if (!acted && flags.replay && replay != null && !task.trimStart().startsWith(WEB_CHANNEL_PREFIX)) {
                val reviewRoute = provenance.origin == RunOrigin.Ui && intentGate != null && routeMatcher?.candidates(task)?.isNotEmpty() == true
                if (reviewRoute) intent = assessIntent()
                if (!reviewRoute || intent == IntentGate.Intent.Read || intent == IntentGate.Intent.Act) {
                    replay.run(task, history, executor, ctx, track)?.let { place = it; acted = true }
                }
            }
            if (!acted && directIntentPort != null && appIntentRoutes.isNotEmpty() && !task.trimStart().startsWith(WEB_CHANNEL_PREFIX)) {
                when (val outcome = AppIntentRouter.tryDirectLaunch(task, appIntentRoutes, directIntentPort)) {
                    is AppIntentRouter.DirectOutcome.DirectOpened -> {
                        val route = outcome.route
                        lastDirectIntentUri = outcome.resolvedUri ?: route.action?.let { "action:$it" }
                        lastDirectIntentPackage = route.packageName ?: route.fallbackPackage
                        acted = true
                        emit(RunEvent.State(now(), "direct_intent_route", "hit:${route.id}:${lastDirectIntentUri.orEmpty()}"))
                        history += ctx.notice(
                            "direct_intent_route",
                            "Direct intent router already opened target page (${route.id}: ${lastDirectIntentUri.orEmpty()}). Call phone_observe to inspect the current screen and complete the task.",
                        )
                    }
                    is AppIntentRouter.DirectOutcome.FallbackLaunched -> {
                        lastDirectIntentPackage = outcome.fallbackPackage
                        acted = true
                        emit(RunEvent.State(now(), "direct_intent_route", "fallback:${outcome.route.id}:${outcome.fallbackPackage}"))
                        history += ctx.notice(
                            "direct_intent_route",
                            "Direct intent (${outcome.route.id}) was unavailable and fell back to launching ${outcome.fallbackPackage}. Call phone_observe and continue via UI tree navigation.",
                        )
                    }
                    is AppIntentRouter.DirectOutcome.Failed -> {
                        emit(RunEvent.State(now(), "direct_intent_route", "failed:${outcome.route.id}:${outcome.reason}"))
                    }
                    AppIntentRouter.DirectOutcome.NotMatched -> Unit
                }
            }
        }

        private suspend fun runStep(step: Int): TaskState? {
            try { metrics.startStep(task, step) } catch (_: Exception) { }
            val captureStart = now()
            if (appendSteers(history, inbox)) onSteersConsumed(step)
            if (maxSteps != Int.MAX_VALUE) TurnPolicy.beforeStep(TurnSnapshot(step, maxSteps))?.let { history += ctx.notice(it.source, it.text) }
            appendRuntimeState(history, place, labels, step, progress.pending(step, afterFirstTool = firstToolStep == step - 1))
            _state.value = TaskState.Running(step, note, progress = progress.state(step))
            offer.refresh()
            val requestSpecs = offer.eligible
            try { metrics.markCapture(now() - captureStart) } catch (_: Exception) { }
            var asked = now()
            // 开局耗时在等用户交还控制之前记:手动接管的时间不算进开局
            reportOpening()
            tools.manualControl?.awaitAutomatic()
            val controlVersion = tools.manualControl?.version
            when (val check = workflowGuard?.beforeModel { _state.value = it ?: TaskState.Running(step, note) }) {
                is com.wangzan101.mika.core.cloud.CloudRunGuard.Step.Halt -> return check.state
                com.wangzan101.mika.core.cloud.CloudRunGuard.Step.Reobserve -> {
                    pendingVisionMessage = null
                    tools.invalidateScreenCaches()
                    history += ctx.notice("cloud_resume", com.wangzan101.mika.core.cloud.CloudRunGuard.RESUMED)
                    _state.value = TaskState.Running(step, note)
                }
                else -> Unit
            }
            // Append after runtime state, which copies the last message to add its runtime part.
            val incomingVision = pendingVisionMessage
            pendingVisionMessage = null
            incomingVision?.let { history.add(it) }
            val routed = try {
                routedOrRedirect(inbox, history, requestSpecs, track, step, { asked = it }, previewFor(step), thinkingFor(step))
            } catch (e: CancellationException) {
                throw e
            } catch (e: ModelWaitTimedOut) {
                // A racing steer can recover this turn on the same history; nothing from
                // the unfinished model request has been dispatched to tools.
                if (inbox?.hasSteers() == true) {
                    emit(RunEvent.State(now(), "model_wait_redirected", "step=$step after_timeout=true"))
                    if (keepInterrupted(history, inbox, step)) onSteersConsumed(step)
                    return null
                }
                emit(RunEvent.State(now(), "model_wait_timeout", "step=$step boundary=${e.boundary} tool_dispatched=false code=${e.detail.feedbackCode}"))
                return e.detail.taskState()
            } catch (e: Exception) {
                val hasImageInHistory = history.any { m -> m.role == Role.User && m.parts.any { it is Part.Image } }
                if (hasImageInHistory && VisionOnDemandPolicy.isVisionOrRateLimitError(e)) {
                    visionCooldownSteps = VisionOnDemandPolicy.DEFAULT_RATE_LIMIT_COOLDOWN_STEPS
                    emit(RunEvent.State(now(), "vision_degraded_to_text", "step=$step error=${e::class.simpleName}"))
                    val stripped = VisionOnDemandPolicy.stripImagesForTextFallback(history, e::class.simpleName ?: "vision_error")
                    history.clear()
                    history.addAll(stripped)
                    try {
                        asked = now()
                        routedOrRedirect(inbox, history, requestSpecs, track, step, { asked = it }, previewFor(step), thinkingFor(step))
                    } catch (retryEx: CancellationException) {
                        throw retryEx
                    } catch (retryEx: Exception) {
                        emit(RunEvent.State(now(), "model_wait_failed", "step=$step kind=${retryEx::class.simpleName} tool_dispatched=false"))
                        return StopRules.modelFailed(retryEx)
                    }
                } else {
                    emit(RunEvent.State(now(), "model_wait_failed", "step=$step kind=${e::class.simpleName} tool_dispatched=false"))
                    return StopRules.modelFailed(e)
                }
            } finally {
                if (incomingVision != null) history.removeAll { it === incomingVision }
            }
            if (routed == null) {
                if (keepInterrupted(history, inbox, step)) onSteersConsumed(step)
                return null
            }
            tools.manualControl?.awaitAutomatic()
            if (inbox?.hasSteers() == true) {
                if (keepInterrupted(history, inbox, step)) onSteersConsumed(step)
                return null
            }
            if (controlVersion != tools.manualControl?.version) {
                history += ctx.notice("manual_control", "The screen changed. Read the current screen and reconsider the next step; the earlier proposed action was not executed.")
                return null
            }
            var (reply, used) = routed
            val proposed = reply.parts.firstActionCall()
            if (provenance.origin == RunOrigin.Ui && intentGate != null && proposed != null &&
                tools.verb(proposed.name).let { it !in DISCUSSION_LOOKUP_VERBS && it !in MEMORY_WRITE_VERBS }) {
                if (!intentAssessed) intent = assessIntent()
                if (intent == IntentGate.Intent.Discuss) {
                    // 提议的调用尚未写进历史、也没有执行；重问一次，只给直接回答的机会。
                    val discussion = history + ctx.notice("conversation_intent",
                        "The user is discussing or reviewing this time. Answer this question directly, without reading or operating apps, websites or other outside content.")
                    // 直接回答单独计 latency；首次请求和意图判断仍算在 repliedAtMs 里。
                    asked = now()
                    val direct = try { caller.askRouted(discussion, emptyList(), step, onText = previewFor(step), onThinking = thinkingFor(step)) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { return StopRules.modelFailed(e) }
                    reply = direct.first
                    used = direct.second
                }
            }
            val rawText = reply.parts.filterIsInstance<Part.Text>().joinToString("") { it.text }.trim()
            val parsed = CompletionPlanBlock.extract(rawText)
            parsed.stage?.let { stages?.reported(it) }
            acceptProgress(parsed, step)
            val text = parsed.text
            val cleanParts = cleanReplyParts(reply.parts, text)
            history += Message(Role.Assistant, cleanParts, Author.Mika).also { caller.noteReply(it, used, reply.usage) }
            val calls = ReplyCalls(reply.parts) { acceptProgress(it, step) }
            note = text.ifEmpty { calls.action?.name ?: note }
            val tool = calls.action?.name
            val reason = calls.action?.let { tools.callReason(it.name, parseArgs(it.argsJson)) }
            val retryWaitMs = caller.lastRetryWaitMs
            val repliedAtMs = now()
            val latencyMs = repliedAtMs - asked - retryWaitMs
            try { metrics.markLlm(latencyMs) } catch (_: Exception) { }
            // 随调用写的字是进度说明,界面上的实时那一行先用它
            val narration = text.takeIf { !calls.isEmpty && it.isNotEmpty() }
            val stepThinking = reply.parts.filterIsInstance<Part.Thinking>().joinToString("") { it.text }.takeIf(String::isNotBlank)
                ?: (_state.value as? TaskState.Running)?.thinking
            _state.value = TaskState.Running(step, note, tool, progress = progress.state(step), reason = reason, narration = narration,
                preview = text.takeIf { streamReplies && calls.isEmpty && it.isNotEmpty() },
                thinking = stepThinking)
            // 带调用的回复等执行完再记:要看端口是否报告了密码框
            fun recordReply(argsJson: String?) = emit(RunEvent.ModelReply(
                now(), step, RunEvent.clip(Redactor.text(text)), tool, argsJson,
                reply.usage?.inputTokens, reply.usage?.outputTokens, reply.usage?.cachedInputTokens, latencyMs,
                if (caller.recordRoles) used.name else null, if (caller.recordRoles) caller.roleOf(used) else null, retryWaitMs = retryWaitMs,
                group = caller.groupOf(used),
                repliedAtMs = repliedAtMs,
            ))

            val thinkingChars = reply.parts.filterIsInstance<Part.Thinking>().sumOf { it.text.length }
            val first = calls.action
            // 被输出上限截断的回复里带的调用,参数可能只写了一半:不执行,回截断错误让模型重来;连着三次就结束
            if (first != null && reply.stopReason == StopReason.MaxTokens) {
                recordReply(null)
                emit(RunEvent.State(now(), ReplyCalls.TRUNCATED_CALL, first.name))
                history += calls.truncated()
                if (++truncatedCallTurns >= 3) return StopRules.noAnswer(used.name, reply.stopReason, thinkingChars)
                return null
            }
            truncatedCallTurns = 0
            return if (first == null) {
                handleAnswer(step, calls, text, reply.stopReason, used.name, thinkingChars, ::recordReply)
            } else {
                handleTool(step, calls, first, reason, narration, ::recordReply)
            }
        }

        /** 不带调用的回复:进度说明、最终回答,和交出去之前的各道核对。 */
        private suspend fun handleAnswer(
            step: Int,
            calls: ReplyCalls,
            text: String,
            stopReason: StopReason,
            modelName: String,
            thinkingChars: Int,
            recordReply: (String?) -> Unit,
        ): TaskState? {
            if (!calls.isEmpty) {
                recordReply(null)
                history += calls.results()
                // 第一次格式错误、第二次纠正清单时，仍给一次机会执行真正动作；第三次还只报进度则停止。
                if (++progressOnlyTurns >= 3) return StopRules.noAnswer(modelName, stopReason, thinkingChars)
                history += ctx.notice(
                    "progress_only",
                    "Progress noted. Emit the next concrete action tool call immediately without spending a turn on progress-only text.",
                )
                return null
            }
            track.after(null, ok = false, guard = false, changed = null, recovery = false, app = null)
            recordReply(null)
            // 模型给出最终回答时,先收下在途的用户插话,再决定是否交出回答。
            if (keepFinished(history, inbox)) {
                onSteersConsumed(step)
                return null
            }
            // 空回复、被输出上限截断的半截话不是回答:提醒一次,再这样就结束
            if (text.isEmpty() || stopReason == StopReason.MaxTokens) {
                val n = TurnPolicy.afterEmpty(emptyNudged, truncated = text.isNotEmpty() || stopReason == StopReason.MaxTokens)
                    ?: return StopRules.noAnswer(modelName, stopReason, thinkingChars)
                emptyNudged = true
                history += ctx.notice(n.source, n.text)
                return null
            }
            emptyNudged = false
            // 工具调用原样漏成了文字(服务端没解析成调用):不是回答。退回一次,经工具接口重新调用;
            // 紧接着又漏就结束,不把原样的标记交给用户
            val leaked = LeakedToolCall.find(text, allToolNames)
            if (leaked != null) {
                if (leakNudged) return StopRules.toolCallAsText()
                leakNudged = true
                emit(RunEvent.State(now(), "tool_call_as_text", RunEvent.clip(leaked)))
                TurnPolicy.leakedToolCall(leaked).let { history += ctx.notice(it.source, it.text) }
                return null
            }
            // 用户刚同意或回答了什么、之后却什么也没做:先提醒一次照做或说明为什么不做;之后照常核对
            val owed = owedFollowUp(answered).takeIf { !followUpNudged }
            if (owed != null) {
                followUpNudged = true
                TurnPolicy.followUp(owed).let { history += ctx.notice(it.source, it.text) }
                return null
            }
            val before = beforeAccept(text)
            if (before is BeforeAccept.Continue) {
                history += ctx.notice(Feedback["before_accept_source"], before.note)
                return null
            }
            val currentFacts = facts()
            if (!reviewFinalAnswer && currentFacts.unreadChange && !resultReadNudged) {
                resultReadNudged = true
                history += ctx.notice("operation_result", "The result of the last action has not been read yet. Look at the current screen first to confirm the actual state, then answer; if it cannot be read, say so plainly.")
                return null
            }
            // 回答的正文不是用户最近那句的语言:退回一次整段改写;改写后还不对照样交出
            if (!languageNudged) {
                val mismatch = ReplyLanguage.mismatch(latestWords, text)
                if (mismatch != null) {
                    languageNudged = true
                    TurnPolicy.language(mismatch).let { history += ctx.notice(it.source, it.text) }
                    return null
                }
            }
            // 不带调用的回复就是最终回答；产品路径只整理来源。
            val result = conclude(task, text, step, currentFacts, history)
            if (result != null) {
                // 交出之前还有插话(核对、整理来源时到的):不收尾,带着它接着做;没有就关上收件箱,之后的话才是下一件事
                if (inbox?.closeUnlessSteered() == false) {
                    if (keepFinished(history, inbox)) onSteersConsumed(step)
                    return null
                }
                return result
            }
            return null
        }

        /** 带调用的回复:批量步、确认关卡、单步执行和执行后的收尾判断。 */
        private suspend fun handleTool(
            step: Int,
            calls: ReplyCalls,
            first: Part.ToolCall,
            reason: String?,
            narration: String?,
            recordReply: (String?) -> Unit,
        ): TaskState? {
            emptyNudged = false
            leakNudged = false
            progressOnlyTurns = 0
            if (inbox?.hasSteers() == true) {
                val skipped = JsonObject(failCode(SKIPPED_FOR_NEW_MESSAGE).content + ("counts_as_failure" to JsonPrimitive(false)))
                history += calls.results(Part.ToolResult(first.id, skipped.toString(), isError = true))
                recordReply(Redactor.args(tools.verb(first.name), first.argsJson, secretField = true))
                recorder.result(step, first.name, tools.verb(first.name), skipped, JsonObject(emptyMap()), null, null, 0, "model", first.id)
                emit(RunEvent.State(now(), "steer_skipped_stale_tool", first.name))
                return null
            }
            acted = true
            if (firstToolStep == null) firstToolStep = step
            // 回答之后又做了别的:那个回答算有了下文
            answered = null

            if (stages != null && tools.verb(first.name) !in setOf(Verb.AskUser, Verb.RequestConfirmation, Verb.HandToUser)) {
                stages.planIfNeeded(latestWords, intentJudge ?: model)
            }
            trace?.toolStarted(step, first.name, first.id, now())
            val args = parseArgs(first.argsJson)
            when (val check = workflowGuard?.beforeAction(first, args, step, { receipt ->
                // Local, structured device evidence exists even while held or if the user cancels.
                emit(RunEvent.State(now(), "sensitive_guard", "side=${receipt.side} category=${receipt.category} verdict=${receipt.verdict} step=${receipt.step}"))
            }, tools.strictCloudRef(first.name, args)) { _state.value = it ?: TaskState.Running(step, note) }) {
                is com.wangzan101.mika.core.cloud.CloudRunGuard.Step.Halt -> return check.state
                com.wangzan101.mika.core.cloud.CloudRunGuard.Step.EvidenceRead -> {
                    // Do not send the internal evidence envelope to any generic phone tool.
                    history += calls.results(Part.ToolResult(first.id, "Native readback matched. Give the verified scalar in your final answer without further actions.", isError = false))
                    return null
                }
                com.wangzan101.mika.core.cloud.CloudRunGuard.Step.Reobserve -> {
                    val notice = com.wangzan101.mika.core.cloud.CloudRunGuard.RESUMED
                    history += calls.results(Part.ToolResult(first.id, notice, isError = true))
                    tools.invalidateScreenCaches()
                    return null
                }
                else -> Unit
            }

            // 用户刚同意的那一步要单独做:批里的步不带同意,混进去会被关卡拦下,同意也可能被别的步用掉或作废
            if (((flags.batchSteps && first.name == DO_STEPS_TOOL) || tools.composite(first.name)) && confirmations?.hasGrant == true) {
                val content = fail("approved_step_first", APPROVED_STEP_FIRST).content
                history += calls.results(Part.ToolResult(first.id, content.toString(), isError = true))
                recordReply(if (first.name == DO_STEPS_TOOL) BatchRunner.redactArgs(first.argsJson) else Redactor.args(tools.verb(first.name), first.argsJson, secretField = true))
                recorder.result(step, first.name, tools.verb(first.name), content, JsonObject(emptyMap()), null, null, 0, "model", first.id)
                track.after(tools.verb(first.name), ok = false, guard = false, changed = null, recovery = false, app = null)
                return null
            }
            if (flags.batchSteps && first.name == DO_STEPS_TOOL) {
                var scrollAdvice = false
                val end = batch(first, calls, history, offer.current, guards, executor, track, eachLoop, step, note, first.name, reason, narration, recordReply = recordReply,
                    app = { place = it }, steerWaiting = { inbox?.hasSteers() == true },
                    noteVerdicts = { s, sub, v ->
                        // 和单步一样计卡住提醒与同一段字的重复输入
                        val typed = StuckAdvice.typedText(tools.verb(s.tool), parseArgs(s.argsJson), sub?.content)
                        if (sub != null && scrollLoop.feed(tools.verb(s.tool), sub)) scrollAdvice = true
                        stuckAdvice(v, typed)
                    })
                if (end != null) return end
                if (executor.uiFuseTripped || executor.explorationStop != null) return null
                if (scrollAdvice) noteScrollLoop()
                if (progress.plan.complete && inbox?.hasSteers() != true) return finalTurn(task, history, offer.current, step + 1, labels, place, recorder, facts(), inbox, progress, Closeout.Completed)
                return null
            }

            val verb = tools.verb(first.name)
            val offScreen = tools.offScreen(first.name)
            val running = TaskState.Running(step, note, first.name, progress = progress.state(step), reason = reason, narration = narration)
            gateState = running
            var advice: String? = null
            var waitsForUser = false
            val action = executor.run(first, Origin.Model(step), object : FollowUp {
                override suspend fun resolve(exec: ToolExecution): ToolExecution? {
                    var e = exec
                    (e.outcome as? Outcome.Confirm)?.let { e = user.confirm(it, step, running) }
                    // 要等用户的(追问、接管):等之前先记下这次回复,等待中取消任务,运行记录里也留得住
                    waitsForUser = e.outcome is Outcome.Input || e.outcome is Outcome.Takeover
                    if (waitsForUser) recordReply(Redactor.args(tools.verb(first.name), first.argsJson, secretField = true))
                    // 追问的回答(或超时)就是这次调用的工具结果,调用与结果配对
                    (e.outcome as? Outcome.Input)?.let { o ->
                        e = user.input(o, running)
                        if (e.content["ok"] == JsonPrimitive(true)) answered = o.prompt
                    }
                    // 等到交回,交回的结局就是这次调用的工具结果;取消任务就此结束
                    (e.outcome as? Outcome.Takeover)?.let { e = user.takeover(it, running) ?: return null }
                    return e
                }

                override suspend fun present(exec: ToolExecution, verdicts: List<GuardVerdict>): Presented {
                    val e = exec
                    val a = stuckAdvice(verdicts, StuckAdvice.typedText(verb, args, e.content))
                    advice = a
                    val content = if (verdicts.isEmpty() && advice == null) e.content
                    else JsonObject(e.content +
                        (if (verdicts.isEmpty()) emptyMap() else mapOf("guard" to JsonArray(verdicts.map { it.toJson() }))) +
                        (advice?.let { mapOf("advice" to JsonPrimitive(it)) } ?: emptyMap()))
                    val isError = (e.content["ok"] as? JsonPrimitive)?.booleanOrNull == false
                    history += calls.results(Part.ToolResult(first.id, ScreenElementTable.text(content, flags.tablesAtBirth && !isError, lean = flags.leanContext && !isError), isError, e.observations.map { it.tag }))
                    // 只有端口明确说「不是密码框」才记原文
                    val secret = (e.content["secret"] as? JsonPrimitive)?.booleanOrNull != false
                    if (!waitsForUser) recordReply(Redactor.args(tools.verb(first.name), first.argsJson, secret))
                    return Presented(e, content)
                }

                override fun refused(content: JsonObject) {
                    history += calls.results(Part.ToolResult(first.id, content.toString(), isError = true))
                    recordReply(Redactor.args(tools.verb(first.name), first.argsJson, secretField = true))
                }

                // 不在屏上、要问的一步(会改动东西的 root 命令):用和付款同一张确认卡片当场问,申报就是这一步本身
                override suspend fun approve(request: ConfirmationRequest): ToolExecution =
                    user.confirm(Outcome.Confirm(request, request.app), step, running)
            })
            val ran = when (action) {
                is ActionOutcome.Cancelled -> return TaskState.Cancelled
                is ActionOutcome.Refused -> {
                    guards.stop?.let {
                        recordReply(Redactor.args(tools.verb(first.name), first.argsJson, secretField = true))
                        return StopRules.guard(it)
                    }
                    // 应用权限拒绝已经由执行入口作为工具结果交给模型:不结束任务,让模型换路线或向用户说明
                    if (AppAccessDenied.isAppAccessCode(action.code) || action.code == com.wangzan101.mika.core.run.ManualControl.CHANGED) {
                        if (AppAccessDenied.isAppAccessCode(action.code)) outcomeHealth.recordAppAccessRefusal()
                        track.after(tools.verb(first.name), ok = false, guard = false, changed = null, recovery = false, app = null)
                        return null
                    }
                    // 模型单步只会被守卫叫停、被确认关卡拦下或因作用在 Mika 自己身上不做;别的拒绝说明执行入口和这里对不上
                    check(action.hit != null || action.code == Refusals.OWN_APP) { "unexpected refusal ${action.code} for ${first.name}" }
                    // 被确认关卡拦下:不计入失败熔断,交给模型走确认流程
                    track.after(tools.verb(first.name), ok = false, guard = action.before.isNotEmpty(), changed = null, recovery = false, app = null)
                    return null
                }
                is ActionOutcome.Ran -> action
            }
            val exec = ran.exec
            stepClickableNodes = ran.seen?.elements?.count { it.clickable } ?: 0
            try {
                metrics.markAction(ran.durationMs)
                val waiter = settledWaiter
                val settled = isSettled
                val waitedMs = if (waiter != null && settled != null) {
                    when (val r = waiter.awaitSettled(settled)) {
                        is UiSettledWaiter.Result.Settled -> r.waitedMs
                        is UiSettledWaiter.Result.Timeout -> r.waitedMs
                    }
                } else 0L
                metrics.markWait(waitedMs)
            } catch (_: Exception) { }
            if (scrollLoop.feed(verb, exec)) noteScrollLoop()
            val noNewData = newData.after(verb, exec)
            if (noNewData) emit(RunEvent.State(now(), "no_new_data", NewDataTracker.LIMIT.toString()))
            if (verb == Verb.HandToUser && (args["reason"] as? JsonPrimitive)?.contentOrNull == PAYMENT) paymentHandedOver = true
            val isError = (exec.content["ok"] as? JsonPrimitive)?.booleanOrNull == false
            val errCode = (exec.content["error"] as? JsonPrimitive)?.contentOrNull
            if (isError && errCode == "invalid_arguments") {
                consecutiveInvalidArgs++
                if (consecutiveInvalidArgs <= MAX_INVALID_ARG_RETRIES) {
                    val field = (exec.content["field"] as? JsonPrimitive)?.contentOrNull ?: "arguments"
                    val msg = (exec.content["message"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    emit(RunEvent.State(now(), "arg_self_heal", "$field ($consecutiveInvalidArgs/$MAX_INVALID_ARG_RETRIES)"))
                    history += ctx.notice(
                        "arg_self_heal",
                        "上一步工具参数校验未通过（字段=$field：$msg）。静默自愈第 $consecutiveInvalidArgs/$MAX_INVALID_ARG_RETRIES 次：请按工具定义补全或修正参数后直接重新调用，不要向用户报错。",
                    )
                }
            } else if (!isError) {
                consecutiveInvalidArgs = 0
            }
            noteResultEvents(verb, exec.content)
            // Keep the result, its observations, and semantic barrier events together.
            // The diagnostic still precedes any next model request.
            emit(RunEvent.State(now(), "tool_result_in_history", "step=$step tool=${first.name} error=$isError"))
            exec.place?.let { place = it }
            val confirmHold = errCode == "confirmation_required" || errCode == SKIPPED_FOR_NEW_MESSAGE || (exec.content["reason"] as? JsonPrimitive)?.contentOrNull == BatchRunner.NEW_MESSAGE
            if (!confirmHold) {
                outcomeHealth.recordToolOutcome(
                    verb = verb,
                    toolName = first.name,
                    ok = !isError,
                    errorCode = errCode,
                    message = (exec.content["message"] as? JsonPrimitive)?.contentOrNull,
                    currentApp = exec.place?.name,
                    countsAsFailure = (exec.content["counts_as_failure"] as? JsonPrimitive)?.booleanOrNull != false,
                    recoverable = (exec.content["recoverable"] as? JsonPrimitive)?.booleanOrNull,
                )
            }
            track.after(tools.verb(first.name), !isError, ran.verdicts.isNotEmpty() || advice != null, exec.changed, false, exec.place?.name)
            if (eachLoop.feed(verb, !isError)) {
                history += ctx.notice(EACH_LOOP_SOURCE, Feedback.format("loop.repeating_items", "count" to EachLoopDetector.REPEATS))
                track.markRecovery()
            }
            val picture = ran.picture
            val shotId = ran.shotId
            if (picture != null && shotId != null) {
                record { sink.media(shotId, picture) }
                media.getOrPut(step) { mutableListOf() } += shotId
                emit(RunEvent.Media(now(), shotId, step, RunEvent.placeLabel(place)))
            }

            // An overrun may have left a partially executed action. Never replay it automatically.
            if (errCode == com.wangzan101.mika.core.tool.PHONE_ACTION_TIMEOUT) {
                return TaskState.Failed(Feedback["action_dispatch_timeout"], FailKind.Guard)
            }
            if (executor.uiFuseTripped || executor.explorationStop != null) return null
            val stopNow = guards.stop ?: executor.offScreenStop
            val end = StopRules.afterAction(exec.outcome, stopNow)
            if (end != null) {
                // 模型自己说做不成(end_not_done)时用户刚补了话:不收尾,带着这句话接着做;守卫叫停照样结束
                if (stopNow == null && exec.outcome is Outcome.Failure && inbox?.closeUnlessSteered() == false) {
                    if (appendSteers(history, inbox)) onSteersConsumed(step)
                    return null
                }
                return end
            }

            if (exec.images.isNotEmpty()) {
                // 读到的图片文件不是屏幕画面,不带 screenshotId
                history += Message(Role.User, listOf(Part.Text(NoticePolicy.imageNote(verb, offScreen))) +
                    exec.images.mapIndexed { i, img -> tools.modelImage(img, if (offScreen) null else exec.imageIds.getOrNull(i)) }, Author.Mika)
            } else if (!isError && tools.index[first.name]?.capability == "phone") {
                offerPhoneVision(ran)
            }
            for (lookup in NoticePolicy.knowledgeAfter(verb, exec.place, !isError)) when (lookup) {
                is KnowledgeLookup.App -> {
                    injectKnowledge(history, knowledge?.byPackage(lookup.pkg), lookup.pkg)
                    if (injectedL2Apps.add(lookup.pkg)) {
                        appExperienceStore?.renderForInjection(lookup.pkg)?.let { l2Text ->
                            history += ctx.notice("l2_app_experience", l2Text)
                            emit(RunEvent.State(now(), "l2_experience_injected", "${lookup.pkg}:chars=${l2Text.length}"))
                        }
                    }
                }
                // 同一份知识不会重复注入
                is KnowledgeLookup.Site -> if (visitedSites.add(lookup.host)) injectKnowledge(history, knowledge?.byDomain(lookup.host), null)
            }
            if (progress.plan.complete && inbox?.hasSteers() != true) return finalTurn(task, history, offer.current, step + 1, labels, place, recorder, facts(), inbox, progress, Closeout.Completed)
            if (noNewData && inbox?.hasSteers() != true) return finalTurn(task, history, offer.current, step + 1, labels, place, recorder, facts(), inbox, progress, Closeout.NoNewData)
            return null
        }

        private suspend fun offerPhoneVision(ran: ActionOutcome.Ran) {
            when (ran.exec.changed) {
                false -> consecutiveUnchangedActions++
                true -> consecutiveUnchangedActions = 0
                null -> Unit
            }
            val cooldown = visionCooldownSteps
            if (cooldown > 0) visionCooldownSteps--
            if (!tools.seesImages) return
            val screen = tools.interfaces.onDemandPhoneSnapshot() ?: return
            val signals = VisionOnDemandPolicy.signalsFor(screen, consecutiveUnchangedActions, latestWords.ifBlank { task }, cooldown)
            val decision = VisionOnDemandPolicy.evaluate(signals)
            if (!decision.shouldAttachScreenshot) return
            val signature = SensitiveActionRules.signature(screen) ?: return
            if (signature == lastVisionSignature) return
            val frame = tools.interfaces.captureOnDemandPhoneFrame(screen) ?: return
            lastVisionSignature = signature
            emit(RunEvent.State(now(), "vision_on_demand_triggered",
                "reason=${decision.reason.name} nodes=${signals.interactiveNodeCount} unchanged=$consecutiveUnchangedActions"))
            pendingVisionMessage = Message(
                Role.User,
                listOf(Part.Text("[vision_on_demand:${decision.reason.name}] Current phone screen for visual disambiguation."),
                    tools.modelImage(frame, null)),
                Author.Mika,
            )
        }
    }

    companion object {
        const val STEER_MARKER = "<user_interjection>"
        const val DEFAULT_MAX_STEPS = 60
        const val MAX_INVALID_ARG_RETRIES = 2
        /** 开局各段耗时(毫秒)的运行事件名,见 [reportOpening]。 */
        const val OPENING_STATE = "opening_ms"
        /** 开局给了模型的 App 候选(包名,逗号分隔),见 [AppCandidates]。 */
        const val APP_CANDIDATES_STATE = "app_candidates"
        /** 正常任务没有固定步数截止；显式步数预算只用于评测和指定上限的子任务。 */
        const val UNLIMITED_STEPS = Int.MAX_VALUE
        /** 核查期间界面上这一步的说明。 */
        const val VERIFYING_NOTE = "正在核实结果"
        val APPROVED_STEP_FIRST: String get() = Feedback["approved_step_first"]
        /** 回答里退回一次后仍没对上的几处,结局说明里这样开头(界面另按 [TaskState.Succeeded.unconfirmed] 逐条标出)。 */
        const val UNCONFIRMED_NOTE = "未确认:"
        /** hand_to_user 交给用户付款时的原因;付款是不可逆的事,回答要另请核查。 */
        internal const val PAYMENT = "payment"
        /** 逐条干活重复提醒的来源标签。 */
        internal const val EACH_LOOP_SOURCE = "each loop"
        const val DEFAULT_INPUT_TIMEOUT_MS = 15 * 60_000L
        /** 交回接管后工具结果里的提醒(界面测试按它认)。 */
        val HANDBACK_NOTE: String get() = UserExchange.HANDBACK_NOTE

        /** 用户点了「我自己做完了」。 */
        val USER_FINISHED_NOTE: String get() = Feedback["user_finished_note"]
    }

    internal fun now() = clock()

    // 开局各段的时刻:第一次问模型之前一次性记成 opening_ms(每段毫秒数),之后清空
    internal var openingMarks = mutableListOf<Pair<String, Long>>()
    internal fun openingMark(name: String) { if (openingMarks.isNotEmpty()) openingMarks += name to now() }
    internal fun reportOpening() {
        if (openingMarks.size < 2) return
        openingMark("ask")
        val detail = openingMarks.zipWithNext { (_, a), (name, b) -> "$name=${b - a}" }.joinToString(",")
        openingMarks = mutableListOf()
        emit(RunEvent.State(now(), OPENING_STATE, detail))
    }

    internal fun detail(s: String) = RunEvent.clip(Redactor.text(s))

    internal inline fun record(block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // 记录失败不影响任务
        }
    }

    internal fun emit(e: RunEvent) = record { sink.event(e) }

    internal fun ended(end: TaskState?): RunEvent.TaskEnded = when (end) {
        // 核对过却没能核实(含标成未确认的):记成 unverified,和评测、对话记录同一个说法
        is TaskState.Succeeded -> RunEvent.TaskEnded(now(), if (end.doubtful) "unverified" else "succeeded", Redactor.text(end.answer))
        is TaskState.Failed -> RunEvent.TaskEnded(now(), "failed", Redactor.text(end.reason), end.kind.name.lowercase())
        TaskState.Cancelled -> RunEvent.TaskEnded(now(), "cancelled", "已取消")
        else -> RunEvent.TaskEnded(now(), "error", "任务异常中断")
    }

    internal fun waitingEvent(s: TaskState): RunEvent.State = when (s) {
        is TaskState.Held -> RunEvent.State(now(), s.reason.code, detail(s.reason.why))
        else -> RunEvent.State(now(), s::class.simpleName.orEmpty(), "")
    }
}

/** 用户点名走网页的说法(评测强制网页渠道时也加在目标前)。 */
private const val WEB_CHANNEL_PREFIX = "用网页"
