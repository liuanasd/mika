package com.wangzan101.mika.core.cloud

import com.wangzan101.mika.core.action.ConfirmDecision
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.safety.gate.GateTarget
import com.wangzan101.mika.core.safety.gate.IrrevAction
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Device-side upper bound, not a set of rights granted by a model, screen or server.
 * The first profile has no automatic write primitive. A human handoff never grants the
 * frozen call permission to interact with the phone; resuming only requests a fresh read.
 */
object GeneralExploreBoundary {
    const val ID = "general_explore"
    const val PROFILE = "settings_readonly_v1"
    const val SCOPED_PROFILE = "read_only_scoped_v3"
    const val JOBS_SIGNER = "02ae074095c0bc33dbd431355b565a171cb817a5d0152cd7920af0f75f022c2c"
    const val JOBS = "com.hpbr.bosszhipin"
    const val SETTINGS = "com.android.settings"
    val readActions = setOf("android.settings.SETTINGS", "android.settings.INTERNAL_STORAGE_SETTINGS",
        "android.settings.BATTERY_SAVER_SETTINGS", "android.settings.DEVICE_INFO_SETTINGS")
    val allowedTools = setOf("phone_launch_app", "phone_open_link", "phone_observe", "phone_list_elements",
        "phone_scroll", "end_not_done")
    val navigationTools = allowedTools + "phone_tap"
    private val navRef = Regex("@e[1-9][0-9]{0,3}")
    private val navSnapshot = Regex("p[1-9][0-9]{0,6}")
    private val receiptId = Regex("[A-Za-z0-9_-]{1,80}")

