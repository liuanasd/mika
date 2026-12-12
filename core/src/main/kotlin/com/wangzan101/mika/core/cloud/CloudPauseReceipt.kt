package com.wangzan101.mika.core.cloud

import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private fun pauseDigest(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8))
    .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

internal fun pauseClaimRef(task: String, request: String): String =
    pauseDigest("mika/pause/claim/v1\n$task\n$request")

/**
 * Single-use local expectation, never a replay instruction. Only the bounded
 * proof is returned; the nonce is not included in history, logs or telemetry.
 * No receipt can assert what Android did after Relay committed a state.
 */
class CloudPauseChange private constructor(
    private val assignment: CloudAssignment,
    val paused: Boolean,
    val revision: Long,
    previousEpoch: Long,
    claim: String,
) {
    val epoch = previousEpoch + 1
    private val status = if (paused) "PAUSED_FOR_HUMAN" else "RUNNING"
    private val nonce = UUID.randomUUID().toString().replace("-", "")
    internal val payload = buildJsonObject {
        put("claim_ref", claim)
        put("from_epoch", previousEpoch)
        put("revision", revision)
        put("nonce", nonce)
    }
    internal val expected = buildJsonObject {
        put("epoch", epoch)
        put("revision", revision)
        put("proof", pauseDigest("mika/pause/receipt/v1\n$claim\n$status\n$previousEpoch\n$revision\n$nonce"))
    }

    internal fun isFor(taskId: String, hold: Boolean) = taskId == assignment.taskId && hold == paused

    fun matches(current: CloudAssignment, read: CloudStatusRead): Boolean =
        current === assignment && !read.controlOnly && read.task.taskId == assignment.taskId &&
            read.task.workflowId == assignment.workflow.id && read.task.workflowVersion == assignment.workflow.version &&
            read.task.status == status && read.pauseAck == expected

    companion object {
        fun prepare(assignment: CloudAssignment, paused: Boolean, revision: Long, epoch: Long): CloudPauseChange? =
            assignment.pauseClaim?.let { claim ->
                require(revision in 1L..9_007_199_254_740_991L && epoch in 1L until 9_007_199_254_740_991L)
                CloudPauseChange(assignment, paused, revision, epoch, claim)
            }
    }
}
