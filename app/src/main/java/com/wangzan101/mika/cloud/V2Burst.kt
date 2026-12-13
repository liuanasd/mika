package com.wangzan101.mika.cloud

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// A non-executable navigation hint, never saved across reconnects. There is
// no target ref, Android command or preflight grant for a future frame.
internal class V2Burst {
    private var offer: JsonObject? = null
    private var launched = ""
    private var allowContinuation = false
    private var matching = false

    fun clear() {
        offer = null
        launched = ""
        allowContinuation = false
        matching = false
    }

    private fun page(frame: PlanFrame) = planHash(buildString {
        append(frame.pkg).append(':').append(frame.version)
        frame.items.forEach { append('|').append(it.role).append(':').append(it.resource) }
    }.toByteArray())

    private fun navigable(item: PlanControl, goal: String): Boolean {
        if (item.editable || item.checked != null || item.protectedParent ||
            !(item.scrollable || item.clickable && PlanPrivacy.navigationTap(item))) return false
        return try { !PlanPrivacy.guard(goal, item, null) } catch (_: PlanHalt) { false }
    }

    private fun matches(frame: PlanFrame, goal: String, hint: JsonObject, proposal: PlanProposal? = null): Boolean {
        if (frame.obscured || frame.pkg != launched || hint["page"] != JsonPrimitive(page(frame))) return false
        val slot = (hint["index"] as? JsonPrimitive)?.content?.toIntOrNull() ?: return false
        val item = frame.items.getOrNull(slot) ?: return false
        if (!navigable(item, goal)) return false
        val type = if (item.scrollable) "scroll" else "tap"
        if (hint["action_type"] != JsonPrimitive(type)) return false
        if (proposal == null) return true
        return proposal.targetRef == item.ref && proposal.type == type &&
            hint["direction"] == proposal.direction.takeIf { it.isNotEmpty() }?.let { JsonPrimitive(it) }
    }

    fun observe(frame: PlanFrame, goal: String, step: Int, applied: Boolean) = buildJsonObject {
        put("page", page(frame))
        allowContinuation = false
        if (step == 2 && applied) {
            put("navigation", JsonArray(frame.items.filter { navigable(it, goal) }.map { JsonPrimitive(it.ref) }))
            val hint = offer
            if (hint != null && matches(frame, goal, hint)) {
                put("ticket", requireNotNull(hint["ticket"]))
                allowContinuation = true
            }
        }
    }

    fun accept(reply: JsonObject, proposal: PlanProposal, step: Int) {
        val hint = reply["burst"] as? JsonObject
        if (hint == null) {
            clear()
            return
        }
        if (step == 1) {
            val ticket = hint["ticket"] as? JsonPrimitive
            require(proposal.type == "open_app" && hint["position"] == JsonPrimitive(1) &&
                ticket != null && ticket.isString && ticket.content.matches(Regex("[a-f0-9]{64}")))
            offer = hint
            launched = proposal.packageName
        } else {
            matching = step == 2 && hint["position"] == JsonPrimitive(2) &&
                allowContinuation && offer?.minus("position") == hint.minus("position")
        }
    }

    fun beforeHandoff(frame: PlanFrame, goal: String, proposal: PlanProposal, revision: Int) {
        if (!proposal.inBurst) return
        val hint = offer
        val ok = hint != null && revision == 1 && (proposal.type == "open_app" && !matching &&
            !allowContinuation && proposal.packageName == launched ||
            matching && matches(frame, goal, hint, proposal))
        if (proposal.type != "open_app" || !ok) clear()
        planRequire(ok, "STALE_FRAME", "导航条件已改变，重新识别当前页面。")
    }
}
