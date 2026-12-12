package com.wangzan101.mika.task

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.i18n.tr
import android.os.Build
import com.wangzan101.mika.R
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.core.agent.Conversation
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Channel
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.run.SendOutcome
import com.wangzan101.mika.settings.FeatureFlags
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import com.wangzan101.mika.task.TaskService.Companion.nextResultId
import com.wangzan101.mika.task.TaskService.Companion.notifyDelivery
import com.wangzan101.mika.task.TaskService.Companion.start

// 任务服务:并发名额、追问排队与渠道回执
internal fun TaskService.localDeliveryChannel(scheduled: Boolean) = LocalChannel { _, delivery ->
    if (delivery is Delivery.Ask) {
        center.byConversation(delivery.threadId)?.let(::refreshNotifications)
        SendOutcome.Delivered
    } else {
        val run = center.byConversation(delivery.threadId)
        val resultId = nextResultId()
        val own = delivery !is Delivery.Result ||
            ownResultNotice(delivery, run?.key, run?.state?.value ?: TaskState.Idle, (application as MikaApp).deskReportsEnding)
        notifyDelivery(this, delivery, resultId, scheduled, ownResult = own)
    }
}

/**
 * 任务办完时自己发不发「任务完成」通知:运行 [runKey] 以 [end] 收尾、有前台此刻正跟着它并会把这个结局说出来
 * ([deskReportsEnding])时不发,前台那一条就是唯一的声音;进程没了以后补送的([Delivery.Result.restored])、
 * 找不到是哪次运行的,和其余情况一样照旧自己发。恢复流程不调用此方法。
 */
internal fun ownResultNotice(
    delivery: Delivery.Result,
    runKey: String?,
    end: TaskState,
    deskReportsEnding: (runKey: String, end: TaskState) -> Boolean,
): Boolean = delivery.restored || runKey == null || !deskReportsEnding(runKey, end)

/**
 * 任务总数上限:宽的常量(见 [TaskCapacity]),同时操作手机的任务数由 [seatLimit] 管。
 * 每次决定开始还是排队时发布到 [TaskCenterState.parallelLimit](它一建好就是同一个数),前台按同一个数预判。
 */
internal fun TaskService.limit(): ParallelLimit =
    ParallelLimit(TaskCapacity.max(lowRam), null).also { taskState._parallelLimit.value = it }

/**
 * 手机座位数。在座位和登记处的锁里调用:只读内存里的设置和开服务时记下的 [TaskService.lowRam],
 * 不做阻塞读写、不拿别的锁。
 */
internal fun TaskService.seatLimit(): ParallelLimit =
    ParallelCapability.detect(Build.VERSION.SDK_INT, lowRam, FeatureFlags.get(this).parallelMax())

/** 登记处里没人用的最小槽位;只在登记处的锁内调用。 */
internal fun TaskService.freeSlot(): Int {
    val used = center.runs().map { it.slot }.toSet()
    return generateSequence(0) { it + 1 }.first { it !in used }
}

/** 错过当前执行窗口的插话只提示核对，不擅自提交新任务。 */
@Suppress("UNUSED_PARAMETER")
internal fun TaskService.deferMessage(threadId: String, text: String, messageId: String) {
    holdFollowUpForReview()
}

/** 只认用户在同一身份下排入的内存项，唤醒消息本身不能建立任务。 */
internal fun TaskService.queueFollowUp(threadId: String, text: String, messageId: String, source: QueuedSource) {
    // 暂停时不入队:入了队,恢复后就会自己跑起来。调用方写进去的那一项也拿掉
    if (pausedBlocks()) {
        center.followUps.remove(messageId)
        finishPausedStart(com.wangzan101.mika.core.run.RunProvenance(), null, null, null, null, null, followUp = null)
        return
    }
    val item = QueuedFollowUp(messageId, threadId, text, System.currentTimeMillis(), source)
    // ACTION_ENQUEUE_FOLLOWUP is only a wake-up for an item already
    // queued by the user in this process. A stale Intent cannot recreate it.
    if (!center.followUps.matchesCurrent(item)) return
    if (center.byConversation(threadId) == null) drainReady(threadId) else keepForeground()
}

/** 仅取一件，写入一次性交接封印后不能放回。 */
internal fun TaskService.drainReady(conversationId: String?) {
    if (pausedBlocks() || teachingBlocks()) return
    center.takeReady(conversationId).forEach(::startFollowUp)
}

internal fun TaskService.holdFollowUpForReview() {
    center.followUps.requireReview()
    (application as MikaApp).runRecovery.settleInterrupted()
}

