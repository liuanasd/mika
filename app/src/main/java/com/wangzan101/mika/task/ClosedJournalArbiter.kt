package com.wangzan101.mika.task

import android.os.SystemClock
import com.wangzan101.mika.core.controlcontract.ControlContract
import com.wangzan101.mika.core.controlcontract.ControlWire
import org.json.JSONObject
import java.util.UUID

/**
 * Denial-only B05/B06 adapter. A lease is NOT a permit. Even matching records end in
 * DENY_NOT_WIRED. No action marker, dispatch callback, actuator, ACK or resume API here.
 *
 * One instance per original outgoing request, retained across retransmission. A trusted
 * host must authenticate the records, track the current request durably and supply live
 * run state (never model or wire LocalState). Legacy ticket expiry is not an active lease.
 * No such host is registered yet. Do not call from the main thread or a local STOP handler.
 */
internal class ClosedJournalArbiter private constructor(
    private val journal: LocalActionJournal,
    private val owner: RunGeneration,
    private val current: CurrentRun,
    private val request: ControlWire.Envelope,
    private val sentAt: Long,
) {
    /** Identity is by reference, not a reusable task/run string. Share across lease renewals. */
    class RunGeneration {
        @Volatile var fenced: Boolean = false
            private set

        // Local latch only, never evidence of a durable fence or of OS cancellation.
        fun fence() { fenced = true }
    }

    class View(val generation: RunGeneration, val local: ControlContract.LocalState)
    fun interface CurrentRun { fun read(): View? }

    enum class Block {
        DENY_FENCED, DENY_STALE_RUN, DENY_INVALID_LEASE, DENY_PREFLIGHT,
        DENY_STORAGE, DENY_PENDING, DENY_UNKNOWN, DENY_NOT_WIRED,
    }

    /** Re-read the owner and monotonic clock *after* storage I/O. The journal can veto
     * a caller claiming that nothing is pending. Never clear a stricter local veto. */
    fun inspect(authenticatedGrant: ByteArray, proposal: ControlContract.Fence): Block {
        if (owner.fenced) return Block.DENY_FENCED
        val deadline = correlatedDeadline(authenticatedGrant, proposal) ?: return Block.DENY_INVALID_LEASE
        val pending = try {
            journal.snapshot().pending
        } catch (_: RuntimeException) {
            owner.fence()
            return Block.DENY_STORAGE
        }
        val view = current.read()
        if (view == null || view.generation !== owner) {
            owner.fence()
            return Block.DENY_STALE_RUN
        }
        val state = view.local
        if (owner.fenced || state.stop != ControlContract.Stop.OPEN) {
            owner.fence()
            return Block.DENY_FENCED
        }
        val now = SystemClock.elapsedRealtime()
        if (state.nowElapsedMs !in sentAt..now || state.leaseDeadlineElapsedMs > deadline ||
            now >= state.leaseDeadlineElapsedMs) return Block.DENY_INVALID_LEASE
        if (pending != null) return if (pending.state == ControlContract.Action.UNKNOWN)
            Block.DENY_UNKNOWN else Block.DENY_PENDING
        val check = ControlContract.checkPreflight(state.copy(nowElapsedMs = now), proposal)
        return when {
            owner.fenced -> Block.DENY_FENCED
            check != ControlContract.Check.MATCH_ONLY -> Block.DENY_PREFLIGHT
            else -> Block.DENY_NOT_WIRED
        }
    }

    /** Old facts can be reconciled after STOP, NOT used to resume. Only process a row
     * already classified UNKNOWN by the exclusive recovery owner. No caller-provided
     * outcome or proof: only the journal's original, independent verifier can settle it.
     * A valid historical binding is required; expiry no longer authorizes ANY live work. */
    fun reconcileFrozen(
        authenticatedGrant: ByteArray, original: ControlContract.Fence, actionId: UUID, permitDigest: String,
    ): ControlContract.Action? {
        if (!owner.fenced || correlatedDeadline(authenticatedGrant, original) == null) return null
        val key = LocalActionJournal.Key.bind(actionId, original, permitDigest)
        val pending = journal.snapshot().pending ?: return null
        if (pending.state != ControlContract.Action.UNKNOWN || pending.key.id != key.id ||
            pending.key.binding != key.binding) return null
        return journal.reconcile(key)
    }

    private fun correlatedDeadline(raw: ByteArray, fence: ControlContract.Fence): Long? {
        if (!fence.valid()) return null
        val grant = envelope(raw, ControlWire.Kind.LEASE_GRANT) ?: return null
        // Read ONLY the canonical, schema-checked restricted JSON produced by ControlWire.
        val reply = JSONObject(grant.canonical).getJSONObject("payload")
        if (reply.getString("request_id") != request.messageId ||
            reply.getString("request_digest") != request.contentHash) return null
        val sent = JSONObject(request.canonical).getJSONObject("payload")
        val requestedEpoch = when (sent.getString("mode")) {
            "CLAIM" -> 0L
            "RENEW" -> fence.leaseEpoch // Epoch replacement needs its own reviewed binding.
            else -> return null
        }
        if (!matches(sent.getJSONObject("scope"), fence, requestedEpoch) ||
            !matches(reply.getJSONObject("scope"), fence, fence.leaseEpoch)) return null
        return ControlContract.conservativeDeadline(sentAt, reply.getLong("ttl_ms"))
    }

    private fun matches(scope: JSONObject, f: ControlContract.Fence, lease: Long): Boolean =
        scope.getString("tenant_id") == f.tenantId && scope.getString("device_id") == f.deviceId &&
            scope.getString("task_id") == f.taskId && scope.getString("boot_id") == f.bootId &&
            scope.getLong("service_epoch") == f.serviceEpoch && scope.getLong("lease_epoch") == lease &&
            scope.getLong("task_revision") == f.taskRevision && scope.getLong("auth_epoch") == f.authEpoch &&
            scope.getLong("stop_epoch") == f.stopEpoch

    companion object {
        private fun envelope(bytes: ByteArray, kind: ControlWire.Kind): ControlWire.Envelope? {
            if (bytes.size !in 1..ControlWire.MAX_BYTES) return null
            return (ControlWire.decode(bytes.copyOf()) as? ControlWire.Result.Accepted)
                ?.envelope?.takeIf { it.kind == kind }
        }

        /** Call before the first send, never when receiving a grant. Does no networking. */
        fun beforeLeaseRequest(
            journal: LocalActionJournal, owner: RunGeneration, current: CurrentRun, request: ByteArray,
        ): ClosedJournalArbiter? {
            val sentAt = SystemClock.elapsedRealtime()
            if (owner.fenced) return null
            val sent = envelope(request, ControlWire.Kind.LEASE_REQUEST) ?: return null
            return ClosedJournalArbiter(journal, owner, current, sent, sentAt)
        }
    }
}
