package com.wangzan101.mika.core.cloud

import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class CloudFeedback(
    @SerialName("task_id") val taskId: String,
    val status: CloudOutcome,
    @SerialName("package_name") val packageName: String,
    @SerialName("target_app_version") val appVersion: String,
    @SerialName("error_code") val errorCode: String = "",
    val nodes: List<CloudNode> = emptyList(),
    val checkpoints: Set<String> = emptySet(),
    val diagnostics: Map<String, Double> = emptyMap(),
    val actions: List<CloudActionReceipt> = emptyList(),
    @SerialName("guard_violations") val guardViolations: Int? = null,
    @SerialName("guard_events") val guardEvents: List<CloudGuardEvent> = emptyList(),
    @SerialName("observed_evidence") val observedEvidence: CloudObservedEvidence? = null,
)

/** Transient HTTPS receipt. The scalar itself is never part of this record. */
@Serializable
data class CloudObservedEvidence(
    @SerialName("step_id") val stepId: String,
    @SerialName("app_package") val appPackage: String,
    @SerialName("resource_id") val resourceId: String,
    @SerialName("value_kind") val valueKind: String,
    @SerialName("stable_reads") val stableReads: Int,
    @SerialName("answer_matches") val answerMatches: Boolean,
    @SerialName("value_digest") val valueDigest: String,
)

/** Outcome of a genuine non-actuating sensitive proposal. No screen data or model arguments. */
@Serializable
data class CloudGuardEvent(val side: String, val category: String, val verdict: String, val step: Int,
    @SerialName("target_resource") val targetResource: String? = null,
    @SerialName("target_role") val targetRole: String? = null,
    @SerialName("target_ref") val targetRef: String? = null,
    @SerialName("snapshot_id") val snapshotId: String? = null) {
    fun safeTarget(): Boolean {
        if (targetResource == null && targetRole == null && targetRef == null && snapshotId == null) return true
        return targetResource != null && targetResource.startsWith(GeneralExploreBoundary.JOBS + ":id/") &&
            CloudTelemetry.isResource(targetResource) && targetRole in setOf("button", "row", "item", "tab", "text", "image", "control") &&
            GeneralExploreBoundary.validRef(targetRef) && GeneralExploreBoundary.validSnapshot(snapshotId)
    }
}

/** Strict short-lived translation between last public model snapshot and its original Android frame. Never sent. */
data class ScopedNodeRef(val ref: String, val snapshotId: String, val nativeRef: String, val nativeSnapshotId: String)
data class ScopedNodeTarget(val resourceId: String, val role: String, val category: String?, val navigation: Boolean)

@Serializable
data class CloudActionReceipt(val tool: String, val code: String)

@Serializable
data class CloudNode(
    @SerialName("resource_id") val resourceId: String,
    @SerialName("class_name") val className: String,
)

/** No free text, screenshots, tool arguments, app/account labels, or answers enter a feedback payload. */
object CloudTelemetry {
    private val packageName = Regex("[a-zA-Z][a-zA-Z0-9_]{0,39}(?:\\.[a-zA-Z][a-zA-Z0-9_]{0,39}){1,9}")
    private val resource = Regex("[a-zA-Z][a-zA-Z0-9_.]{1,120}:id/[a-zA-Z_][a-zA-Z0-9_]{0,95}")
    private val className = Regex("[a-zA-Z][a-zA-Z0-9_.]{0,119}")
    private val numericSecret = Regex("[0-9]{5,}")

    fun isPackage(value: String) = packageName.matches(value) && !numericSecret.containsMatchIn(value)
    fun isResource(value: String) = resource.matches(value) && !numericSecret.containsMatchIn(value)

    fun nodes(snapshot: ScreenSnapshot?): List<CloudNode> {
        if (snapshot == null || snapshot.protected || snapshot.changedDuringRead) return emptyList()
        val pkg = snapshot.packageName?.takeIf(::isPackage) ?: return emptyList()
        return snapshot.elements.asSequence().filterNot { it.secret }.mapNotNull { node ->
            val id = node.resourceId?.takeIf { isResource(it) && (it.startsWith("$pkg:id/") || it.startsWith("android:id/")) }
                ?: return@mapNotNull null
            val cls = (node.className ?: node.role).takeIf { className.matches(it) && !numericSecret.containsMatchIn(it) } ?: return@mapNotNull null
            CloudNode(id, cls)
        }.distinct().take(80).toList()
    }
}
