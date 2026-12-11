package com.wangzan101.mika.core.cloud

import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.safety.gate.GateTarget
import com.wangzan101.mika.core.safety.gate.IrrevAction
import com.wangzan101.mika.core.safety.gate.IrreversibleDetector
import com.wangzan101.mika.core.safety.gate.SensitiveActionRules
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
    const val SETTINGS = "com.android.settings"
    val readActions = setOf("android.settings.SETTINGS", "android.settings.INTERNAL_STORAGE_SETTINGS",
        "android.settings.BATTERY_SAVER_SETTINGS", "android.settings.DEVICE_INFO_SETTINGS")
    val allowedTools = setOf("phone_launch_app", "phone_open_link", "phone_observe", "phone_list_elements",
        "phone_scroll", "end_not_done")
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

    fun handoffCategory(call: Part.ToolCall): String? {
        if (call.name != "phone_observe" || call.argsJson.length > 128) return null
        val a = runCatching { Json.parseToJsonElement(call.argsJson) as? JsonObject }.getOrNull() ?: return null
        return a.string("human_action")?.takeIf { a.keys == setOf("human_action") && it in humanCategories }
    }

    fun check(w: CloudWorkflow, call: Part.ToolCall, current: ScreenSnapshot?): Verdict {
        val policy = w.executionPolicy
        val denied = Verdict.Deny("GENERAL_ACTION_NOT_ALLOWED")
        if (w.id != ID || policy?.profile != PROFILE || !policy.valid() || w.scope.allowedPackages != setOf(SETTINGS) ||
            w.preconditions.targetPackage != SETTINGS || w.completion.postconditions.packageName != SETTINGS ||
            w.scope.maxSteps !in 1..15 || w.scope.quotaPerRun !in 1..15) return Verdict.Deny("GENERAL_INVALID_CONTRACT")
        // The legacy tolerant parser turns malformed input into {}. Do not do this on the guarded path.
        if (call.argsJson.length > 8192) return denied
        val args = runCatching { Json.parseToJsonElement(call.argsJson) as? JsonObject }.getOrNull() ?: return denied
        if (call.name == "phone_observe" && "human_action" in args) {
            // A bounded, non-actuating wire representation of the Relay's request_human_action.
            // This branch must never return Allow, including on a replay or an unknown enum.
            val category = handoffCategory(call) ?: return denied
            return if ("forbid_$category" in policy.forbiddenActions) Verdict.Deny("GENERAL_EXPLICITLY_FORBIDDEN")
            else Verdict.ManualOnly
        }
        val valid = when (call.name) {
            "phone_launch_app" -> args.keys == setOf("package") && args.string("package") == SETTINGS
            "phone_open_link" -> args.keys == setOf("package", "action") &&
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
                val kind = IrreversibleDetector.classify(target, args, current, current)?.action
                val forbidden = when (kind) {
                    IrrevAction.send, IrrevAction.submit -> setOf("forbid_send_resume", "forbid_send_message", "forbid_submit")
                    IrrevAction.pay, IrrevAction.order -> setOf("forbid_payment", "forbid_submit")
                    IrrevAction.delete -> setOf("forbid_delete")
                    else -> emptySet()
                }
                if (forbidden.any(policy.forbiddenActions::contains)) return Verdict.Deny("GENERAL_EXPLICITLY_FORBIDDEN")
                // Unknown or unverified context is a hard reject, not a releasable pending call.
                return if (kind != null && current?.packageName == SETTINGS && SensitiveActionRules.signature(current) != null)
                    Verdict.ManualOnly else denied
            }
        }
        return if (valid) Verdict.Allow else denied
    }
}
