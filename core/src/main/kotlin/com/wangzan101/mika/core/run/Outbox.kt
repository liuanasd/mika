package com.wangzan101.mika.core.run

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

enum class DeliveryState { Pending, Attempting, Delivered, Failed, Uncertain }

data class DeliveryRecord(val peer: ChannelPeer, val delivery: Delivery, val state: DeliveryState)

interface OutboxStore {
    val available: Boolean get() = true
    fun get(id: String): DeliveryRecord?
    fun save(record: DeliveryRecord)
    /** Commit the entire batch atomically; a failed write must leave the previous records intact. */
    fun saveAll(records: List<DeliveryRecord>)
    fun all(): List<DeliveryRecord>
}

class MemoryOutboxStore : OutboxStore {
    private val records = linkedMapOf<String, DeliveryRecord>()
    @Synchronized override fun get(id: String): DeliveryRecord? = records[id]
    @Synchronized override fun save(record: DeliveryRecord) { records[record.delivery.id] = record }
    @Synchronized override fun saveAll(records: List<DeliveryRecord>) { records.forEach { this.records[it.delivery.id] = it } }
    @Synchronized override fun all(): List<DeliveryRecord> = records.values.toList()
}

/** A durable Pending row is evidence, never permission for restart or retry. */
class Outbox(private val store: OutboxStore = MemoryOutboxStore()) {
    private val lock = Mutex()
    private val lifetime = Any()
    val available: Boolean get() = store.available

    // A single-process, one-use reservation. It does not assert external
    // authority: the host must still check the live owner before each handoff.
    class Prepared internal constructor(
        internal val lifetime: Any,
        internal val entries: List<DeliveryRecord>,
    ) {
        internal val consumed = AtomicBoolean()
        val first: Delivery get() = entries.first().delivery
    }

    suspend fun prepare(peer: ChannelPeer, deliveries: List<Delivery>): Prepared = lock.withLock {
        require(deliveries.isNotEmpty() && deliveries.map { it.id }.distinct().size == deliveries.size)
        val parts = deliveries.map { delivery ->
            require(delivery.id.isNotBlank() && delivery.threadId == peer.threadId)
            check(store.get(delivery.id) == null) { "delivery identity already reserved" }
            DeliveryRecord(peer, delivery, DeliveryState.Pending)
        }
        store.saveAll(parts)
        Prepared(lifetime, parts)
    }

    /** Do not recover a batch from a result ID or prefix query. A partial
     * delivery must never cause the remaining images or a fallback notice to
     * be sent to a peer whose authorization or previous outcome is unknown. */
    suspend fun deliverPrepared(
        channel: Channel,
        peer: ChannelPeer,
        batch: Prepared,
        current: () -> Boolean,
    ): DeliveryState = lock.withLock {
        if (batch.lifetime !== lifetime || !batch.consumed.compareAndSet(false, true) ||
            !store.available || channel.id != peer.channelId ||
            batch.entries.any { it.peer != peer || store.get(it.delivery.id) != it }) {
            return@withLock DeliveryState.Uncertain
        }
        var delivered = 0
        try {
            for (part in batch.entries) {
                val state = once(channel, part, current).state
                if (state != DeliveryState.Delivered) {
                    return@withLock if (delivered == 0) state else DeliveryState.Uncertain
                }
                delivered++
            }
            if (current()) DeliveryState.Delivered else DeliveryState.Uncertain
        } finally {
            // No later call may continue an abandoned tail, including after
            // coroutine cancellation. Persist the batch block in one write.
            if (delivered < batch.entries.size && store.available) {
                val abandoned = batch.entries.drop(delivered).filter { store.get(it.delivery.id) == it }
                if (abandoned.isNotEmpty()) store.saveAll(abandoned.map { it.copy(state = DeliveryState.Uncertain) })
            }
        }
    }

    suspend fun deliver(channel: Channel, peer: ChannelPeer, delivery: Delivery): DeliveryRecord = lock.withLock {
        require(peer.channelId == channel.id && delivery.threadId == peer.threadId && delivery.id.isNotBlank())
        val old = store.get(delivery.id)
        if (old != null) {
            require(old.peer == peer && old.delivery == delivery) { "delivery id used for different content" }
            return@withLock when (old.state) {
                DeliveryState.Pending, DeliveryState.Attempting -> old.copy(state = DeliveryState.Uncertain).also(store::save)
                else -> old
            }
        }
        val pending = DeliveryRecord(peer, delivery, DeliveryState.Pending).also(store::save)
        once(channel, pending) { true }
    }

    private suspend fun once(channel: Channel, pending: DeliveryRecord, current: () -> Boolean): DeliveryRecord {
        val (peer, delivery) = pending
        val attempting = pending.copy(state = DeliveryState.Attempting)
        try {
            currentCoroutineContext().ensureActive()
            if (!current() || !channel.isAlive(peer))
                return pending.copy(state = DeliveryState.Failed).also(store::save)
            store.save(attempting)
            // fsync and an earlier send may have yielded long enough for
            // STOP, account replacement or a service shutdown to intervene.
            currentCoroutineContext().ensureActive()
            val state = if (!current() || !channel.isAlive(peer)) DeliveryState.Failed
            else when (channel.send(peer, delivery)) {
                SendOutcome.Delivered -> DeliveryState.Delivered
                SendOutcome.Failed -> DeliveryState.Failed
                SendOutcome.Uncertain -> DeliveryState.Uncertain
            }
            return pending.copy(state = state).also(store::save)
        } catch (e: CancellationException) {
            try { sealUnknown(pending) } catch (failure: Exception) { e.addSuppressed(failure) }
            throw e
        } catch (_: Exception) {
            return sealUnknown(pending)
        }
    }

    private fun sealUnknown(pending: DeliveryRecord): DeliveryRecord {
        val unknown = pending.copy(state = DeliveryState.Uncertain)
        if (store.available) {
            val state = store.get(pending.delivery.id)?.state
            if (state == DeliveryState.Pending || state == DeliveryState.Attempting) store.save(unknown)
        }
        return unknown
    }

    fun pendingRecovery(): List<DeliveryRecord> = store.all().filter { it.state == DeliveryState.Pending }
    fun uncertain(): List<DeliveryRecord> = store.all().filter { it.state == DeliveryState.Attempting || it.state == DeliveryState.Uncertain }
    fun get(id: String): DeliveryRecord? = store.get(id)
    fun records(): List<DeliveryRecord> = store.all()
}