/** Closing the durable queue slot is a prerequisite, not an ACK or automatic retry ticket. */
internal fun TaskService.startFollowUp(item: QueuedFollowUp) {
    // A missed amendment, historical account or channel event cannot silently
    // become a fresh instruction. Only an explicitly queued local request.
    val app = application as MikaApp
    if (item.provenance != com.wangzan101.mika.core.run.RunProvenance() || item.channelPeer != null ||
        item.channelMessageId != null || item.source != QueuedSource.Explicit ||
        !center.store.acceptsNewRuns || !outbox.available || pausedBlocks() || teachingBlocks() ||
        !center.persistFollowUp(item)) {
        if (center.followUps.matchesCurrent(item)) center.followUps.remove(item.id)
        holdFollowUpForReview()
        return
    }
    val owner = center.followUps.beginHandoff(item)
    if (owner == null) {
        holdFollowUpForReview()
        return
    }
    launchCloudHandoff {
        if (pausedBlocks() || teachingBlocks() || !outbox.available || !center.store.acceptsNewRuns) return@launchCloudHandoff
        val error = app.cloud.handOffQueued(item.text, owner)
        if (error == null) center.followUps.relayAccepted(item.id)
    }
}

/** Prevent stopSelf from cancelling the only handoff. This is not a retry loop. */
internal fun TaskService.launchCloudHandoff(block: suspend () -> Unit) {
    val app = application as MikaApp
    queueHandoffs.incrementAndGet()
    scope.launch {
        try {
            block()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            center.followUps.requireReview()
        }
    }.invokeOnCompletion { cause ->
        if (cause != null) center.followUps.requireReview()
        if (center.followUps.needsReview()) app.runRecovery.settleInterrupted()
        val last = lastStartId
        if (queueHandoffs.decrementAndGet() == 0 && !hasPendingStarts() &&
            !taskState._busy.value && keeper.page.value == null) stopSelf(last)
    }
}

internal fun TaskService.channelFor(peer: ChannelPeer, scheduled: Boolean = false): Channel = when (peer.channelId) {
    LocalChannel.ID -> if (scheduled) scheduledLocalChannel else localChannel
    else -> checkNotNull((application as com.wangzan101.mika.MikaApp).wechat.channelFor(peer.channelId)) {
        "unknown channel ${peer.channelId}"
    }
}

internal fun TaskService.acknowledgeChannel(peer: ChannelPeer?, messageId: String?) {
    if (peer != null && messageId != null) channelFor(peer).acknowledge(messageId)
}

/**
 * 每个新登记的任务只确认一次，不转发运行阶段。立即进入可靠送达账本并占住发送顺序，
 * 网络发送在后台进行；重复消息不会建任务，因此也不会再确认。
 */
internal fun TaskService.acceptChannel(run: TaskRun) {
    val peer = run.channelPeer ?: return
    scope.launch(start = CoroutineStart.UNDISPATCHED) {
        outbox.deliver(channelFor(peer), peer,
            Delivery.Notice("accepted:${run.key}", peer.threadId, tr(R.string.channel_task_accepted)))
    }
}

/** 渠道消息直接注入运行中任务(Mode A 实时改道)时的即时回执，避免用户误以为消息无反应。 */
internal fun TaskService.notifyChannelSteered(peer: ChannelPeer?, messageId: String, run: TaskRun) {
    if (peer == null) return
    scope.launch(start = CoroutineStart.UNDISPATCHED) {
        outbox.deliver(channelFor(peer), peer,
            Delivery.Notice("steered:${run.key}:$messageId", peer.threadId, "收到最新消息，已立即调整当前任务。"))
    }
}

/** 取消排队任务不构成启动下一件的授权。 */
internal fun TaskService.cancelQueued(run: TaskRun) {
    run.handoffUnconsumed(cancelled = true)
    run.mcpExternalId?.let { (application as com.wangzan101.mika.MikaApp).remoteTasks.ended(it, TaskState.Cancelled, run.steers.value, run.runId.value, run.sharedFiles.value) }
    run.workflowAttemptId?.let { attempt ->
        (application as com.wangzan101.mika.MikaApp).workflowInterrupted(attempt)
    }
    run.triggerWindowKey?.let { key ->
        TriggerRuntime.actionFailed(this, key, Conversation.CANCELLED_OUTCOME)
    }
    run.end(TaskState.Cancelled)
    recordTurn(ConversationStore.shared(this), run, TaskState.Cancelled, null, audios = run.audios.value, videos = run.videos.value)
    run.mcpExternalId = null
    publishRuns()
    center.queued().forEachIndexed { i, q -> q.queue(i + 1) }
    if (center.followUps.interrupt(run.conversationId)) holdFollowUpForReview()
}
