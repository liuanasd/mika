package com.wangzan101.mika.task

import android.util.Log
import com.wangzan101.mika.BuildConfig
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.task.ConfirmationNotifier
import com.wangzan101.mika.core.agent.AgentLoop
import com.wangzan101.mika.core.agent.JudgedOutcome
import com.wangzan101.mika.core.agent.LearnGate
import com.wangzan101.mika.core.agent.OutcomeJudge
import com.wangzan101.mika.core.agent.RunOutcome
import com.wangzan101.mika.core.agent.StopSummary
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.agent.Turn
import com.wangzan101.mika.core.assembly.knownTools
import com.wangzan101.mika.core.learn.knowledge.AppKnowledgeDrafter
import com.wangzan101.mika.core.learn.knowledge.GuideCatalog
import com.wangzan101.mika.core.learn.knowledge.KnowledgeStore
import com.wangzan101.mika.core.learn.memory.MemoryExtractor
import com.wangzan101.mika.core.learn.memory.MemoryStore
import com.wangzan101.mika.core.learn.memory.MistakeReviewInput
import com.wangzan101.mika.core.learn.memory.TaskMemoryRecorder
import com.wangzan101.mika.core.learn.memory.UserUtterances
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.proactive.NoticeRuns
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.learn.replay.RouteRecorder
import com.wangzan101.mika.core.run.RunProvenance
import com.wangzan101.mika.core.learn.skills.SkillDrafter
import com.wangzan101.mika.core.tool.ToolDispatcher
import com.wangzan101.mika.core.tool.ToolIndex
import com.wangzan101.mika.memory.MemoryRuntime
import com.wangzan101.mika.knowledge.FileRouteStore
import com.wangzan101.mika.record.RunStore
import com.wangzan101.mika.settings.MemorySwitches
import com.wangzan101.mika.ui.ToolLabels
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.UUID

/** 学习相关的一组运行时依赖;由 execute 开局时拼好,收尾/学习阶段读它。 */
internal class LearnKit(
    val switches: MemorySwitches, val memory: MemoryStore?, val utterances: UserUtterances?, val dispatcher: ToolDispatcher,
    val agent: AgentLoop, val catalog: GuideCatalog, val knowledge: KnowledgeStore,
    val model: ChatModel, val light: ChatModel?, val runStore: RunStore?,
    val routesOn: Boolean, val priorTurns: List<Turn>,
)

/**
 * 收尾后的交代与学习(断点交代、停止交代、结局判定、记忆提取、路线记录)。原 TaskRun 里的对应函数整体搬到这里。
 * 需要读的 TaskRun 瞬时字段经 lambda 注入。
 */
