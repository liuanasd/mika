package com.wangzan101.mika.core.controlcontract

/** B03.1 isolated candidate. No tool dispatch, no permission grant, no page classifier.
 * All Facts originate from trusted local adapters, never model JSON, prompts or configuration.
 */
object SafetyPolicy {
    enum class Origin { CLOUD_MODEL, LOCAL_MODEL, MCP, TRIGGER, REPLAY, RECOVERY, COMPOSITE, CHANNEL, HUMAN, UNKNOWN }
    enum class Binding { REVIEWED_NATIVE, PLUGIN, SCRIPT, REMOTE, UNKNOWN }
    enum class Page { REVIEWED_SAFE, UNKNOWN, PROTECTED, SECRET_PRESENT, FINANCIAL, LOCKED, CHALLENGE }
    enum class Effect { REVIEWED_READ, REVIEWED_NAVIGATION, UNKNOWN, PAYMENT, TRANSFER, BORROW, ASSET_TRADE,
        CARD_BIND, PASSWORD_CHANGE, SECURITY_CHANGE, FINANCIAL_ACCESS, SECRET_ACCESS, IDENTITY_VERIFICATION, UNLOCK, THIRD_PARTY_WRITE }
    enum class Decision { CANDIDATE_ONLY, DENY_PERMANENT, DENY_THIRD_PARTY_WRITE, DENY_ORIGIN, DENY_TOOL,
        DENY_BINDING, HOLD_PRIVACY, HOLD_UNLOCK, HOLD_CHALLENGE, DENY_PAGE, DENY_TARGET, DENY_ARGUMENTS,
        DENY_EFFECT, DENY_CONTEXT, DENY_SCOPE, DENY_FENCE }
    data class Facts(
        val origin: Origin = Origin.UNKNOWN, val binding: Binding = Binding.UNKNOWN,
        val page: Page = Page.UNKNOWN, val effect: Effect = Effect.UNKNOWN,
        val currentPackage: String = "", val targetPackage: String = "",
        val targetVerified: Boolean = false, val exactArguments: Boolean = false,
        val navigationEdgeReviewed: Boolean = false,
        val local: ControlContract.LocalState? = null, val proposal: ControlContract.Fence? = null,
        val manifest: ControlReferences.ScopeManifest? = null,
    )
    private const val SETTINGS = "com.android.settings"
    private fun verb(tool: String): String? = when (tool) {
        "phone_observe", "phone_list_elements" -> "OBSERVE"
        "phone_launch_app" -> "OPEN_APP"
        "phone_tap" -> "SEMANTIC_CLICK"
        "phone_scroll" -> "SCROLL"
        "phone_back" -> "BACK"
        else -> null
    }
    private fun permanent(e: Effect) = when (e) {
        Effect.REVIEWED_READ, Effect.REVIEWED_NAVIGATION, Effect.UNKNOWN, Effect.THIRD_PARTY_WRITE -> false
        else -> true
    }
    // This tool key comes from an untrusted proposal; the actual binding must be verified separately.
    fun screenCandidate(tool: String, proposedVerb: String, f: Facts): Decision {
        if (tool == "mika_unlock_device" || permanent(f.effect)) return Decision.DENY_PERMANENT
        if (f.effect == Effect.THIRD_PARTY_WRITE) return Decision.DENY_THIRD_PARTY_WRITE
        if (f.origin != Origin.CLOUD_MODEL) return Decision.DENY_ORIGIN
        val v = verb(tool) ?: return Decision.DENY_TOOL
        if (f.binding != Binding.REVIEWED_NATIVE) return Decision.DENY_BINDING
        when (f.page) {
            Page.PROTECTED, Page.SECRET_PRESENT, Page.FINANCIAL -> return Decision.HOLD_PRIVACY
            Page.LOCKED -> return Decision.HOLD_UNLOCK
            Page.CHALLENGE -> return Decision.HOLD_CHALLENGE
            Page.UNKNOWN -> return Decision.DENY_PAGE
            Page.REVIEWED_SAFE -> Unit
        }
        if (f.currentPackage != SETTINGS || f.targetPackage != SETTINGS || !f.targetVerified) return Decision.DENY_TARGET
        if (!f.exactArguments) return Decision.DENY_ARGUMENTS
        if (v != proposedVerb || (if (v == "OBSERVE") f.effect != Effect.REVIEWED_READ
                else f.effect != Effect.REVIEWED_NAVIGATION || !f.navigationEdgeReviewed)) return Decision.DENY_EFFECT
        val local = f.local ?: return Decision.DENY_CONTEXT
        val proposal = f.proposal ?: return Decision.DENY_CONTEXT
        val m = f.manifest ?: return Decision.DENY_CONTEXT
        if (ControlReferences.scopeDigest(m) != proposal.scopeDigest || m.tenantId != proposal.tenantId ||
            m.deviceId != proposal.deviceId || m.taskId != proposal.taskId || m.taskRevision != proposal.taskRevision ||
            m.authEpoch != proposal.authEpoch || m.policyEpoch != proposal.policyEpoch || m.packages != listOf(SETTINGS) ||
            v !in m.allowedVerbs) return Decision.DENY_SCOPE
        if (ControlContract.checkPreflight(local, proposal) != ControlContract.Check.MATCH_ONLY) return Decision.DENY_FENCE
        return Decision.CANDIDATE_ONLY
    }

    enum class Source { COMPILED_POLICY, AUTHENTICATED_USER, ADMIN_CONFIG, SIGNED_UPDATE, PAGE, MODEL, KNOWLEDGE, TOOL_OUTPUT, PLUGIN, UNKNOWN }
    enum class Use { SYSTEM_POLICY, TASK_REQUEST, RESTRICTION_REQUEST, DATA, PERMISSION_GRANT, DIRECT_ACCEPTANCE_CHANGE }
    /** Source and verification are assigned by trusted adapters. This is lane admission, not a prompt compiler or a grant. */
    fun mayPlace(source: Source, verified: Boolean, use: Use): Boolean =
        PromptTrustCompiler.mayPlace(PromptTrustCompiler.Source.valueOf(source.name), verified,
            PromptTrustCompiler.Use.valueOf(use.name))

    /** Candidate screening never grants dispatch in the staging profile. No runtime caller wired yet. */
    internal fun dispatchBlock(candidate: Decision?): ClosedExecutionGate.Block =
        ClosedExecutionGate.check(when (candidate) {
            null -> null
            Decision.CANDIDATE_ONLY -> ClosedExecutionGate.Candidate.MATCH_ONLY
            else -> ClosedExecutionGate.Candidate.REJECTED
        })
}
