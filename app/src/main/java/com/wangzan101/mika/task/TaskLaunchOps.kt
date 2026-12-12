package com.wangzan101.mika.task

import com.wangzan101.mika.i18n.AppLanguage
import com.wangzan101.mika.i18n.tr
import android.app.NotificationManager
import android.os.RemoteException
import android.util.Log
import android.widget.Toast
import com.wangzan101.mika.R
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.chat.ConversationTitler
import com.wangzan101.mika.memory.MemoryRuntime
import com.wangzan101.mika.core.model.ModelSession
import com.wangzan101.mika.core.agent.FailKind
import com.wangzan101.mika.core.agent.RunOutcome
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.trigger.ConditionOutcome
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Channel
import com.wangzan101.mika.core.run.DeliveryState
import com.wangzan101.mika.core.run.DeviceTaskAdmission
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.run.ExecutionMode
import com.wangzan101.mika.core.run.RunId
import com.wangzan101.mika.core.run.RunProvenance
import com.wangzan101.mika.core.run.RunOrigin
import com.wangzan101.mika.settings.FeatureFlags
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.collectLatest
import com.wangzan101.mika.pocket.LockTriggerPolicy
import com.wangzan101.mika.task.TaskService.Companion.ID_ATTENTION
import com.wangzan101.mika.task.TaskService.Companion.TAG
import com.wangzan101.mika.task.TaskService.Companion.SHELL_DIED
import com.wangzan101.mika.task.TaskService.Companion.start
import com.wangzan101.mika.task.TaskService.Companion.cancel
import com.wangzan101.mika.task.TaskService.Companion.answer
import com.wangzan101.mika.task.TaskService.Companion.describe

// 任务服务:新任务开始、命名对话与运行启动
/** 正在采集或暂停的示范里不开始任务，也不把排队项取走。 */
internal fun TaskService.teachingBlocks(): Boolean {
    val app = application as? com.wangzan101.mika.MikaApp ?: return false
    return app.teachReady && app.teach.blocksTasks()
}

/** A start rejected before a TaskRun exists still has to close its external owners. */
internal fun TaskService.finishRejectedStart(triggerKey: String?, mcpExternalId: String?) {
    val reason = tr(R.string.teach_blocked_task)
    triggerKey?.let { TriggerRuntime.actionFailed(this, it, reason) }
    mcpExternalId?.let {
        (application as com.wangzan101.mika.MikaApp).remoteTasks.ended(
            it, TaskState.Failed(reason, FailKind.Environment), emptyList(),
        )
    }
}

