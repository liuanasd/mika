package com.wangzan101.mika.task

import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.core.run.Channel
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.run.DeliveryState
import com.wangzan101.mika.core.run.InterruptionPoint
import com.wangzan101.mika.core.run.Outbox
import com.wangzan101.mika.core.run.RunId
import com.wangzan101.mika.core.run.RunPhase
import com.wangzan101.mika.core.run.RunStore
import com.wangzan101.mika.core.run.StoredRun
import com.wangzan101.mika.core.run.record.RunRecords
import com.wangzan101.mika.i18n.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

/** 旧接口仅保留源码兼容性；调度器独立核对窗口，恢复通知不得改写窗口。 */
interface TriggerOutcomes {
    fun interrupted(key: String, reason: String)
    fun delivered(key: String)
    fun actionFailed(key: String, reason: String)
}

/**
 * A persisted reply, runSucceeded flag or delivery receipt is not an
 * independent witness to the external outcome. Recovery is a local review
 * signal only: never send, reopen an old conversation, append a turn, query
 * a remote channel, transition to Ended or release a schedule from Unknown.
 */
class RunRecovery(
    private val store: RunStore,
    private val outbox: Outbox,
    private val channels: (String) -> Channel?,
    // Source compatibility only. Old scheduling and history callbacks are
    // not retained or accessed; production no longer supplies them.
    @Suppress("UNUSED_PARAMETER") triggers: TriggerOutcomes? = null,
    @Suppress("UNUSED_PARAMETER") conversations: ConversationStore? = null,
    private val scope: CoroutineScope,
    @Suppress("UNUSED_PARAMETER") records: RunRecords? = null,
    private val scheduledLocalChannel: Channel? = null,
    private val queueReview: () -> Boolean = { false },
) {
    private val done = AtomicBoolean(false)
    private val lock = Mutex()
    private var notified: RecoveryNotice? = null

    /** Mark old records before a new run can start. Never interrupt this process's live set. */
    fun recover(live: Set<RunId> = emptySet()): List<StoredRun> {
        if (!done.compareAndSet(false, true)) return emptyList()
        val interrupted = store.interruptUnfinished(live)
        settleInterrupted()
        return interrupted
    }

    fun settleInterrupted() {
        scope.launch {
            lock.withLock {
                val interrupted = store.all().filter { it.phase == RunPhase.Interrupted }
                // TriggerRuntime independently sweeps its own active windows
                // at cold start and on service stop. Never replay historical
                // window keys into that separate scheduler.
                val issue = when {
                    !store.acceptsNewRuns -> RecoveryNotice.Ledger
                    !outbox.available -> RecoveryNotice.Delivery
                    queueReview() -> RecoveryNotice.Dispatch
                    outbox.uncertain().isNotEmpty() -> RecoveryNotice.Delivery
                    interrupted.isEmpty() -> return@withLock
                    interrupted.size > 1 -> RecoveryNotice.Multiple
                    else -> review(interrupted.single())
                }
                if (notified == issue) return@withLock
                // No link to an old user, peer, tenant or conversation. This
                // is not an entry in the application's outbound delivery queue.
                val scheduled = interrupted.isNotEmpty() && interrupted.all { it.triggerWindowKey != null }
                val peer = ChannelPeer(LocalChannel.ID, "phone-owner", "recovery")
                try {
                    val local = scheduledLocalChannel.takeIf { scheduled } ?: channels(LocalChannel.ID) ?: return@withLock
                    if (local.id != LocalChannel.ID) return@withLock
                    val receipt = local.send(peer, Delivery.Notice(issue.name, peer.threadId, tr(issue.message)))
                    if (receipt == com.wangzan101.mika.core.run.SendOutcome.Delivered) notified = issue
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Notification permission or posting failure must never
                    // change the checkpoint, unlock or redeliver the task.
                }
            }
        }
    }

    private fun review(run: StoredRun): RecoveryNotice {
        if (run.triggerWindowKey != null) return RecoveryNotice.Scheduled
        val resultId = "result:${run.id.value}"
        val saved = outbox.get(resultId)
        if (saved != null || run.deliveryId != null || run.interruptionPoint == InterruptionPoint.Delivery) {
            val peer = run.channelPeer ?: ChannelPeer(LocalChannel.ID, "phone-owner", run.threadId)
            if (run.deliveryId != resultId || saved == null || saved.peer != peer || peer.threadId != run.threadId ||
                saved.delivery !is Delivery.Result || saved.state != DeliveryState.Delivered ||
                outbox.records().any { it.delivery.id.startsWith("$resultId:image:") &&
                    (it.peer != peer || it.delivery !is Delivery.Image || it.state != DeliveryState.Delivered) }) {
                return RecoveryNotice.Delivery
            }
            // The channel ACK alone cannot decide the business result.
            return RecoveryNotice.Unverified
        }
        return when (run.interruptionPoint) {
            InterruptionPoint.Preparing -> RecoveryNotice.Preparing
            InterruptionPoint.AwaitingUser -> RecoveryNotice.Paused
            else -> RecoveryNotice.Unverified
        }
    }
}
