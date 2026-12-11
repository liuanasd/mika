package com.wangzan101.mika.core.controlcontract

// Isolated ICD candidate. A match is NOT an execution permit or an authentication check.
object ControlContract {
    const val MAJOR = 2
    const val MINOR = 0
    const val MAX_COUNTER = 9_007_199_254_740_991L
    const val MAX_LEASE_MS = 30_000L
    val requiredCapabilities: Set<String> get() = setOf("fence_v1", "stop_v1", "unknown_v1")
    private val id = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,95}")
    private val digest = Regex("[0-9a-f]{64}")

    data class Fence(
        val tenantId: String, val deviceId: String, val taskId: String, val bootId: String,
        val serviceEpoch: Long, val leaseEpoch: Long, val taskRevision: Long,
        val authEpoch: Long, val stopEpoch: Long, val policyEpoch: Long,
        val inferenceEpoch: Long, val privacyEpoch: Long,
        val observationId: String, val scopeDigest: String,
    ) {
        fun valid(): Boolean = listOf(tenantId, deviceId, taskId, bootId, observationId).all { id.matches(it) } &&
            tenantId !in setOf("global", "default") && digest.matches(scopeDigest) &&
            listOf(serviceEpoch, leaseEpoch, taskRevision, authEpoch, stopEpoch, policyEpoch, inferenceEpoch, privacyEpoch)
                .all { it in 1..MAX_COUNTER }
    }

    enum class Stop { OPEN, STOP_REQUESTED, STOP_FENCED, STOP_CONFIRMED }
    enum class Phase { QUEUED, RUNNING, WAIT_CONTROL, WAIT_MODEL, WAIT_UNLOCK, WAIT_CAPTURE_CONSENT,
        WAIT_USER, WAIT_PERMISSION, WAIT_RECONCILE, BLOCKED_PLATFORM, SUCCEEDED, FAILED, CANCELLED }
    enum class Device { IDLE, AI_OWNED, HUMAN_OWNED, FENCED, OFFLINE }
    enum class Check { MATCH_ONLY, INVALID_INPUT, E_VERSION, E_STALE_FENCE, E_STOPPED, E_CONTROL_OFFLINE,
        E_LEASE, E_NOT_RUNNING, E_DEVICE_CONTROL, E_ACTION_PENDING }
    data class LocalState(
        val fence: Fence, val compatible: Boolean, val stop: Stop, val phase: Phase,
        val device: Device, val controlLive: Boolean, val unresolvedAction: Boolean,
        val nowElapsedMs: Long, val leaseDeadlineElapsedMs: Long,
    )

    fun compatible(major: Int, minMinor: Int, maxMinor: Int, offered: Set<String>, required: Set<String>): Boolean =
        major == MAJOR && minMinor in 0..MINOR && maxMinor in MINOR..65535 &&
            offered.containsAll(requiredCapabilities) && offered.containsAll(required) && requiredCapabilities.containsAll(required)

    // The local request send time, NOT the response receive time, anchors the lease.
    fun conservativeDeadline(sentElapsedMs: Long, ttlMs: Long): Long? =
        if (ttlMs in 1..MAX_LEASE_MS && sentElapsedMs in 0..(MAX_COUNTER - ttlMs)) sentElapsedMs + ttlMs else null

    // Only before preparing a NEW action. A real runtime must also guard actual dispatch under the arbiter.
    fun checkPreflight(local: LocalState, proposal: Fence): Check = when {
        !local.fence.valid() || !proposal.valid() || local.nowElapsedMs !in 0..MAX_COUNTER ||
            local.leaseDeadlineElapsedMs !in 1..MAX_COUNTER -> Check.INVALID_INPUT
        !local.compatible -> Check.E_VERSION
        local.fence != proposal -> Check.E_STALE_FENCE
        local.stop != Stop.OPEN -> Check.E_STOPPED
        !local.controlLive -> Check.E_CONTROL_OFFLINE
        local.nowElapsedMs >= local.leaseDeadlineElapsedMs -> Check.E_LEASE
        local.phase != Phase.RUNNING -> Check.E_NOT_RUNNING
        local.device != Device.AI_OWNED -> Check.E_DEVICE_CONTROL
        local.unresolvedAction -> Check.E_ACTION_PENDING
        else -> Check.MATCH_ONLY
    }

    // Evidence booleans are provided by trusted storage/ACK reconciliation, never a model or request body.
    fun canAdvanceStop(from: Stop, to: Stop, fenceRecorded: Boolean, allInFlightClassified: Boolean): Boolean = when (from) {
        Stop.OPEN -> to == Stop.STOP_REQUESTED
        Stop.STOP_REQUESTED -> to == Stop.STOP_FENCED && fenceRecorded
        Stop.STOP_FENCED -> to == Stop.STOP_CONFIRMED && fenceRecorded && allInFlightClassified
        Stop.STOP_CONFIRMED -> false
    }

    enum class Action { PREPARED, POSSIBLY_DISPATCHED, UNKNOWN, NOT_DISPATCHED, VERIFIED_EFFECT, VERIFIED_NO_EFFECT }
    enum class Proof { DURABLE_DISPATCH_MARKER, PROVEN_NOT_DISPATCHED, UNCLASSIFIED, EVIDENCE_EFFECT, EVIDENCE_NO_EFFECT }

    fun canAdvanceAction(from: Action, to: Action, proof: Proof): Boolean = when (from) {
        Action.PREPARED -> (to == Action.POSSIBLY_DISPATCHED && proof == Proof.DURABLE_DISPATCH_MARKER) ||
            (to == Action.NOT_DISPATCHED && proof == Proof.PROVEN_NOT_DISPATCHED)
        Action.POSSIBLY_DISPATCHED, Action.UNKNOWN ->
            (from == Action.POSSIBLY_DISPATCHED && to == Action.UNKNOWN && proof == Proof.UNCLASSIFIED) ||
            (to == Action.VERIFIED_EFFECT && proof == Proof.EVIDENCE_EFFECT) ||
            (to == Action.VERIFIED_NO_EFFECT && proof == Proof.EVIDENCE_NO_EFFECT)
        else -> false
    }
}