    data class EvidenceProposal(val resource: String, val value: String, val stepId: String)
    fun proposedEvidence(call: Part.ToolCall): EvidenceProposal? {
        if (call.name != "phone_observe" || call.argsJson.length > 512) return null
        val a = runCatching { Json.parseToJsonElement(call.argsJson) as? JsonObject }.getOrNull() ?: return null
        if (a.keys != setOf("evidence_resource", "evidence_value", "evidence_step_id")) return null
        val resource = a.string("evidence_resource") ?: return null
        val value = a.string("evidence_value") ?: return null
        val stepId = a.string("evidence_step_id") ?: return null
        return EvidenceProposal(resource, value, stepId).takeIf {
            safeResource(resource) && receiptId.matches(stepId) && scalarKind(value) != null
        }
    }
    fun safeResource(resource: String): Boolean = resource.startsWith("$SETTINGS:id/") &&
        CloudTelemetry.isResource(resource) &&
        !privateAnchor.containsMatchIn(resource.substringAfter(":id/"))
    private val privateAnchor = Regex("account|imei|meid|serial|ssid|address|addressbook|credential|phone_number|identity|auth|captcha|privacy|user_name|username|password|passcode|carrier|payment|wallet|android_id|fingerprint|contact", RegexOption.IGNORE_CASE)
    // These are scalar *data types*, not goal aliases or a workflow/target-page registry.
    private val quantity = Regex("""(?i)([0-9]{1,4}(?:\.[0-9]{1,3})?)\s*(B|KiB|MiB|GiB|TiB|KB|MB|GB|TB|%|mAh|Hz|kHz|MHz|GHz|°C|K|ms)""")
    private val version = Regex("""[0-9]{1,2}\.[0-9]{1,2}\.[0-9]{1,3}""")
    private val date = Regex("""(20[0-9]{2})[-年]([0-9]{1,2})[-月]([0-9]{1,2})日?""")
    private val statuses = setOf("开启", "关闭", "已开启", "已关闭", "启用", "停用", "启用中", "已禁用", "未启用", "On", "Off", "Enabled", "Disabled")
    private val publicAffix = Regex("""(?i)^(?:剩余存储空间|可用存储空间|可用空间|剩余空间|总容量|已用空间|可用|剩余|已用|容量|available|free|used|total)\s*[:：]?\s*|\s*(?:可用空间|剩余空间|可用|剩余|已用|available|free|used|total)$""")
    /** Only public, bounded scalar types; never accept a bare identifier, URI, long number or arbitrary prose. */
    fun normalizedScalar(raw: String): String? {
        val input = raw.trim().takeIf { it.length in 1..64 } ?: return null
        val s = publicAffix.replace(input, "").trim()
        quantity.matchEntire(s)?.let {
            val unit = it.groupValues[2].lowercase(java.util.Locale.ROOT)
            val fixed = units[unit] ?: return null
            return it.groupValues[1] + (if (fixed == "%") "" else " ") + fixed
        }
        if (version.matches(s)) return s
        date.matchEntire(s)?.let {
            return runCatching { java.time.LocalDate.of(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[3].toInt()).toString() }.getOrNull()
        }
        return s.takeIf(statuses::contains)
    }
    private val units = listOf("B", "KiB", "MiB", "GiB", "TiB", "KB", "MB", "GB", "TB", "%", "mAh", "Hz", "kHz", "MHz", "GHz", "°C", "K", "ms").associateBy { it.lowercase(java.util.Locale.ROOT) }
    fun scalarKind(v: String): String? {
        if (normalizedScalar(v) != v) return null
        return when {
            quantity.matches(v) -> "quantity"
            version.matches(v) -> "version"
            date.matches(v) -> "date"
            v in statuses -> "status"
            else -> null
        }
    }
    fun observedScalar(s: ScreenSnapshot?, resource: String): String? {
        if (s == null || s.packageName != SETTINGS || s.trustedSettingsFrame == null || !s.hasWindow ||
            s.changedDuringRead || s.protected || s.captureError != null || s.unreadableApp != null ||
            !safeResource(resource) || resource !in s.modelResourceIds) return null
        val el = s.elements.singleOrNull { it.resourceId == resource } ?: return null
        if (el.className != "android.widget.TextView" || el.secret || el.editable || el.clickable ||
            el.hint || el.semanticNavigation) return null
        return el.name.takeIf { scalarKind(it) != null }
    }
    fun answerContainsScalar(answer: String, normalizedValue: String): Boolean {
        if (answer.length !in 1..1024 || scalarKind(normalizedValue) == null) return false
        return Regex("(?<![0-9A-Za-z.])" + Regex.escape(normalizedValue) + "(?![0-9A-Za-z.])").containsMatchIn(answer)
    }
    private val challenge = Regex("滑块验证|滑动验证|人机验证|安全验证|请输入验证码|验证码登录|captcha|verify you are human", RegexOption.IGNORE_CASE)
    fun isChallenge(label: String) = challenge.containsMatchIn(label.take(180))
    private val humanCategories = setOf("send_resume", "send_message", "submit", "payment", "delete")

    fun applies(w: CloudWorkflow) = w.id == ID || w.executionPolicy != null

    /** Exact reviewed Android action AND present in this assignment, with no URI/alternate target. */
    fun actions(w: CloudWorkflow): Set<String> = w.routes().asSequence().filter {
        it.packageName == SETTINGS && it.fallbackPackage in setOf(null, SETTINGS) && it.uriTemplate == null
    }.mapNotNull { it.action }.filter(readActions::contains).toSet()

    sealed interface Verdict {
        data object Allow : Verdict
        data object ManualOnly : Verdict
        data class Deny(val code: String) : Verdict
    }