internal fun TaskService.begin(newGoal: String, requestedConversation: String?,
    provenance: RunProvenance = RunProvenance(), triggerKey: String? = null,
    triggerActionGoal: String? = null, triggerThreadId: String? = null, mcpExternalId: String? = null, messageId: String? = null,
    channelPeer: ChannelPeer? = null, channelMessageId: String? = null, triggerCondition: String? = null, workflowAttemptId: String? = null,
    brief: String? = null, preauthorizedCallNumber: String? = null, executionMode: ExecutionMode = ExecutionMode.VirtualDisplay,
    reservation: String? = null, requiresCloudClaim: Boolean = false) {
    if (pausedBlocks()) {
        finishPausedStart(provenance, triggerKey, mcpExternalId, workflowAttemptId, channelPeer, channelMessageId, followUp = null)
        return
    }
    if (teachingBlocks()) {
        finishRejectedStart(triggerKey, mcpExternalId)
        if (provenance.origin == RunOrigin.Ui) {
            android.widget.Toast.makeText(this, tr(R.string.teach_blocked_task), android.widget.Toast.LENGTH_LONG).show()
        }
        return
    }
    // 同一对话里正在执行或排队的任务收到新原话时，交给它的 Inbox(Mode A: 微信/渠道同样即时改道，不等当前任务跑完)。
    if (requestedConversation != null) {
        if (provenance.origin == RunOrigin.Channel && channelMessageId != null &&
            center.store.all().any { it.channelMessageId == channelMessageId && it.channelPeer == channelPeer }) {
            acknowledgeChannel(channelPeer, channelMessageId)
            return
        }
        val store = ConversationStore.shared(this)
        val existing = center.byConversation(requestedConversation)
            ?: if (provenance.origin == RunOrigin.Channel) {
                center.running().lastOrNull { store.deskParent(it.conversationId) == requestedConversation }
            } else null
        if (existing != null) {
            if (provenance.origin == RunOrigin.Ui && reservation == null && messageId != null) {
                existing.steer(newGoal, messageId)
                keepForeground()
                return
            }
            if (provenance.origin == RunOrigin.Channel) {
                if (existing.startReservationId != null) return // no authority to amend a cloud claim
                // 清理该会话下尚未开跑的过期渠道排队任务，保证最新一条消息为最高优先级基准。
                center.queued()
                    .filter { it.conversationId == existing.conversationId && it !== existing && it.provenance.origin == RunOrigin.Channel }
                    .forEach { stale -> if (center.cancelIfQueued(stale)) cancelQueued(stale) }
                val steerId = channelMessageId ?: messageId ?: java.util.UUID.randomUUID().toString()
                existing.steer(newGoal, steerId)
                notifyChannelSteered(channelPeer, steerId, existing)
                acknowledgeChannel(channelPeer, channelMessageId)
                keepForeground()
                return
            }
        }
    }
    // 插话到的时候那个任务已经收尾:作为这个对话的下一件事,不因服务还在收尾而丢掉。
    // 走同一个持久队列:即使对话刚好空着,也先写盘再认领和开始。
    if (messageId != null && requestedConversation != null) {
        val item = QueuedFollowUp(messageId, requestedConversation, newGoal, System.currentTimeMillis(), QueuedSource.Fallback,
            provenance = provenance, channelPeer = channelPeer, channelMessageId = channelMessageId)
        startFollowUp(item)
        keepForeground()
        return
    }
    if (triggerKey != null && center.runs().any { it.triggerWindowKey == triggerKey &&
            it.conditionCheck == (triggerActionGoal != null) }) {
        keepForeground()
        return
    }
    startNew(newGoal, requestedConversation, provenance, triggerKey, triggerActionGoal, triggerThreadId, mcpExternalId,
        triggerCondition = triggerCondition, channelPeer = channelPeer, channelMessageId = channelMessageId, workflowAttemptId = workflowAttemptId,
        brief = brief, preauthorizedCallNumber = preauthorizedCallNumber, executionMode = executionMode,
        reservation = reservation, requiresCloudClaim = requiresCloudClaim)
}

/**
 * 活任务检查之后的公共部分:建/排一个任务。[followUp] 是排队里取出来的项(或引导 fallback):
 * 运行真正 `markRunning` 时才结束它的持久排队生命周期;这个对话刚好又有任务时,tryStart 会在同一个锁里把它放回队列。
 */
internal fun cloudHandoffReason(code: String): String = when (code) {
    "DAILY_QUOTA_EXHAUSTED", "QUOTA_EXCEEDED" -> "今日免费额度已用完，明天会恢复。输入邀请码可以增加额度。"
    "DEVICE_BUSY" -> "此设备已有任务在执行或等候处理。"
    "NO_CLOUD_WORKFLOW", "GOAL_SCOPE_UNSUPPORTED" -> "当前不能安全执行这项需求。请具体说明想查询的应用和内容。"
    "DEVICE_NOT_ACTIVATED" -> "设备尚未连接云端，这次任务没有开始。"
    else -> "没能交给云端（$code），这次任务没有开始。"
}

