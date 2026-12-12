package com.wangzan101.mika.chat

import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-local safety receipts, owned by the app's shared ConversationStore.
 * The random execution ID is NOT TaskRun.key (a service control handle) and
 * exists even if the optional run recorder never opened. No text or outputs.
 */
internal class PluginStopArchive {
    class Ticket(val conversationId: String) {
        val executionId = UUID.randomUUID().toString()
    }

    data class Stop(val conversationId: String, val executionId: String, val runId: String?)

    data class Snapshot(
        val session: Any = Any(),
        val stops: List<Stop> = emptyList(),
        val overflow: Boolean = false,
    ) {
        fun find(id: String?, executionId: String?): Stop? =
            stops.firstOrNull { it.conversationId == id && it.executionId == executionId }

        fun blocksRecovery(id: String?, executionId: String?, runId: String?): Boolean =
            id == null || overflow || stops.any {
                it.conversationId == id && (it.executionId == executionId ||
                    (runId != null && it.runId == runId) || (executionId == null && runId == null))
            }
    }

    private val pending = linkedSetOf<Ticket>()
    private val mutable = MutableStateFlow(Snapshot())
    val snapshot = mutable.asStateFlow()

    @Synchronized fun begin(id: String): Ticket {
        val ticket = Ticket(id)
        if (id.length !in 1..128) {
            mutable.value = mutable.value.copy(overflow = true)
            return ticket
        }
        if (pending.size >= LIMIT) {
            pending.remove(pending.first())
            mutable.value = mutable.value.copy(overflow = true)
        }
        pending.add(ticket)
        return ticket
    }

    /** Called before the first terminal publication, even for an unselected task.
     * Tickets taken before a conversation deletion or session retirement are inert. */
    @Synchronized fun finish(ticket: Ticket, runId: String?, unknown: Boolean) {
        if (!pending.remove(ticket) || !unknown) return
        val old = mutable.value
        val stop = Stop(ticket.conversationId, ticket.executionId, runId?.takeIf { it.length in 1..128 })
        mutable.value = old.copy(
            stops = old.stops.takeLast(LIMIT - 1) + stop,
            overflow = old.overflow || old.stops.size >= LIMIT,
        )
    }

    @Synchronized fun forget(id: String) {
        pending.removeAll { it.conversationId == id }
        val old = mutable.value
        mutable.value = old.copy(stops = old.stops.filterNot { it.conversationId == id })
    }

    @Synchronized fun retire() {
        pending.clear()
        mutable.value = Snapshot()
    }

    // Bound both sets independently. Once coverage is lost, no recovery buttons
    // or stale recovery callbacks until a fresh session; never infer success.
    private companion object { const val LIMIT = 128 }
}