    private fun JsonObject.string(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    fun validRef(ref: String?) = ref != null && navRef.matches(ref)
    fun validSnapshot(id: String?) = id != null && navSnapshot.matches(id)

    fun handoffCategory(call: Part.ToolCall): String? {
        if (call.name != "phone_observe" || call.argsJson.length > 256) return null
        val a = runCatching { Json.parseToJsonElement(call.argsJson) as? JsonObject }.getOrNull() ?: return null
        return a.string("human_action")?.takeIf { it in humanCategories && (a.keys == setOf("human_action") ||
            (a.keys == setOf("human_action", "ref", "snapshotId") && validRef(a.string("ref")) && validSnapshot(a.string("snapshotId")))) }
    }

    fun check(w: CloudWorkflow, call: Part.ToolCall, current: ScreenSnapshot?): Verdict {
        val policy = w.executionPolicy
        val denied = Verdict.Deny("GENERAL_ACTION_NOT_ALLOWED")
        val target = if (w.scopedV3) JOBS else SETTINGS
        if (w.id != ID || policy == null || !policy.valid() || w.scope.allowedPackages != setOf(target) ||
            w.preconditions.targetPackage != target || w.completion.postconditions.packageName != target ||
            w.scopedV3 && (w.appIntents.isNotEmpty() || !w.inspectionOnly || w.minClient < CloudApi.SCOPED_MIN_VERSION) ||
            w.scope.maxSteps !in 1..15 || w.scope.quotaPerRun !in 1..15) return Verdict.Deny("GENERAL_INVALID_CONTRACT")
        // The legacy tolerant parser turns malformed input into {}. Do not do this on the guarded path.
        if (call.argsJson.length > 8192) return denied
        val args = runCatching { Json.parseToJsonElement(call.argsJson) as? JsonObject }.getOrNull() ?: return denied
        if (call.name == "phone_observe" && "human_action" in args) {
            // A bounded, non-actuating wire representation of the Relay's request_human_action.
            // This branch must never return Allow, including on a replay or an unknown enum.
            if (w.scopedV3 != (args.keys == setOf("human_action", "ref", "snapshotId"))) return denied
            val category = handoffCategory(call) ?: return denied
            return if ("forbid_$category" in policy.forbiddenActions) Verdict.Deny("GENERAL_EXPLICITLY_FORBIDDEN")
            else Verdict.ManualOnly
        }
        if (call.name == "phone_observe" && args.keys.any { it.startsWith("evidence_") })
            return if (w.observedV2 && proposedEvidence(call) != null) Verdict.Allow else denied
        val valid = when (call.name) {
            "phone_tap" -> (w.observedV2 || w.scopedV3) && args.keys == setOf("ref", "snapshotId") &&
                args.string("ref")?.matches(navRef) == true && args.string("snapshotId")?.matches(navSnapshot) == true
            "phone_launch_app" -> args.keys == setOf("package") && args.string("package") == target
            "phone_open_link" -> !w.scopedV3 && args.keys == setOf("package", "action") &&
                args.string("package") == SETTINGS && args.string("action") in actions(w)
            "phone_observe", "phone_list_elements" -> args.isEmpty()
            // Only semantic scroll on an Android scrollable container; raw gestures are never allowed.
            "phone_scroll" -> args.keys.all { it in setOf("direction", "amount") } &&
                args.string("direction") in setOf("up", "down") &&
                ("amount" !in args || args["amount"] == JsonPrimitive(3))
            "end_not_done" -> args.keys.all { it in setOf("message", "subtype", "recoverable") } &&
                (args.string("message")?.length ?: 0) in 1..1024
            else -> {
                // Classification can only tighten the boundary. No coordinates, ref, labels,
                // "confirmed" field or local approval grant can turn any write into Allow.
                val target = when (call.name) {
                    "phone_tap" -> GateTarget.Tap
                    "phone_type_text" -> GateTarget.Enter
                    "phone_press_key" -> GateTarget.Key
                    "phone_swipe" -> GateTarget.Swipe
                    else -> return denied
                }
                // Translate wire policy only. The action layer owns the screen decision.
                val forbidden = buildSet {
                    for (rule in policy.forbiddenActions) {
                        if (rule == "forbid_send_resume" || rule == "forbid_send_message" || rule == "forbid_submit") {
                            add(IrrevAction.send); add(IrrevAction.submit)
                        }
                        if (rule == "forbid_payment" || rule == "forbid_submit") {
                            add(IrrevAction.pay); add(IrrevAction.order)
                        }
                        if (rule == "forbid_delete") add(IrrevAction.delete)
                    }
                }
                return when (ConfirmDecision.readOnlyHandoff(target, args, current, SETTINGS, forbidden)) {
                    ConfirmDecision.Handoff.Reject -> denied
                    ConfirmDecision.Handoff.ExplicitlyForbidden -> Verdict.Deny("GENERAL_EXPLICITLY_FORBIDDEN")
                    ConfirmDecision.Handoff.ManualOnly -> Verdict.ManualOnly
                }
            }
        }
        return if (valid) Verdict.Allow else denied
    }
}
