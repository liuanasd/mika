package com.wangzan101.mika.cloud

import com.wangzan101.mika.core.cloud.CloudGuardEvent
import com.wangzan101.mika.core.cloud.CloudTaskReceipt
import com.wangzan101.mika.core.cloud.CloudUserRating
import com.wangzan101.mika.core.cloud.CloudWorkflow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.security.MessageDigest

/** Server receipt metadata only. receivedAtMs is first observed on this phone, not a server timestamp. */
@Serializable
internal data class CloudReceiptEntry(
    val taskId: String,
    val workflowId: String,
    val workflowVersion: Int,
    val status: String,
    val receivedAtMs: Long,
    val checkedAtMs: Long,
    val refreshUnavailable: Boolean = false,
    val userFeedback: String? = null,
    val publicSummary: String? = null,
    val guardEvents: List<CloudGuardEvent> = emptyList(),
    val guardCount: Int = 0,
) {
    val inProgress: Boolean get() = status in setOf("QUEUED", "RUNNING", "PAUSED_FOR_HUMAN", "CONTROL_ONLY")
    fun valid() = CloudTaskReceipt(taskId, workflowId, workflowVersion, status).isStatusProjection() &&
        receivedAtMs > 0 && checkedAtMs >= receivedAtMs && guardCount in guardEvents.size..30 &&
        guardEvents.all { CloudTaskReceipt.publicEvent(it) } &&
        (publicSummary == null || CloudTaskReceipt(taskId, workflowId, workflowVersion, status, publicSummary).publicSummary == publicSummary) &&
        (userFeedback == null || CloudUserRating.entries.any { it.wireValue == userFeedback })
}

/** Scoped to a backend-authenticated device identity. Nothing in here accepts a goal, model prompt, screenshot or credential. */
internal class CloudReceiptHistory(
    private val read: (String) -> String?,
    private val write: (String, String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val current = MutableStateFlow(emptyList<CloudReceiptEntry>())
    val entries = current.asStateFlow()
    private var owner: String? = null
    private var key: String? = null

    @Synchronized fun bind(device: String?) {
        val scope = scopeKey(device)
        if (owner == device && key == scope) return
        owner = device
        load(scope)
    }

    /** A previously bound encrypted account can view historical rows while offline, never submit or change them. */
    @Synchronized fun restoreCached(scope: String?) {
        if (owner == null && scope != null && Regex("[0-9a-f]{64}").matches(scope)) load(scope)
    }

    private fun load(scope: String?) {
        key = scope
        current.value = scope?.let { k -> runCatching {
            read(k)?.takeIf { it.length <= 64 * 1024 }?.let { CloudWorkflow.wire.decodeFromString<List<CloudReceiptEntry>>(it) }
                ?.filter { it.valid() }?.distinctBy { it.taskId }?.sortedByDescending { it.receivedAtMs }?.take(LIMIT)
        }.getOrNull() }.orEmpty()
    }

    @Synchronized fun record(device: String?, data: CloudTaskReceipt, observedAtMs: Long = clock()) {
        if (device == null || device != owner || !data.isStatusProjection()) return
        val old = current.value.firstOrNull { it.taskId == data.taskId }
        if (old != null && (old.workflowId != data.workflowId || old.workflowVersion != data.workflowVersion ||
                observedAtMs < old.checkedAtMs || (!old.inProgress && old.status != data.status) ||
                (old.status == "CONTROL_ONLY" && data.status in setOf("RUNNING", "PAUSED_FOR_HUMAN")) ||
                (old.status != "QUEUED" && data.status == "QUEUED"))) return
        val observed = observedAtMs.coerceAtLeast(1)
        val previous = old?.takeIf { it.status == data.status }
        val events = data.publicGuardEvents
        val entry = CloudReceiptEntry(data.taskId, data.workflowId, data.workflowVersion, data.status,
            old?.receivedAtMs ?: observed, observed, userFeedback = old?.userFeedback,
            publicSummary = data.publicSummary ?: previous?.publicSummary,
            guardEvents = events.ifEmpty { previous?.guardEvents.orEmpty() },
            guardCount = if (events.isEmpty()) previous?.guardCount ?: 0 else events.size)
        replace(entry)
    }

    @Synchronized fun unavailable(device: String?, taskId: String, attemptedAt: Long) {
        if (device == null || device != owner) return
        val old = current.value.firstOrNull { it.taskId == taskId } ?: return
        if (old.inProgress && !old.refreshUnavailable && old.checkedAtMs <= attemptedAt) replace(old.copy(refreshUnavailable = true))
    }

    /** Called only after the server acknowledges this exact device, task and subjective rating. */
    @Synchronized fun rated(device: String?, taskId: String, rating: CloudUserRating) {
        if (device == null || device != owner) return
        val old = current.value.firstOrNull { it.taskId == taskId } ?: return
        if (!old.inProgress) replace(old.copy(userFeedback = rating.wireValue))
    }

    private fun replace(entry: CloudReceiptEntry) {
        val k = key ?: return
        val updated = (listOf(entry) + current.value.filterNot { it.taskId == entry.taskId })
            .sortedByDescending { it.receivedAtMs }.take(LIMIT)
        current.value = updated
        // A full disk cannot turn an accepted task back into a failure and invite duplicate dispatch.
        // Retain all live events while the app is open, and only the three newest per task in the bounded offline history.
        runCatching { write(k, CloudWorkflow.wire.encodeToString(updated.map { it.copy(guardEvents = it.guardEvents.takeLast(3)) })) }
    }

    companion object {
        const val LIMIT = 50
        fun scopeKey(device: String?) = device?.takeIf(String::isNotBlank)?.let {
            MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { byte -> "%02x".format(byte) }
        }
    }
}
