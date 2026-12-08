package com.wangzan101.mika.core.supervise

import com.wangzan101.mika.core.remote.RemoteText
import com.wangzan101.mika.core.run.record.Redactor
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** 单任务监督最小权限作用域：按任务与监督者隔离，默认不含整机历史、设置、远程控制等权限。 */
@Serializable
enum class SupervisionScope(val wire: String) {
    READ_TASK("read_task"),
    STEER_TASK("steer_task"),
    ;

    companion object {
        val DEFAULT: Set<SupervisionScope> = setOf(READ_TASK, STEER_TASK)
    }
}

/**
 * 监督纠偏三态生命周期：
 * - [RECEIVED]：指导已进入目标任务收件箱（尚未进入下一次模型上下文）
 * - [JOINED]：已加入任务上下文（模型已收到 `<user_interjection>`，但尚未产生执行证据）
 * - [ACTED]：工作 AI 已按指导实际执行并产生真实工具/结果证据（仅此态算纠偏成功）
 * - [NOT_APPLIED]：任务在指导加入上下文前已结束/停止，未生效
 */
@Serializable
enum class GuidanceState(val wire: String) {
    RECEIVED("received"),
    JOINED("joined"),
    ACTED("acted"),
    NOT_APPLIED("not_applied"),
}

/** 强模型唤起条件：正常执行时为 [NONE]（不打扰）；仅在卡住、需手机审批或准备结束时唤起。 */
@Serializable
enum class WakeReason(val wire: String) {
    NONE("none"),
    STUCK("stuck"),
    APPROVAL_NEEDED("approval_needed"),
    READY_TO_FINISH("ready_to_finish"),
}

/** 机主签发的单任务监督授权记录（仅持久化令牌哈希，绝不保存明文令牌）。 */
@Serializable
data class SupervisionGrant(
    val grantId: String,
    val taskId: String,
    val supervisorId: String,
    val supervisorName: String,
    val tokenHash: String,
    val scopes: Set<SupervisionScope> = SupervisionScope.DEFAULT,
    val createdAtMs: Long,
    val revokedAtMs: Long? = null,
) {
    val active: Boolean get() = revokedAtMs == null
}

/** 非 data class，防止 toString() 意外把一次性原始令牌打进日志。 */
class IssuedSupervisionGrant(val grant: SupervisionGrant, val rawToken: String)

/** 开工前/阶段中监督 AI 给定的路线、检查点与验收条件。 */
@Serializable
data class SupervisionPlan(
    val taskType: String,
    val route: List<String> = emptyList(),
    val checkpoints: List<String> = emptyList(),
    val acceptanceCriteria: List<String> = emptyList(),
    val updatedAtMs: Long,
    val updatedBy: String,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("task_type", Redactor.text(taskType).take(120))
        putJsonArray("route") { route.take(20).forEach { add(Redactor.text(it).take(300)) } }
        putJsonArray("checkpoints") { checkpoints.take(20).forEach { add(Redactor.text(it).take(300)) } }
        putJsonArray("acceptance_criteria") { acceptanceCriteria.take(20).forEach { add(Redactor.text(it).take(300)) } }
        put("updated_at_ms", updatedAtMs)
        put("updated_by", Redactor.text(updatedBy).take(80))
    }
}

/** 监督 AI 发给正在运行任务的结构化单步纠偏指导。 */
data class SupervisionGuidance(
    val guidanceId: String,
    val observed: String,
    val whyPivot: String,
    val nextStep: String,
    val proof: String,
    val supervisorId: String,
    val createdAtMs: Long,
) {
    /** 组装为发送给工作 AI 的高优先级转向提示，显式禁止擅自篡改用户原始目标。 */
    fun toSteerPrompt(): String = buildString {
        appendLine("[监督指导 #$guidanceId｜来自获授权监督者 ${supervisorId}]")
        appendLine("发现了什么：${observed.trim()}")
        appendLine("为什么换方向：${whyPivot.trim()}")
        appendLine("下一步只做什么：${nextStep.trim()}")
        appendLine("用什么证明做对了：${proof.trim()}")
        append("约束：严格围绕用户原始目标执行，不得擅自改变用户目标；必须在下一步优先落实本指导并提供上述验证证据。")
    }
}