internal class RunTeardown(
    private val service: TaskService,
    private val conversationId: String,
    private val goal: String,
    private val state: TaskRunState,
    private val kit: () -> LearnKit?,
    private val env: TaskEnvironment,
    private val memoryRuntime: MemoryRuntime,
    private val snapshot: () -> TaskModelSnapshot?,
    private val routeStore: com.wangzan101.mika.core.learn.replay.RouteStore,
    private val workflowAttemptId: () -> String?,
    private val noticeTainted: () -> Boolean,
    private val provenance: () -> RunProvenance,
    private val injectedMistakeIds: () -> List<String> = { emptyList() },
) {
    /** 真正失败后的断点交代:只按记录拼,不再请模型,也不把短失败原因改写成成功。 */
    suspend fun checkpointSummary(): String? {
        val k = kit()
        val runId = state._runId.value
        val recorded = withContext(Dispatchers.IO) {
            try {
                runId?.let { id -> k?.runStore?.events(id) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
        val events = recorded?.takeIf { StopSummary.worthSaying(it, null) } ?: synchronized(state.activityLog) { state.activityLog.toList() }
        if (!StopSummary.worthSaying(events, null)) return null
        val lang = com.wangzan101.mika.i18n.AppLanguage.resolved(service).tag
        val labels = ToolLabels(knownTools())
        return StopSummary.plain(k?.agent?.taskText ?: goal, events, null, labels::label, {
            ConfirmationNotifier.appLabel(service, it)
        }, language = lang)
    }

    /**
     * 用户停止之后:按这次已经做了的事写几行交代(见 [StopSummary]),只读运行记录,不再操作任何东西。
     * 轻量模型优先,没配用主模型;没模型、出错、超时就按记录直接拼。没什么可交代的为 null。
     */
    suspend fun stopSummary(draft: String?): String? {
        val k = kit()
        val runId = state._runId.value
        val recorded = withContext(Dispatchers.IO) { runId?.let { id -> runCatching { k?.runStore?.events(id) }.getOrNull() } }
        val events = recorded?.takeIf { e -> e.any { it is RunEvent.Activity } } ?: synchronized(state.activityLog) { state.activityLog.toList() }
        if (!StopSummary.worthSaying(events, draft)) return null
        // 还没完成装配就停下的也用开局快照，绝不在收尾时重读已经改变的设置。
        val (main, light) = if (k != null) k.model to k.light else snapshot()?.let { it.main to it.light } ?: (null to null)
        val lang = com.wangzan101.mika.i18n.AppLanguage.resolved(service).tag
        val labels = ToolLabels(knownTools())
        return StopSummary(light ?: main, main, language = lang).summarize(k?.agent?.taskText ?: goal, events, draft, labels::label) {
            ConfirmationNotifier.appLabel(service, it)
        }
    }

    /**
     * 结果交给用户之后调用(不拖慢、不改交出的回答):回答按用户的要求判结局([OutcomeJudge],轻量模型优先),
     * 记进运行记录和这一轮对话;只有办成的([LearnGate])才记路线、给回放的路线记成功。
     * 放弃、失败、取消的不判(结局已经清楚),返回 null;判不成是 [RunOutcome.Unknown]。
     */
    suspend fun settleOutcome(end: TaskState, conversations: ConversationStore): JudgedOutcome? {
        val k = kit() ?: return null
        if (end !is TaskState.Succeeded) return null
        val judged = OutcomeJudge(k.light ?: k.model, k.model).judge(k.agent.taskText ?: goal, end.answer, k.priorTurns)
        val runId = state._runId.value
        if (runId != null) withContext(Dispatchers.IO) {
            k.runStore?.append(runId, judged.event(System.currentTimeMillis()))
            if (BuildConfig.DEBUG) k.runStore?.mirrorToExternal(runId)
            runCatching { conversations.updateTurn(conversationId, runId) { it.copy(result = judged.outcome.wire) } }
                .onFailure { Log.w(TAG, "could not save run outcome", it) }
        }
        k.agent.noteOutcome(judged.outcome)
        // 只有办成的才记成路线;从落盘的运行事件里取
        if (workflowAttemptId() == null && runId != null && LearnGate.shouldSaveRoute(k.routesOn, end, judged.outcome, runId, goal)) k.runStore?.let { s ->
            saveRoute(goal, withContext(Dispatchers.IO) { s.events(runId) }, k.dispatcher.index)
        }
        return judged
    }

    /**
     * 结果通知发出之后调用:记下用到的个人技能的结果、提取记忆、起草技能,提示挂到这一轮的结果卡片上并存进对话。
     * 在进程级的作用域里跑,服务退出也不中断。
     */
    suspend fun learnAfter(end: TaskState, outcome: RunOutcome?, conversations: ConversationStore) {
        rememberTask()
        val k = kit() ?: return
        val runId = state._runId.value
        val verified = com.wangzan101.mika.core.learn.memory.VerifiedTaskEvidence.mayLearn(end, outcome) &&
            !noticeTainted() && !k.agent.carriedObserved
        val learning = RunLearning(
            k.switches, k.memory, memoryRuntime.skills(), k.catalog,
            extractor = k.memory?.let { MemoryExtractor(k.light ?: k.model) },
            drafter = SkillDrafter(k.model),
            appDrafter = AppKnowledgeDrafter(k.light ?: k.model),
            appDrafts = memoryRuntime.appKnowledge(),
            screenMaps = memoryRuntime.screenMaps(),
            ids = { UUID.randomUUID().toString() },
            autoApprove = env.evalHooks.autoApproveSkillDrafts,
            yieldToForeground = { while (service.hasActiveRuns()) delay(500) },
            behaviorSynthesizer = com.wangzan101.mika.core.learn.skills.BehaviorSkillSynthesizer(
                model = k.light ?: k.model,
                store = com.wangzan101.mika.core.learn.skills.BehaviorEpisodeStore(
                    java.io.File(service.filesDir, "skills/behavior-episodes.json"),
                ),
            ),
        )
        val notes = learning.learn(RunAftermath(
            conversationId, runId, k.agent.taskText ?: goal, end, k.utterances.takeIf { k.memory != null }?.all.orEmpty(), k.dispatcher.savedChanges, k.agent.usedMemoryIds,
            k.dispatcher.definitions().map { it.name }.toSet(), k.dispatcher.index,
            events = {
                withContext(Dispatchers.IO) {
                    val events = runId?.let { k.runStore?.events(it) }.orEmpty()
                    if (verified) {
                        runCatching { memoryRuntime.learnVerifiedSelectors(events) }
                            .onFailure { Log.w(TAG, "verified app map learning unavailable", it) }
                    }
                    events
                }
            },
            origin = provenance().origin,
            knowledge = k.knowledge,
            outcome = outcome ?: RunOutcome.Unknown,
            noticeTainted = noticeTainted() || k.agent.carriedObserved,
            userSteers = state._steers.value.filter { it.state == SteerState.Joined }.map { it.text },
        ))
        // Populate the encrypted runtime projection from authorized preferences only after the
        // async learning stage; startup rechecks the authoritative store (edits/forget included).
        if (verified) withContext(Dispatchers.IO) {
            runCatching { memoryRuntime.refreshStartupPreferences(conversationId) }
                .onFailure { Log.w(TAG, "startup preference projection unavailable", it) }
        }
        val summaryText = when (end) {
            is TaskState.Succeeded -> end.answer
            is TaskState.Failed -> end.reason
            else -> ""
        }
        val joinedSteers = state._steers.value.filter { it.state == SteerState.Joined }.map { it.text }
        val cleanUtterances = (listOf(goal) + k.utterances?.all.orEmpty() + joinedSteers)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (!noticeTainted() && !k.agent.carriedObserved && cleanUtterances.isNotEmpty()) {
            memoryRuntime.schedulePortraitDistill(
                conversationId = conversationId,
                userUtterances = cleanUtterances,
                finalSummary = summaryText,
                model = k.light ?: k.model,
                immediate = true,
                source = "task_teardown",
            )
        }
        if (!noticeTainted()) {
            val acts = synchronized(state.activityLog) { state.activityLog.filterIsInstance<RunEvent.Activity>() }
            val failedNotes = acts.filter { it.failed }.map { act ->
                listOfNotNull(act.label.takeIf { it.isNotBlank() }, act.effect?.takeIf { it.isNotBlank() }).joinToString(": ")
            }.filter { it.isNotBlank() }
            val retried = acts.zipWithNext().mapNotNull { (a, b) ->
                if (a.label == b.label && a.label.isNotBlank() && !a.label.contains("observe", true) && !a.label.contains("看屏幕")) a.label else null
            }
            val appName = acts.firstOrNull { !it.target.isNullOrBlank() && it.label.contains("open_app", true) }?.target
            memoryRuntime.scheduleMistakeReview(
                MistakeReviewInput(
                    goal = k.agent.taskText ?: goal,
                    appName = appName,
                    succeeded = end is TaskState.Succeeded && outcome != RunOutcome.Partial && outcome != RunOutcome.NotPossible,
                    partialOrMissed = outcome == RunOutcome.Partial,
                    finalSummary = summaryText,
                    failedToolNotes = failedNotes,
                    retriedTools = retried,
                    userSteers = joinedSteers,
                    injectedMistakeIds = injectedMistakeIds(),
                ),
            )
        }
        if (runId == null || notes.memoryNotes.isEmpty() && notes.usedMemory.isEmpty() && notes.skillNotes.isEmpty()) return
        memoryRuntime.publish(notes)
        withContext(Dispatchers.IO) {
            runCatching {
                conversations.updateTurn(conversationId, runId) { it.copy(memoryNotes = notes.memoryNotes, usedMemory = notes.usedMemory, skillNotes = notes.skillNotes) }
            }.onFailure { Log.w(TAG, "could not save memory notes", it) }
        }
    }

    /**
     * 任务结束之后:按这次运行的事件记一条跨会话摘要(不拖慢交付,失败不影响任务结局)。
     */
    private suspend fun rememberTask() {
        val runId = state._runId.value ?: return
        val settings = memoryRuntime.settings()
        if (!settings.switches.value.taskMemoryEnabled) return
        val events = withContext(Dispatchers.IO) { runCatching { kit()?.runStore?.events(runId) }.getOrNull() } ?: return
        val labels = ToolLabels(knownTools())
        val recorded = TaskMemoryRecorder.record(goal, events, System.currentTimeMillis(), UUID.randomUUID().toString(), labels::label) {
            ConfirmationNotifier.appLabel(service, it)
        } ?: return
        val task = NoticeRuns.summary(recorded, events, noticeTurnInContext = noticeTainted())
        withContext(Dispatchers.IO) {
            if (!settings.switches.value.taskMemoryEnabled) return@withContext
            runCatching { memoryRuntime.taskMemory().add(task) }
                .onFailure { Log.w(TAG, "task memory not saved", it) }
        }
    }

    /** 办成的运行记成路线并做离线轨迹蒸馏（去噪 + 槽位泛化），同步写入 SQLite 技能表与兼容路由库。 */
    private suspend fun saveRoute(goal: String, events: List<RunEvent>, tools: ToolIndex) = withContext(Dispatchers.IO) {
        runCatching {
            val rawRoute = RouteRecorder.record(goal, events, System.currentTimeMillis(), tools) ?: return@runCatching
            val distilled = com.wangzan101.mika.core.learn.replay.TrajectoryDistiller.distill(rawRoute).route
            val versions = distilled.packages.mapNotNull { p ->
                runCatching { service.packageManager.getPackageInfo(p, 0).versionName }.getOrNull()?.let { p to it }
            }.toMap()
            val finalRoute = distilled.copy(appVersions = versions)
            routeStore.putReplacing(finalRoute)
            runCatching { com.wangzan101.mika.skills.SqliteSkillStore.shared(service).putReplacing(finalRoute) }
        }.onFailure { Log.w(TAG, "route not saved", it) }
    }

    private companion object {
        const val TAG = "MikaTask"
    }
}
