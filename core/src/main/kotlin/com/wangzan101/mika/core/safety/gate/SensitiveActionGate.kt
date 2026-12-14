package com.wangzan101.mika.core.safety.gate

import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiElement
import java.security.MessageDigest
import java.util.UUID

enum class SensitiveReason(val humanOnly: Boolean = false) {
    PAYMENT(true), CREDENTIAL(true), PROTECTED_SCREEN(true), DESTRUCTIVE(true), ACCOUNT_SECURITY(true), OUTBOUND_BULK(true),
}
enum class PendingActionStatus { AWAITING_HUMAN, CLAIMED, REOBSERVE, CANCELLED }
enum class HumanRelease { APPROVE_ORIGINAL, HANDLED_OR_REOBSERVE, DENIED, UNAVAILABLE }
/** Stable, non-replayable boundaries understood by both single steps and composites. */
internal fun isSensitiveNonReplayCode(code: String?): Boolean = when (code) {
    "approval_unavailable", "sensitive_action_approval_unavailable",
    "sensitive_action_reobserve", "sensitive_action_outcome_unresolved" -> true
    else -> false
}

enum class GateResolution { EXECUTE_ONCE, REOBSERVE, CANCELLED, UNAVAILABLE }

data class PendingAction(
    val id: String,
    val runId: String,
    val step: Int,
    val actionDigest: String,
    val beforeSig: String?,
    val reason: SensitiveReason,
    val expiresAt: Long,
    val status: PendingActionStatus = PendingActionStatus.AWAITING_HUMAN,
)

/** Metadata only. Payload and screen text must never be stored in a pending record. */
interface PendingActionStore {
    /** Persistent compare-and-set, including insertion with expected = null. */
    fun putIf(id: String, expected: PendingActionStatus?, value: PendingAction): Boolean
}

interface SensitiveActionJournal {
    /** Returns an opaque key only after PREPARED and single-use IN_FLIGHT are durable. */
    suspend fun claim(runId: String, kind: SensitiveReason, targetDigest: String): String?
    /** A normal tool acknowledgement is not proof; unknown must not be retried. */
    suspend fun markOutcomeUnknown(runId: String, key: String)
}

class SensitiveActionGate(
    private val runId: String,
    private val store: PendingActionStore,
    private val now: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = 5 * 60_000L,
    private val journal: SensitiveActionJournal? = null,
) {
    fun open(step: Int, beforeSig: String?, reason: SensitiveReason): PendingAction {
        // A random nonce is used instead of hashing raw tool arguments, which can contain guesses of secrets.
        // It identifies this frozen call, not a cross-run idempotency key.
        val id = UUID.randomUUID().toString()
        val action = PendingAction(id, runId, step, digest("pending:$runId:$step:$id"), beforeSig, reason, now() + ttlMs)
        check(store.putIf(id, null, action))
        return action
    }

    @Suppress("UNUSED_PARAMETER")
    fun resolve(action: PendingAction, release: HumanRelease, currentSig: String?): GateResolution {
        require(action.runId == runId)
        val state = when {
            now() >= action.expiresAt || release == HumanRelease.DENIED || release == HumanRelease.UNAVAILABLE ->
                PendingActionStatus.CANCELLED
            // No classified sensitive action can execute the original frozen call.
            else -> PendingActionStatus.REOBSERVE
        }
        if (!store.putIf(action.id, PendingActionStatus.AWAITING_HUMAN, action.copy(status = state)))
            return GateResolution.UNAVAILABLE
        return when (state) {
            PendingActionStatus.CLAIMED -> GateResolution.UNAVAILABLE // Historical state only.
            PendingActionStatus.REOBSERVE -> GateResolution.REOBSERVE
            PendingActionStatus.CANCELLED -> if (release == HumanRelease.UNAVAILABLE && now() < action.expiresAt)
                GateResolution.UNAVAILABLE else GateResolution.CANCELLED
            PendingActionStatus.AWAITING_HUMAN -> error("not terminal")
        }
    }

    val journalsActions: Boolean get() = journal != null

    @Suppress("UNUSED_PARAMETER")
    suspend fun claimJournal(kind: SensitiveReason, pageSig: String, target: String): String? = null

    suspend fun markOutcomeUnknown(key: String) {
        journal?.markOutcomeUnknown(runId, key)
    }

    fun cancel(action: PendingAction) {
        store.putIf(action.id, PendingActionStatus.AWAITING_HUMAN, action.copy(status = PendingActionStatus.CANCELLED))
    }
}