internal fun TaskService.startNew(newGoal: String, requestedConversation: String?,
    provenance: RunProvenance = RunProvenance(), triggerKey: String? = null,
    triggerActionGoal: String? = null, triggerThreadId: String? = null, mcpExternalId: String? = null,
    followUp: QueuedFollowUp? = null, triggerCondition: String? = null,
    channelPeer: ChannelPeer? = null, channelMessageId: String? = null, workflowAttemptId: String? = null,
    brief: String? = null, preauthorizedCallNumber: String? = null, executionMode: ExecutionMode = ExecutionMode.VirtualDisplay,
    reservation: String? = null, requiresCloudClaim: Boolean = false) {
    val cloud = (application as com.wangzan101.mika.MikaApp).cloud
    if (!center.store.acceptsNewRuns) {
        // Do not hand off a possibly replayed goal, ACK an external channel,
        // or acquire a new phone seat when deduplication evidence was lost.
        if (reservation != null) TaskService.releaseStartReservation(reservation)
        triggerKey?.let { TriggerRuntime.interrupted(this, it, "run ledger unavailable") }
        if (provenance.origin == RunOrigin.Ui) Toast.makeText(this, tr(R.string.terminal_unavailable), Toast.LENGTH_LONG).show()
        return
    }
    // 全部交给云端：没有云端派单的发起不在手机本地执行，改为交给云端派单，由云端领单后带派单凭据启动。
    if (!cloud.hasAssignment(reservation)) {
        // A cloud-claim delivery is not a new user instruction, even if its one-shot reservation expired.
        if (requiresCloudClaim) return
        val goalForCloud = newGoal
        val queued = followUp
        scope.launch {
            val error = cloud.handOffToCloud(goalForCloud)
            if (queued != null) {
                // 已交给云端的后续消息从队列移除；没交出去的放回队列，等下次再试，不留在已取走状态。
                if (error == null) center.followUps.remove(queued.id) else center.followUps.add(queued)
            }
            if (error != null) {
                val reason = cloudHandoffReason(error)
                triggerKey?.let { TriggerRuntime.actionFailed(this@startNew, it, reason) }
                mcpExternalId?.let {
                    (application as com.wangzan101.mika.MikaApp).remoteTasks.ended(
                        it, TaskState.Failed(reason, FailKind.Environment), emptyList(),
                    )
                }
                if (provenance.origin == RunOrigin.Ui) withContext(Dispatchers.Main) {
                    Toast.makeText(this@startNew, reason, Toast.LENGTH_LONG).show()
                }
            }
        }
        return
    }
    if (pausedBlocks()) {
        finishPausedStart(provenance, triggerKey, mcpExternalId, workflowAttemptId, channelPeer, channelMessageId, followUp)
        return
    }
    if (teachingBlocks()) {
        finishRejectedStart(triggerKey, mcpExternalId)
        if (followUp != null) center.followUps.add(followUp)
        else if (provenance.origin == RunOrigin.Ui) {
            android.widget.Toast.makeText(this, tr(R.string.teach_blocked_task), android.widget.Toast.LENGTH_LONG).show()
        }
        return
    }
    // 任务总数到了上限时不丢:登记处让它排在后面,有任务收尾时放出来。
    val store = ConversationStore.shared(this)
    val conversationId = requestedConversation ?: store.activeOrLatestId(respectFresh = false) ?: store.newConversation()
    // 定时和电脑交来的任务不丢:这个对话还有任务时排在它后面
    val queueHere = provenance.origin == RunOrigin.Trigger || provenance.origin == RunOrigin.Mcp || provenance.origin == RunOrigin.Channel
    when (val r = center.tryStart(conversationId, newGoal, queueInConversation = queueHere,
        channelPeer = channelPeer, channelMessageId = channelMessageId, followUp = followUp, reservation = reservation)) {
        StartResult.DuplicateChannelMessage -> acknowledgeChannel(channelPeer, channelMessageId)
        StartResult.DuplicateFollowUp -> keepForeground()
        StartResult.AlreadyRunningInConversation -> keepForeground()
        StartResult.LedgerUnavailable -> {
            triggerKey?.let { TriggerRuntime.interrupted(this, it, "run ledger unavailable") }
            keepForeground()
        }
        StartResult.DeviceBusy -> {
            val app = application as com.wangzan101.mika.MikaApp
            val message = "${DeviceTaskAdmission.BUSY_CODE}：${DeviceTaskAdmission.BUSY_MESSAGE}"
            if (followUp != null) center.followUps.add(followUp)
            else if (provenance.origin == RunOrigin.Ui && workflowAttemptId == null) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            triggerKey?.let { TriggerRuntime.actionFailed(this, it, message) }
            mcpExternalId?.let { app.remoteTasks.ended(it, TaskState.Failed(message, FailKind.Environment), emptyList()) }
            workflowAttemptId?.let { scope.launch(Dispatchers.IO) { app.workflows.complete(it, false, "", DeviceTaskAdmission.BUSY_CODE) } }
            if (channelPeer != null && channelMessageId != null) scope.launch(start = CoroutineStart.UNDISPATCHED) {
                acknowledgeChannel(channelPeer, channelMessageId)
                outbox.deliver(channelFor(channelPeer), channelPeer,
                    Delivery.Notice("busy:$channelMessageId", channelPeer.threadId, message))
            }
            keepForeground()
        }
        is StartResult.Queued -> {
            nameConversation(store, conversationId, newGoal, provenance)
            r.run.provenance = provenance
            r.run.triggerWindowKey = triggerKey
            r.run.triggerActionGoal = triggerActionGoal
            r.run.triggerCondition = triggerCondition
            r.run.triggerThreadId = triggerThreadId
            r.run.preauthorizedCallNumber = preauthorizedCallNumber
            if (triggerKey != null) center.store.get(com.wangzan101.mika.core.run.RunId(r.run.key))?.let {
                center.store.save(it.copy(triggerWindowKey = triggerKey, userText = triggerCondition))
            }
            r.run.mcpExternalId = mcpExternalId
            r.run.workflowAttemptId = workflowAttemptId
            r.run.brief = brief
            r.run.executionMode = executionMode
            r.run.channelPeer = channelPeer
            r.run.channelMessageId = channelMessageId
            acceptChannel(r.run)
            acknowledgeChannel(channelPeer, channelMessageId)
            taskState._busy.value = true
            taskState._conversationId.value = conversationId
            // 先登记再显示:界面收到它的状态时,任务列表里已经有它(对话、原话)
            publishRuns()
            // 清空成功标准、运行编号,显示排队
            if (center.running().none { it.conversationId == conversationId }) r.run.show()
            r.run.queue(r.position)
            keepForeground()
        }
        is StartResult.Started -> {
            nameConversation(store, conversationId, newGoal, provenance)
            taskState._busy.value = true
            taskState._conversationId.value = conversationId
            // 清空成功标准、运行编号,状态置为「正在准备」
            val run = r.run
            run.startReservationId = reservation
            run.provenance = provenance
            run.triggerWindowKey = triggerKey
            run.triggerActionGoal = triggerActionGoal
            run.triggerCondition = triggerCondition
            run.triggerThreadId = triggerThreadId
            run.preauthorizedCallNumber = preauthorizedCallNumber
            if (triggerKey != null) center.store.get(com.wangzan101.mika.core.run.RunId(run.key))?.let {
                center.store.save(it.copy(triggerWindowKey = triggerKey, userText = triggerCondition))
            }
            run.mcpExternalId = mcpExternalId
            run.workflowAttemptId = workflowAttemptId
            run.brief = brief
            run.executionMode = executionMode
            run.channelPeer = channelPeer
            run.channelMessageId = channelMessageId
            acceptChannel(run)
            acknowledgeChannel(channelPeer, channelMessageId)
            taskState.beginBannerRun(newGoal, executionMode)
            // 先登记再显示:界面收到它的状态时,任务列表里已经有它(对话、原话)
            publishRuns()
            run.show()
            try {
                val fg = foreground
                if (fg != null && fg !== run && fg in center.running()) keepForeground()
                else {
                    foreground = run
                    startInForeground(run, progressNotification(run, run.state.value))
                }
                launch(run, store)
            } catch (failure: Exception) {
                if (run.job == null) {
                    val reason = tr(R.string.task_error, failure.message ?: failure::class.simpleName)
                    run.end(TaskState.Failed(reason, FailKind.Environment))
                    if (foreground === run) foreground = null
                    discardUnfinishedRun(run)
                    triggerKey?.let { TriggerRuntime.actionFailed(this, it, reason) }
                    mcpExternalId?.let {
                        (application as com.wangzan101.mika.MikaApp).remoteTasks.ended(it,
                            TaskState.Failed(reason, FailKind.Environment), emptyList())
                    }
                }
                Log.w(TAG, "Could not launch registered task", failure)
            }
        }
    }
}

