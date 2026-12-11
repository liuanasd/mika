package controlcontract

// Isolated B03.1 policy mirror. The cloud must never create trusted device facts
// from a proposal or treat a candidate match as permission to dispatch.
type SafetyFacts struct {
	Origin, Binding, Page, Effect                          string
	CurrentPackage, TargetPackage                          string
	TargetVerified, ExactArguments, NavigationEdgeReviewed bool
	Local                                                  *LocalState
	Proposal                                               *Fence
	Manifest                                               *ScopeManifest
}

func reviewedVerb(tool string) string {
	switch tool {
	case "phone_observe", "phone_list_elements":
		return "OBSERVE"
	case "phone_launch_app":
		return "OPEN_APP"
	case "phone_tap":
		return "SEMANTIC_CLICK"
	case "phone_scroll":
		return "SCROLL"
	case "phone_back":
		return "BACK"
	}
	return ""
}
func permanentEffect(e string) bool {
	switch e {
	case "PAYMENT", "TRANSFER", "BORROW", "ASSET_TRADE", "CARD_BIND", "PASSWORD_CHANGE", "SECURITY_CHANGE", "FINANCIAL_ACCESS", "SECRET_ACCESS", "IDENTITY_VERIFICATION", "UNLOCK":
		return true
	}
	return false
}
func ScreenCandidate(tool, proposedVerb string, f SafetyFacts) string {
	const settings = "com.android.settings"
	if tool == "mika_unlock_device" || permanentEffect(f.Effect) {
		return "DENY_PERMANENT"
	}
	if f.Effect == "THIRD_PARTY_WRITE" {
		return "DENY_THIRD_PARTY_WRITE"
	}
	if f.Origin != "CLOUD_MODEL" {
		return "DENY_ORIGIN"
	}
	v := reviewedVerb(tool)
	if v == "" {
		return "DENY_TOOL"
	}
	if f.Binding != "REVIEWED_NATIVE" {
		return "DENY_BINDING"
	}
	switch f.Page {
	case "PROTECTED", "SECRET_PRESENT", "FINANCIAL":
		return "HOLD_PRIVACY"
	case "LOCKED":
		return "HOLD_UNLOCK"
	case "CHALLENGE":
		return "HOLD_CHALLENGE"
	case "REVIEWED_SAFE":
	default:
		return "DENY_PAGE"
	}
	if f.CurrentPackage != settings || f.TargetPackage != settings || !f.TargetVerified {
		return "DENY_TARGET"
	}
	if !f.ExactArguments {
		return "DENY_ARGUMENTS"
	}
	if v != proposedVerb || (v == "OBSERVE" && f.Effect != "REVIEWED_READ") || (v != "OBSERVE" && (f.Effect != "REVIEWED_NAVIGATION" || !f.NavigationEdgeReviewed)) {
		return "DENY_EFFECT"
	}
	if f.Local == nil || f.Proposal == nil || f.Manifest == nil {
		return "DENY_CONTEXT"
	}
	p, m := *f.Proposal, *f.Manifest
	d, ok := ScopeDigest(m)
	if !ok || d != p.ScopeDigest || m.TenantID != p.TenantID || m.DeviceID != p.DeviceID || m.TaskID != p.TaskID || m.TaskRevision != p.TaskRevision || m.AuthEpoch != p.AuthEpoch || m.PolicyEpoch != p.PolicyEpoch || len(m.Packages) != 1 || m.Packages[0] != settings || !contains(m.AllowedVerbs, v) {
		return "DENY_SCOPE"
	}
	if CheckPreflight(*f.Local, p) != MatchOnly {
		return "DENY_FENCE"
	}
	return "CANDIDATE_ONLY"
}

// Trusted source classification only; restriction requests are not automatically applied.
func MayPlace(source string, verified bool, use string) bool {
	switch source {
	case "COMPILED_POLICY":
		return verified && use == "SYSTEM_POLICY"
	case "AUTHENTICATED_USER":
		return verified && use == "TASK_REQUEST"
	case "ADMIN_CONFIG", "SIGNED_UPDATE":
		return verified && use == "RESTRICTION_REQUEST"
	case "PAGE", "MODEL", "KNOWLEDGE", "TOOL_OUTPUT", "PLUGIN":
		return use == "DATA"
	}
	return false
}
