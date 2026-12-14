package com.wangzan101.mika.core.cloud

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

private val activeStates = setOf("QUEUED", "RUNNING", "PAUSED_FOR_HUMAN")

/** Nullable deserialization alone loses the distinction between absent and explicit null. */
internal fun decodeDeviceLock(raw: String, negotiated: Boolean): CloudDevice {
    val wire = CloudWorkflow.wire
    val root = wire.parseToJsonElement(raw) as JsonObject
    val account = wire.decodeFromJsonElement(CloudDevice.serializer(), root)
    if (!negotiated || account.lockState == "UNKNOWN") return account.copy(lockState = "UNKNOWN", lockEpoch = null)
    require(root.toString() == raw.trimEnd('\r', '\n') && root["device_id"] == JsonPrimitive(account.id))
    val epoch = requireNotNull(account.lockEpoch)
    require(epoch > 0 && root["lock_epoch"] == JsonPrimitive(epoch))
    when (account.lockState) {
        "FREE" -> require(root["active_task"] == JsonNull)
        "BUSY" -> {
            val active = requireNotNull(account.activeTask)
            val holder = root["active_task"] as JsonObject
            require(CloudTaskReceipt.ID.matches(active.taskId) && holder["task_id"] == JsonPrimitive(active.taskId) &&
                active.status in activeStates && holder["status"] == JsonPrimitive(active.status))
        }
        else -> throw CloudHttpError(503, "LOCK_STATE_UNAVAILABLE")
    }
    return account
}

internal data class ResidualStatus(val status: String, val legacy: CloudTaskReceipt? = null, val step: Int? = null)

internal fun planResidualStatus(root: JsonObject, raw: String, taskId: String): ResidualStatus {
    // writePlanV2Projection: neither a task ID prefix nor control_only alone
    // identifies V2. Legacy cutover receipts may also carry control_only.
    require(root.toString() == raw.trimEnd('\r', '\n') && root["task_id"] == JsonPrimitive(taskId) &&
        root["control_only"] == JsonPrimitive(true) && "workflow_id" !in root && "workflow_version" !in root)
    val step = requireNotNull((root["step"] as? JsonPrimitive)?.intOrNull)
    require(step >= 0 && root["step"] == JsonPrimitive(step))
    val state = when (root["status"]) {
        JsonPrimitive("CONTROL_ONLY") -> when (root["relay_status"]) {
            JsonPrimitive("RUNNING") -> "RUNNING"
            JsonPrimitive("PAUSED_FOR_HUMAN") -> "PAUSED_FOR_HUMAN"
            else -> error("INVALID_CONTROL_RECEIPT")
        }
        JsonPrimitive("CANCELLED") -> "CANCELLED".also { require("relay_status" !in root) }
        else -> error("INVALID_CONTROL_RECEIPT")
    }
    return ResidualStatus(state, step = step)
}

/** Proof is returned only after one routed POST, independent read-back of that
 * exact task, and a fresh, negotiated FREE projection from the same account. */
class ResidualCancellation internal constructor(val account: CloudDevice, val legacyReceipt: CloudTaskReceipt?)

private suspend fun <T> observedOrNull(read: suspend () -> T): T? = try {
    read()
} catch (cancel: CancellationException) {
    throw cancel
} catch (_: Exception) {
    null
}

suspend fun CloudApi.cancelResidual(observed: CloudDevice, refresh: suspend () -> CloudDevice?): ResidualCancellation? {
    val holder = observed.activeTask ?: return null
    val epoch = observed.lockEpoch ?: return null
    if (observed.lockState != "BUSY" || epoch !in 1 until Long.MAX_VALUE || holder.status !in activeStates) return null
    val before = refresh() ?: return null
    if (before.id != observed.id || before.lockState != "BUSY" ||
        before.activeTask != holder || before.lockEpoch != epoch) return null
    val id = holder.taskId
    val source = observedOrNull { residualStatus(id) } ?: return null
    if (source.status != holder.status) return null
    val key = CloudApi.newRequestId()
    val accepted = observedOrNull {
        if (source.legacy != null) cancelAndInspect(id, epoch, key)
        else {
            val reply = cancelPlanV2(id, epoch, key)
            reply["task_id"] == JsonPrimitive(id) && reply["state"] == JsonPrimitive("CANCELLED") &&
                reply["step"] == JsonPrimitive(source.step) && "status" !in reply
        }
    }
    // Even when the POST failed, reconcile without resending it, switching
    // protocols, promoting a tombstone, or fabricating a terminal receipt.
    val after = observedOrNull { residualStatus(id) }
    val free = refresh() ?: return null
    if (accepted != true || after?.status != "CANCELLED" || after.step != source.step ||
        after.legacy?.workflowId != source.legacy?.workflowId ||
        after.legacy?.workflowVersion != source.legacy?.workflowVersion ||
        free.id != observed.id || free.lockState != "FREE" || free.activeTask != null ||
        free.lockEpoch != epoch + 1) return null
    return ResidualCancellation(free, after.legacy)
}