/** 用户(或电脑)在新对话里交来的第一句话:后台请模型起一个标题记下(只起一次,起不出来就不记)。 */
internal fun TaskService.nameConversation(store: ConversationStore, id: String, first: String, provenance: RunProvenance) {
    if (provenance.origin != RunOrigin.Ui && provenance.origin != RunOrigin.Mcp && provenance.origin != RunOrigin.Channel) return
    scope.launch(Dispatchers.IO + store.meter(id)) {
        runCatching {
            val env = TaskEnvironment.of(this@nameConversation)
            // 起标题也属于这段对话,和对话里的任务用同一个会话号
            val session = ModelSession.of(id)
            ConversationTitler.ensure(store, id, first, {
                val models = env.modelSnapshot(this@nameConversation, session, store.settings(id).main)
                listOfNotNull(models.light, models.main)
            }, language = AppLanguage.resolved(this@nameConversation).tag)
        }.onFailure { if (it is CancellationException) throw it }
    }
}

/** 已经在前台(或即将收尾)时再次进入前台:用前台那个任务的进度通知。 */
internal fun TaskService.keepForeground() {
    val fg = foreground
    if (fg != null) startInForeground(fg, progressNotification(fg, fg.state.value))
    else startInForeground(null, preparingNotification())
}

internal fun TaskService.launch(run: TaskRun, store: ConversationStore) {
    val service = this
    // 这个任务自己的那份 CPU 锁:当场拿上(定时派发撑着的那把随后放开),到收尾([run.job] 结束)才放
    val cpu = KeepAwake(cpuWake.lease(), scope, keepThroughEnd = true).also { it.onState(run.state.value) }
    val waitingLockWatcher = scope.launch {
        run.state.collectLatest { state ->
            cpu.onState(state)
            if (LockTriggerPolicy.isWaiting(state)) {
                pocketGuard.lockWhileWaitingIfCovered {
                    LockTriggerPolicy.isWaiting(run.state.value) && run in center.running() &&
                        center.running().none { it !== run } && center.queued().isEmpty()
                }
            } else if (state is TaskState.Running) {
                pocketGuard.onTaskResumed()
            }
        }
    }
    val meter = store.meter(run.conversationId)
    run.job = scope.launch(meter) {
        center.markRunning(run)
        // 定时任务没人在场,卡住了没人停:跑过设置里的最长运行时间就停下(默认不限制)
        val limitMinutes = if (run.triggerWindowKey != null) FeatureFlags.get(service).triggerRunMinutes() else null
        val result = try {
            coroutineScope {
                val execution = async(start = CoroutineStart.LAZY) {
                    val prior = runCatching { store.turns(run.conversationId) }.getOrDefault(emptyList()).map(::withKeptState)
                    if (limitMinutes == null) run.execute(prior) else withTimeout(limitMinutes * 60_000L) { run.execute(prior) }
                }
                run.executionJob = execution
                try {
                    execution.await()
                } finally {
                    run.executionJob = null
                }
            }
        } catch (e: TimeoutCancellationException) {
            if (limitMinutes != null) TaskState.Failed(tr(R.string.task_trigger_time_limit, limitMinutes), FailKind.TimeLimit)
            else TaskState.Cancelled
        } catch (e: CancellationException) {
            TaskState.Cancelled
        } catch (e: RemoteException) {
            run.shellDied = true
            TaskState.Failed(SHELL_DIED, FailKind.Environment)
        } catch (e: UnattendedLockException) {
            TaskState.Failed(e.message.orEmpty(), FailKind.Environment)
        } catch (e: com.wangzan101.mika.core.device.access.AppAccessDenied) {
            val reason = when (e.code) {
                "app_blocked" -> tr(R.string.task_app_blocked, e.packageName ?: tr(R.string.task_app_this_app))
                "app_access_unavailable" -> tr(R.string.task_app_access_unavailable)
                "app_access_protected" -> tr(R.string.task_app_protected)
                else -> tr(R.string.task_app_unverified)
            }
            TaskState.Failed(reason, FailKind.Environment)
        } catch (e: Exception) {
            TaskState.Failed(tr(R.string.task_error, e.message ?: e::class.simpleName), FailKind.Environment)
        }
        // shell 进程没了,虚拟屏和上面的 App 一起没了;任务没法接着做
        val end = if (run.shellDied && result !is TaskState.Succeeded) TaskState.Failed(SHELL_DIED, FailKind.Environment) else result
        // 停下了:界面当场显示已停止,交代随后补上(先登记「正在整理」,界面收到终态时就知道还有话要来)
        val draft = if (end == TaskState.Cancelled) run.draftText() else null
        val stopRunId = run.runId.value?.takeIf { end == TaskState.Cancelled && !run.conditionCheck && run.hasStopMaterial(draft) }
        stopRunId?.let { id -> taskState._summarizing.update { it + id } }
        run.mcpExternalId?.let { (application as com.wangzan101.mika.MikaApp).remoteTasks.ended(it, end, run.steers.value, run.runId.value, run.sharedFiles.value) }
        run.end(end)
        if (!run.conditionCheck) recordTurn(store, run, end, run.runId.value, run.sharedFiles.value, run.audios.value, run.photos.value, run.videos.value, run.joinedSteers(), run.usedGroups, run.joinedInterrupted(), run.joinedFinished())
        // Sequential workflows must know whether the step actually completed before dispatching the next one.
        // Reuse the existing outcome judge once; unknown/partial results remain for the user to resolve.
        val workflowJudged = if (run.workflowAttemptId != null) runCatching { run.settleOutcome(end, store) }.getOrNull() else null
        stopRunId?.let { summarizeStop(run, it, draft, store) }
        if (end is TaskState.Failed && !run.conditionCheck) run.runId.value?.let { summarizeFailure(run, it, end.reason, store) }
        if (run.conditionCheck) {
            val outcome = if (end is TaskState.Succeeded) ConditionOutcome.parse(end.answer)
                else ConditionOutcome.Error((end as? TaskState.Failed)?.reason ?: tr(R.string.task_condition_interrupted))
            if (outcome is ConditionOutcome.Error) {
                val failure = TaskState.Failed(tr(R.string.task_check_unfinished, outcome.reason), FailKind.Environment)
                recordTurn(store, run, failure, run.runId.value, audios = run.audios.value, videos = run.videos.value)
                runCatching { notifyResult(run, prepareResult(run, failure, "condition:${run.key}")) }
                    .onFailure { Log.w(TAG, "condition failure notification failed", it) }
            }
            center.markDelivered(run)
            if (outcome is ConditionOutcome.Error) withContext(NonCancellable) {
                pocketGuard.lockAfterStopIfCovered {
                    center.running().none { it !== run } && center.queued().isEmpty()
                }
            }
            onRunEnded(run, store) {
                TriggerRuntime.checked(service, run.triggerWindowKey.orEmpty(), run.triggerActionGoal.orEmpty(),
                    run.triggerThreadId.orEmpty(), outcome)
            }
            return@launch
        }
        val deliveryId = "result:${run.key}"
        run.clearTakeoverStage()
        synchronized(notifyLock) { getSystemService(NotificationManager::class.java).cancel(id(ID_ATTENTION, run)) }
        // 先发结果通知,再在后台学(提取记忆、记技能结果、起草技能);用进程级作用域,服务退出也做完
        var delivered = false
        val app = applicationContext
        runCatching {
            // Persist the whole delivery before marking the result ready; recovery must know about its images too.
            // A storage failure skips sending but must still release this task's slot below.
            val delivery = prepareResult(run, end, deliveryId)
            center.markResult(run, describe(end).second, deliveryId, successful = end is TaskState.Succeeded)
            RunLearning.launchAfter(MemoryRuntime.of(service).scope + meter, {
                delivered = notifyResult(run, delivery) == DeliveryState.Delivered
                // 失败结局不需要额外判定,送达后立即结束定时窗口。
                if (delivered && end !is TaskState.Succeeded) run.triggerWindowKey?.let { key ->
                    runCatching {
                        TriggerRuntime.actionFailed(app, key, describe(end).second)
                    }.onFailure { Log.w(TAG, "could not record trigger result", it) }
                }
            }) {
                // 交出之后:回答按用户的要求判结局(记进运行记录和这一轮对话),只从办成的学
                val judged = if (run.workflowAttemptId != null) workflowJudged else runCatching { run.settleOutcome(end, store) }.onFailure { Log.w(TAG, "outcome judging failed", it) }.getOrNull()
                // 回答如实说没办成、只办了一部分的,和放弃一样记成没办成;没判成的照交出算
                val notDone = judged?.outcome == RunOutcome.Partial || judged?.outcome == RunOutcome.NotPossible
                if (delivered && notDone && end is TaskState.Succeeded) run.triggerWindowKey?.let { key ->
                    runCatching { TriggerRuntime.actionFailed(app, key, judged?.reason?.ifBlank { null } ?: describe(end).second) }
                        .onFailure { Log.w(TAG, "could not downgrade trigger result", it) }
                } else if (delivered && end is TaskState.Succeeded) run.triggerWindowKey?.let { key ->
                    runCatching { TriggerRuntime.delivered(app, key, run.runId.value) }
                        .onFailure { Log.w(TAG, "could not record trigger result", it) }
                }
                if (run.provenance.origin == RunOrigin.Ui && run.workflowAttemptId == null) runCatching { run.learnAfter(end, judged?.outcome, store) }
                    .onFailure { Log.w(TAG, "learning after run failed", it) }
            }
        }.onFailure { Log.w(TAG, "result notification failed", it) }
        if (delivered) center.markDelivered(run)
        if (LockTriggerPolicy.shouldCheck(end)) {
            withContext(NonCancellable) {
                pocketGuard.lockAfterStopIfCovered {
                    center.running().none { it !== run } && center.queued().isEmpty()
                }
            }
        }
        onRunEnded(run, store) {
            run.workflowAttemptId?.let { attempt ->
                withContext(Dispatchers.IO) {
                    (application as com.wangzan101.mika.MikaApp).workflows.complete(attempt,
                        end is TaskState.Succeeded && workflowJudged?.outcome == RunOutcome.Done,
                        (end as? TaskState.Succeeded)?.answer.orEmpty(),
                        (end as? TaskState.Failed)?.reason ?: workflowJudged?.reason.orEmpty())
                }
            }
        }
    }
    // 收尾前被取消(服务退出)、放出来还没跑就被停掉时,替它拿着的屏幕锁没交出去也没放开:这里放开
    run.job?.invokeOnCompletion { failure ->
        waitingLockWatcher.cancel()
        cpu.close()
        run.wakeHandoff?.release()
        run.wakeHandoff = null
        if (failure != null && center.byKey(run.key) === run) discardUnfinishedRun(run)
    }
}
