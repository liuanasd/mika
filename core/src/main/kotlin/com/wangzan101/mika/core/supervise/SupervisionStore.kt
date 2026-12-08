package com.wangzan101.mika.core.supervise

import com.wangzan101.mika.core.run.record.Redactor
import com.wangzan101.mika.core.workspace.AtomicFiles
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

/**
 * 监督授权、计划与纠偏三态账本：
 * 1. 按 (taskId, supervisorId) 签发可独立撤销的最小权限令牌，磁盘与内存只存 SHA-256 哈希；
 * 2. 以 `(taskId, guidanceId)` 幂等去重，断线重连后重发同一指导不会重复注入运行上下文；
 * 3. 跟踪每条指导 `received -> joined -> acted` 状态流转与执行证据。
 */
class SupervisionStore(
    private val file: File? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    @Serializable
    private data class DiskState(val grants: List<SupervisionGrant> = emptyList())

    private val lock = Any()
    private val rng = SecureRandom()
    private val json = Json { ignoreUnknownKeys = true }
    private val grants = LinkedHashMap<String, SupervisionGrant>()
    private val plans = HashMap<String, SupervisionPlan>()
    private val guidances = LinkedHashMap<String, MutableList<GuidanceStatus>>()

    init {
        load()
    }

    /** 为单个 [taskId] 授权指定监督者；返回包含一次性明文令牌的 [IssuedSupervisionGrant]。 */
    fun authorize(
        taskId: String,
        supervisorId: String,
        supervisorName: String,
        scopes: Set<SupervisionScope> = SupervisionScope.DEFAULT,
    ): IssuedSupervisionGrant {
        val cleanTask = taskId.trim()
        val cleanSupId = supervisorId.trim().ifEmpty { "supervisor" }
        val cleanSupName = supervisorName.trim().ifEmpty { cleanSupId }
        require(cleanTask.isNotEmpty()) { "taskId is required" }
        require(scopes.isNotEmpty()) { "At least one scope is required" }
        val rawToken = generateToken()
        val grant = SupervisionGrant(
            grantId = "sg-" + UUID.randomUUID().toString().replace("-", "").take(16),
            taskId = cleanTask,
            supervisorId = cleanSupId,
            supervisorName = cleanSupName,
            tokenHash = sha256Hex(rawToken),
            scopes = scopes,
            createdAtMs = clock(),
            revokedAtMs = null,
        )
        synchronized(lock) {
            grants[grant.grantId] = grant
            saveLocked()
        }
        return IssuedSupervisionGrant(grant, rawToken)
    }

    /** 按授权编号撤销：撤销后立即失效，无法再读进度或发送指导。 */
    fun revoke(grantId: String): Boolean = synchronized(lock) {
        val old = grants[grantId] ?: return false
        if (!old.active) return false
        grants[grantId] = old.copy(revokedAtMs = clock())
        saveLocked()
        true
    }

    /** 撤销某任务下指定监督者的全部有效授权。 */
    fun revokeSupervisor(taskId: String, supervisorId: String): Int = synchronized(lock) {
        val now = clock()
        var count = 0
        for ((id, g) in grants) {
            if (g.taskId == taskId && g.supervisorId == supervisorId && g.active) {
                grants[id] = g.copy(revokedAtMs = now)
                count++
            }
        }
        if (count > 0) saveLocked()
        count
    }

    fun listGrants(taskId: String? = null): List<SupervisionGrant> = synchronized(lock) {
        grants.values.filter { taskId == null || it.taskId == taskId }.sortedByDescending { it.createdAtMs }
    }

    enum class AuthOutcomeKind { OK, INVALID_OR_REVOKED, FORBIDDEN_TASK, FORBIDDEN_SCOPE }

    data class AuthOutcome(val kind: AuthOutcomeKind, val grant: SupervisionGrant? = null)

    /** 仅验证令牌是否有效且未撤销（用于监督页登录握手），不会越权暴露其他任务。 */
    fun authenticateSession(rawToken: String?): SupervisionGrant? {
        val candidate = rawToken?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val digest = sha256Bytes(candidate)
        return synchronized(lock) {
            grants.values.firstOrNull { g ->
                g.active && constantTimeMatch(digest, g.tokenHash)
            }
        }
    }

    /** 验证访问特定 [taskId] 与 [required] 权限作用域的请求。 */
    fun authenticate(rawToken: String?, taskId: String, required: SupervisionScope): AuthOutcome {
        val grant = authenticateSession(rawToken) ?: return AuthOutcome(AuthOutcomeKind.INVALID_OR_REVOKED)
        if (grant.taskId != taskId) return AuthOutcome(AuthOutcomeKind.FORBIDDEN_TASK, grant)
        if (required !in grant.scopes) return AuthOutcome(AuthOutcomeKind.FORBIDDEN_SCOPE, grant)
        return AuthOutcome(AuthOutcomeKind.OK, grant)
    }

    fun setPlan(taskId: String, plan: SupervisionPlan) {
        synchronized(lock) { plans[taskId] = plan }
    }

    fun planOf(taskId: String): SupervisionPlan? = synchronized(lock) { plans[taskId] }

    fun findGuidance(taskId: String, guidanceId: String): GuidanceStatus? = synchronized(lock) {
        guidances[taskId]?.firstOrNull { it.guidanceId == guidanceId }
    }

    fun guidancesOf(taskId: String): List<GuidanceStatus> = synchronized(lock) {
        guidances[taskId]?.toList().orEmpty()
    }

    /**
     * 幂等提交监督指导：
     * - 同 `(taskId, guidanceId)` 已存在时直接返回 [GuidanceSubmissionResult.Deduplicated]，绝不重复投递；
     * - 否则调用 [deliver] 注入正在运行的原任务，成功则记为 [GuidanceState.RECEIVED]。
     */
    fun submitGuidance(
        taskId: String,
        guidance: SupervisionGuidance,
        deliver: (messageId: String, prompt: String) -> Boolean,
    ): GuidanceSubmissionResult = synchronized(lock) {
        val list = guidances.getOrPut(taskId) { mutableListOf() }
        list.firstOrNull { it.guidanceId == guidance.guidanceId }?.let { existing ->
            return@synchronized GuidanceSubmissionResult.Deduplicated(existing)
        }
        val messageId = MESSAGE_PREFIX + guidance.guidanceId
        if (!deliver(messageId, guidance.toSteerPrompt())) {
            return@synchronized GuidanceSubmissionResult.NotRunning
        }
        val status = GuidanceStatus(
            guidanceId = guidance.guidanceId,
            messageId = messageId,
            supervisorId = guidance.supervisorId,
            observed = guidance.observed,
            whyPivot = guidance.whyPivot,
            nextStep = guidance.nextStep,
            proof = guidance.proof,
            state = GuidanceState.RECEIVED,
            receivedAtMs = clock(),
        )
        list += status
        GuidanceSubmissionResult.Accepted(status)
    }

    /** `steer_received` 事件触发：监督指导已正式加入模型上下文。 */
    fun markJoined(taskId: String, messageId: String, atMs: Long = clock()) {
        synchronized(lock) {
            val list = guidances[taskId] ?: return
            for (i in list.indices) {
                val g = list[i]
                if (g.messageId == messageId && g.state == GuidanceState.RECEIVED) {
                    list[i] = g.copy(state = GuidanceState.JOINED, joinedAtMs = atMs)
                }
            }
        }
    }

    /** 模型在指导加入上下文后实际执行了工具或交付了最终回答：推进为 [GuidanceState.ACTED] 并记录证据。 */
    fun markActed(taskId: String, step: Int?, toolOrAction: String, evidence: String, atMs: Long = clock()) {
        val cleanTool = Redactor.text(toolOrAction).take(120)
        val cleanEvidence = Redactor.text(evidence).trim().ifEmpty { cleanTool }.take(500)
        synchronized(lock) {
            val list = guidances[taskId] ?: return
            for (i in list.indices) {
                val g = list[i]
                if (g.state == GuidanceState.JOINED) {
                    list[i] = g.copy(
                        state = GuidanceState.ACTED,
                        actedAtMs = atMs,
                        actedStep = step ?: g.actedStep,
                        actedTool = cleanTool,
                        evidence = cleanEvidence,
                    )
                }
            }
        }
    }

    /** 任务结束收尾：已加入上下文且任务顺利产出的记为已执行（含答案摘要证据），尚未进入上下文的标为未生效。 */
    fun markEnded(taskId: String, finalAnswer: String?, succeeded: Boolean, atMs: Long = clock()) {
        synchronized(lock) {
            val list = guidances[taskId] ?: return
            val snippet = finalAnswer?.trim()?.takeIf { it.isNotEmpty() }?.let { Redactor.text(it).take(400) }
            for (i in list.indices) {
                val g = list[i]
                when (g.state) {
                    GuidanceState.JOINED -> if (succeeded && snippet != null) {
                        list[i] = g.copy(
                            state = GuidanceState.ACTED,
                            actedAtMs = atMs,
                            actedTool = "final_answer",
                            evidence = snippet,
                        )
                    }
                    GuidanceState.RECEIVED -> {
                        list[i] = g.copy(state = GuidanceState.NOT_APPLIED)
                    }
                    GuidanceState.ACTED, GuidanceState.NOT_APPLIED -> Unit
                }
            }
        }
    }

    /** 合并手机实时快照与监督计划、指导状态，输出脱敏后的单任务视图。 */
    fun viewOf(snapshot: SupervisedTaskSnapshot): SupervisedTaskView = synchronized(lock) {
        SupervisedTaskView(
            taskId = snapshot.taskId,
            goal = snapshot.goal,
            status = snapshot.status,
            currentStep = snapshot.currentStep,
            currentActivity = snapshot.currentActivity,
            completedItems = snapshot.completedItems,
            blockers = snapshot.blockers,
            evidence = snapshot.evidence,
            plan = plans[snapshot.taskId],
            guidances = guidances[snapshot.taskId]?.toList().orEmpty(),
            wakeReason = snapshot.wakeReason,
            wakeDetail = snapshot.wakeDetail,
            needsPhoneApproval = snapshot.needsPhoneApproval,
        )
    }

    private fun load() {
        val target = file ?: return
        if (!target.isFile) return
        val loaded = runCatching { json.decodeFromString<DiskState>(target.readText(Charsets.UTF_8)) }.getOrNull() ?: return
        synchronized(lock) {
            loaded.grants.forEach { grants[it.grantId] = it }
        }
    }

    private fun saveLocked() {
        val target = file ?: return
        target.parentFile?.mkdirs()
        val encoded = json.encodeToString(DiskState(grants.values.toList()))
        AtomicFiles.write(
            target,
            encoded.toByteArray(Charsets.UTF_8),
            durable = false,
            move = AtomicFiles.Move.AtomicThenRename,
            fallback = AtomicFiles.Fallback.WriteDirect,
        )
    }

    private fun generateToken(): String {
        val bytes = ByteArray(32)
        rng.nextBytes(bytes)
        return "sup_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    companion object {
        const val MESSAGE_PREFIX = "sup:"

        internal fun sha256Bytes(token: String): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))

        internal fun sha256Hex(token: String): String =
            sha256Bytes(token).joinToString("") { "%02x".format(it.toInt() and 0xff) }

        internal fun constantTimeMatch(digest: ByteArray, hexHash: String): Boolean {
            if (hexHash.length != digest.size * 2) return false
            val expected = ByteArray(digest.size)
            for (i in expected.indices) {
                val hi = Character.digit(hexHash[i * 2], 16)
                val lo = Character.digit(hexHash[i * 2 + 1], 16)
                if (hi < 0 || lo < 0) return false
                expected[i] = ((hi shl 4) or lo).toByte()
            }
            return MessageDigest.isEqual(digest, expected)
        }
    }
}