/** 单条监督指导在工作任务中的状态与核验证据。 */
@Serializable
data class GuidanceStatus(
    val guidanceId: String,
    val messageId: String,
    val supervisorId: String,
    val observed: String,
    val whyPivot: String,
    val nextStep: String,
    val proof: String,
    val state: GuidanceState,
    val receivedAtMs: Long,
    val joinedAtMs: Long? = null,
    val actedAtMs: Long? = null,
    val actedStep: Int? = null,
    val actedTool: String? = null,
    val evidence: String? = null,
) {
    /** 只有工作 AI 已按指导实际执行且具备具体证据时，才算纠偏成功。 */
    val courseCorrectionSucceeded: Boolean
        get() = state == GuidanceState.ACTED && !evidence.isNullOrBlank()

    fun toJson(): JsonObject = buildJsonObject {
        put("guidance_id", guidanceId)
        put("message_id", messageId)
        put("supervisor_id", Redactor.text(supervisorId).take(80))
        put("observed", Redactor.text(observed).take(500))
        put("why_pivot", Redactor.text(whyPivot).take(500))
        put("next_step", Redactor.text(nextStep).take(800))
        put("proof", Redactor.text(proof).take(500))
        put("state", state.wire)
        put("course_correction_succeeded", courseCorrectionSucceeded)
        put("received_at_ms", receivedAtMs)
        joinedAtMs?.let { put("joined_at_ms", it) }
        actedAtMs?.let { put("acted_at_ms", it) }
        actedStep?.let { put("acted_step", it) }
        actedTool?.let { put("acted_tool", Redactor.text(it).take(120)) }
        evidence?.let { put("evidence", Redactor.text(it).take(500)) }
    }
}

/** 脱敏后的单步证据条目（不包含敏感输入明文、令牌或无关整机历史）。 */
data class SupervisedEvidence(
    val kind: String,
    val step: Int?,
    val label: String,
    val summary: String,
    val atMs: Long,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("kind", kind)
        step?.let { put("step", it) }
        put("label", Redactor.text(label).take(120))
        put("summary", RemoteText.clip(Redactor.text(summary), 600).text)
        put("at_ms", atMs)
    }
}

/** 任务宿主提供给监督层的单任务只读实时快照。 */
data class SupervisedTaskSnapshot(
    val taskId: String,
    val goal: String,
    val status: String,
    val currentStep: Int,
    val currentActivity: String?,
    val completedItems: List<String>,
    val blockers: List<String>,
    val evidence: List<SupervisedEvidence>,
    val wakeReason: WakeReason,
    val wakeDetail: String?,
    val needsPhoneApproval: Boolean = false,
    val runId: String? = null,
    val conversationId: String? = null,
)

/** 返回给监督页 / 监督 AI 的脱敏、单任务隔离视图。 */
data class SupervisedTaskView(
    val taskId: String,
    val goal: String,
    val status: String,
    val currentStep: Int,
    val currentActivity: String?,
    val completedItems: List<String>,
    val blockers: List<String>,
    val evidence: List<SupervisedEvidence>,
    val plan: SupervisionPlan?,
    val guidances: List<GuidanceStatus>,
    val wakeReason: WakeReason,
    val wakeDetail: String?,
    val wakeMode: String = "pull_on_page",
    val needsPhoneApproval: Boolean = false,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("task_id", taskId)
        put("goal", RemoteText.clip(Redactor.text(goal), 1_000).text)
        put("status", status)
        put("current_step", currentStep)
        currentActivity?.takeIf { it.isNotBlank() }?.let {
            put("current_activity", RemoteText.clip(Redactor.text(it), 300).text)
        }
        putJsonArray("completed_items") {
            completedItems.take(20).forEach { add(RemoteText.clip(Redactor.text(it), 300).text) }
        }
        putJsonArray("blockers") {
            blockers.take(10).forEach { add(RemoteText.clip(Redactor.text(it), 400).text) }
        }
        putJsonArray("evidence") {
            evidence.takeLast(20).forEach { add(it.toJson()) }
        }
        plan?.let { put("plan", it.toJson()) }
        putJsonArray("guidances") {
            guidances.takeLast(30).forEach { add(it.toJson()) }
        }
        putJsonObject("wake") {
            put("reason", wakeReason.wire)
            put("should_wake", wakeReason != WakeReason.NONE)
            put("mode", wakeMode)
            wakeDetail?.takeIf { it.isNotBlank() }?.let {
                put("detail", RemoteText.clip(Redactor.text(it), 300).text)
            }
        }
        put("needs_phone_approval", needsPhoneApproval)
    }
}

sealed interface GuidanceSubmissionResult {
    data class Accepted(val status: GuidanceStatus) : GuidanceSubmissionResult
    data class Deduplicated(val status: GuidanceStatus) : GuidanceSubmissionResult
    data object NotRunning : GuidanceSubmissionResult
}

/** 任务运行层向监督网关提供的单任务隔离端口（仅限查该任务进度与向该运行中任务注入指导）。 */
interface SupervisionPort {
    fun snapshot(taskId: String): SupervisedTaskSnapshot?

    /** 将监督指导注入同一 [taskId] 正在运行的收件箱；不会新建任务，任务未运行或已结束时返回 false。 */
    fun steerSupervised(taskId: String, messageId: String, prompt: String): Boolean
}