/** Only deterministic screen semantics participate; no app IDs or model decision. */
object SensitiveActionRules {
    private val credential = Regex("password|passcode|security code|verification code|one[- ]time code|验证码|驗證碼|密码|密碼", RegexOption.IGNORE_CASE)
    private val account = Regex("change (your )?(password|e-?mail|security|phone)|disable (2fa|mfa)|reset password|account security|修改(密码|密碼|邮箱|郵箱|手机号)|更改(密码|密碼|邮箱|郵箱|手机号)|账号安全|帳號安全", RegexOption.IGNORE_CASE)
    private val destructive = Regex("(^|\\b)(uninstall|delete|remove account|factory reset)(\\b|$)|卸载|解除安裝|删除|刪除|恢复出厂", RegexOption.IGNORE_CASE)
    private val transfer = Regex("confirm transfer|bank transfer|send money|转账|轉帳|汇款|匯款", RegexOption.IGNORE_CASE)
    private val bulk = Regex("send to all|send to everyone|bulk send|broadcast|群发|群發|全部发送|全部發送", RegexOption.IGNORE_CASE)
    private fun UiElement.text() = if (secret) "" else listOf(name, placeholder.orEmpty()).joinToString(" ")
    private fun UiElement.isCredential() = secret || (editable && credential.containsMatchIn(text()))

    fun classify(screen: ScreenSnapshot?, target: UiElement?, hit: IrrevAction?, context: String = ""): SensitiveReason? {
        if (screen?.protected == true) return SensitiveReason.PROTECTED_SCREEN
        if (target?.isCredential() == true || screen?.elements?.any { it.focused && it.isCredential() } == true) return SensitiveReason.CREDENTIAL
        if (hit == IrrevAction.pay || hit == IrrevAction.order || transfer.containsMatchIn(context) || (screen != null && IrreversibleDetector.paymentPage(screen) != null))
            return SensitiveReason.PAYMENT
        if (account.containsMatchIn(context)) return SensitiveReason.ACCOUNT_SECURITY
        if (hit == IrrevAction.delete || destructive.containsMatchIn(context)) return SensitiveReason.DESTRUCTIVE
        if (bulk.containsMatchIn(context)) return SensitiveReason.OUTBOUND_BULK
        return null
    }

    /** A sensitive page is never captured for cloud upload. Usable redaction bounds come from the remaining text tree. */
    fun cloudCaptureAllowed(screen: ScreenSnapshot): Boolean = signature(screen) != null &&
        screen.elements.none { it.isCredential() || credential.containsMatchIn(it.text()) || transfer.containsMatchIn(it.text()) } &&
        IrreversibleDetector.paymentPage(screen) == null

    /** Fresh snapshot identity, deliberately independent of ephemeral snapshotId/ref. */
    fun signature(screen: ScreenSnapshot?): String? {
        if (screen == null || screen.protected || screen.changedDuringRead || !screen.hasWindow || screen.unreadableApp != null ||
            screen.packageName == null || screen.captureError != null || screen.elements.none(UiElement::meaningful)) return null
        val values = buildList {
            add(screen.packageName)
            add(screen.web.toString())
            add("${screen.width}:${screen.height}")
            screen.windows.forEach { add("${it.id}:${it.type}:${it.layer}:${it.packageName}:${it.active}:${it.focused}") }
            for (e in screen.elements) {
                add(e.role)
                add(if (e.isCredential()) "<redacted>" else e.name)
                add(if (e.isCredential()) "<redacted>" else e.placeholder.orEmpty())
                add("${e.bounds}:${e.resourceId}:${e.focused}:${e.states.sorted()}:${e.editable}:${e.clickable}")
            }
        }
        return digest(values.joinToString("") { "${it.length}:$it" })
    }
}

private fun digest(v: String): String =
    MessageDigest.getInstance("SHA-256").digest(v.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
