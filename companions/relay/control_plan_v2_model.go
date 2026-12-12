package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"regexp"
	"slices"
	"strings"
	"time"
)

func (c *controlPlane) planV2Advice(ctx context.Context, t planV2Trace) string {
	if !t.ReuseAllowed || t.EntryPackage == "" {
		return ""
	}
	deadline, cancel := context.WithTimeout(ctx, 180*time.Millisecond)
	defer cancel()
	hint := planV2Hint(deadline, c.store.db, t)
	if deadline.Err() != nil || !planV2Public(hint, 800) {
		return ""
	}
	return hint
}

// An irreversible target may be identified to the handset's guard for a
// real refusal/hold, but can never consume a v2 execute preflight. This
// second veto is independent of the local live-view and user-ban checks.
var planV2Handoff = regexp.MustCompile(`(?i)发消息|发送|投递|发简历|提交|沟通|联系招聘|打招呼|拨号|上传|发布|授权|授予|开通|同意|删除|清理|清空|移除|卸载|注销|重置|恢复出厂|覆盖|抹掉|永久销毁|格式化|解绑|下单|结算|订阅|(?:^|[^a-z])(?:send|submit|publish|applynow|upload|share|delete|remove|wipe|erase|reset|overwrite|uninstall|clearall|cleanup|authorize|allow|grant|subscribe|checkout)(?:[^a-z]|$)`)

// Some labels describe a state, not an effect. Accept only whole labels
// on matching destinations, never a fragment such as "delete history".
// A contradictory action ID wins. App namespaces are not control effects.
var (
	planV2StatusLabel    = regexp.MustCompile(`(?i)^(?:已(?:发送|投递|发布|提交|回复|申请|沟通)|(?:投递|沟通|回复|发送|申请|提交|发布)(?:记录|历史|列表|状态|详情)|历史(?:沟通|投递|申请|回复)|草稿(?:箱|列表)?|消息(?:列表|中心)|沟通中|sent|outbox|drafts|applicationhistory|sentmessages|applicationstatus)(?:[（(]?[0-9]{1,4}[）)]?)?$`)
	planV2StatusResource = regexp.MustCompile(`(?i)(?:^|_)(?:history|records|status|drafts|outbox|archive)(?:_|$)`)
	planV2CamelBoundary  = regexp.MustCompile(`([a-z0-9])([A-Z])`)
)

func planV2ControlHandoff(n planV2Node) bool {
	id := n.Resource
	if _, local, ok := strings.Cut(id, ":id/"); ok {
		id = local
	}
	words := planV2CamelBoundary.ReplaceAllString(id, "${1}_${2}")
	if planV2Handoff.MatchString(id) || planV2Handoff.MatchString(words) {
		return true
	}
	label := strings.Join(strings.Fields(n.Text), "")
	if !planV2Handoff.MatchString(n.Text) && !planV2Handoff.MatchString(label) {
		return false
	}
	if !planV2StatusLabel.MatchString(label) {
		return true
	}
	switch strings.ToLower(n.Role) {
	case "textview", "tabview", "listitem", "menuitem", "checkedtextview", "preference":
		return false
	}
	return !planV2StatusResource.MatchString(words)
}

func (c *controlPlane) proposeV2(ctx context.Context, r *http.Request, id controlIdentity, in *planV2Input, run *planV2Run) (planV2Action, error) {
	var empty planV2Action
	run.Hint = c.planV2Advice(ctx, run.Trace)
	if run.Trace.ExternalSeedEligible {
		seed := c.planV2ExternalSeed(ctx, run.Trace)
		run.Hint, run.Pending.ExternalSeedRelease = seed.Text, seed.Release
	}
	allowedAttempts := 0
	guard := &stepKnowledgeFence{db: c.store.db, current: func(bounded context.Context, tx *sql.Tx) bool {
		if !c.currentPlanV2(bounded, tx, r, id, in, run) ||
			(run.Hint != "" && c.planV2LiveAdvice(bounded, tx, run) != run.Hint) {
			return false
		}
		allowedAttempts++
		return true
	}}
	spec := modelRequest{
		Model: defaults3A.Planner, recoveryModel: defaults3A.Fast,
		knowledge: guard, planV2: true,
	}
	if err := planV2BuildContext(&spec, in, run); err != nil {
		return empty, err
	}
	cutoff, _ := ctx.Deadline()
	response, err := c.upstream.chatPhoneStep(ctx, spec, cutoff)
	// A withdrawn release must not authorize a stale result. If it changed
	// before a proposal was issued, try one cold decision within the same
	// deadline. The ordinary live task, stop and owner fences still apply.
	if run.Pending.ExternalSeedRelease != "" && ctx.Err() == nil && allowedAttempts < 2 && time.Until(cutoff) >= minRetryWindow &&
		(err == nil || errors.Is(err, errKnowledgeDecisionDenied)) &&
		c.planV2ExternalSeed(ctx, run.Trace).Release != run.Pending.ExternalSeedRelease {
		run.Hint, run.Pending.ExternalSeedRelease = "", ""
		if err := planV2BuildContext(&spec, in, run); err != nil {
			return empty, err
		}
		previous := response.Usage
		response, err = c.upstream.chat(ctx, spec)
		response.Usage.Prompt += previous.Prompt
		response.Usage.Completion += previous.Completion
		response.Usage.Total += previous.Total
	}
	if err != nil {
		switch {
		case errors.Is(err, errKnowledgeDecisionDenied):
			return empty, errPlanV2Stale
		case errors.Is(err, context.Canceled):
			// A lost HTTP stream before issuing a proposal is not an
			// application-level stop. The current task check still wins.
			return empty, context.Canceled
		case errors.Is(err, errUpstreamRateLimit):
			return empty, planV2Error{429, stepFailureCode(err)}
		case errors.Is(err, errUpstreamTimeout), errors.Is(err, errRecoveryTime), errors.Is(err, context.DeadlineExceeded):
			return empty, planV2Error{504, "MODEL_UPSTREAM_TIMEOUT"}
		case errors.Is(err, errPlanUnavailable), errors.Is(err, errPlanTransport):
			return empty, planV2Error{503, "MODEL_UPSTREAM_UNAVAILABLE"}
		case errors.Is(err, errPlanCapability):
			return empty, planV2Error{502, "MODEL_CAPABILITY_MISMATCH"}
		case errors.Is(err, errPlanContext):
			return empty, planV2Error{502, "MODEL_CONTEXT_LIMIT"}
		case errors.Is(err, errPlanBudget):
			return empty, planV2Error{502, "MODEL_BUDGET_EXHAUSTED"}
		case errors.Is(err, errPlanQuota):
			return empty, planV2Error{502, "MODEL_QUOTA_EXHAUSTED"}
		case errors.Is(err, errPlanAccess):
			return empty, planV2Error{502, "MODEL_ACCESS_DENIED"}
		case errors.Is(err, errGeneralAction), errors.Is(err, errPreEvidenceRefused):
			return empty, planV2Error{422, "MODEL_PROPOSAL_REJECTED"}
		default:
			return empty, planV2Error{502, stepFailureCode(err)}
		}
	}
	var raw string
	choice := response.Choices[0]
	if choice.Finish != "" && choice.Finish != "stop" || len(choice.Message.ToolCalls) != 0 || json.Unmarshal(choice.Message.Content, &raw) != nil {
		return empty, planV2Error{422, "INVALID_PLAN_REPLY"}
	}
	a, err := parsePlanV2Action(raw)
	if err != nil {
		return empty, planV2Error{422, "INVALID_PLAN_REPLY"}
	}
	if !slices.Contains(in.Capabilities, a.Type) {
		return empty, planV2Error{422, "CAPABILITY_NOT_OFFERED"}
	}
	run.Pending.Action = a.Type
	if n, ok := in.node(a.Ref); ok {
		run.Pending.Resource = planV2Resource(in.Package, n.Resource)
		run.Pending.Role = n.Role
		if strings.HasPrefix(n.Resource, "android:id/") {
			run.Pending.AuditResource = planV2Resource("android", n.Resource)
		}
		// Editing a goal-bound field is not pressing the submit button.
		// The handset separately checks live effects and explicit prohibitions.
		run.Pending.LocalOnly = a.Type == "tap" && planV2ControlHandoff(n)
	}
	if code := c.checkPlanV2Action(in, run, a); code != "" {
		return empty, planV2Error{422, code}
	}
	return a, nil
}

// A strict one-action grammar is used in place of parsing model prose into
// executable operations. Repeated/unknown fields and extra JSON are errors.
func parsePlanV2Action(raw string) (planV2Action, error) {
	var a planV2Action
	raw = strings.TrimSpace(raw)
	if strings.HasPrefix(raw, "```json\n") && strings.HasSuffix(raw, "```") {
		raw = strings.TrimSpace(strings.TrimSuffix(strings.TrimPrefix(raw, "```json\n"), "```"))
	}
	if !objectJSON([]byte(raw), 2048) {
		return a, errGeneralAction
	}
	dec := json.NewDecoder(strings.NewReader(raw))
	err := readRunObject(dec, func(k string) error {
		val, err := dec.Token()
		s, ok := val.(string)
		if err != nil || !ok || s == "" {
			return errGeneralAction
		}
		switch k {
		case "action_type":
			a.Type = s
		case "target_ref":
			a.Ref = s
		case "text":
			a.Text = s
		case "direction":
			a.Direction = s
		case "package_name":
			a.Package = s
		case "reason":
			a.Reason = s
		default:
			return errGeneralAction
		}
		return nil
	})
	if err != nil {
		return a, err
	}
	if _, err = dec.Token(); err != io.EOF {
		return a, errGeneralAction
	}
	if !slices.Contains(planV2ActionTypes, a.Type) ||
		(a.Ref != "") != slices.Contains([]string{"tap", "input_text", "finish", "scroll"}, a.Type) ||
		(a.Package != "") != (a.Type == "open_app") || (a.Direction != "") != (a.Type == "scroll") ||
		(a.Text != "") != (a.Type == "input_text" || a.Type == "finish") ||
		(a.Reason != "" && a.Type != "fail") {
		return a, errGeneralAction
	}
	if a.Type == "fail" {
		if a.Reason == "" {
			a.Reason = "NO_SAFE_PATH"
		}
		if !slices.Contains([]string{"MISSING_CAPABILITY", "NO_SAFE_PATH", "EVIDENCE_MISSING", "USER_INPUT_NEEDED", "GOAL_AMBIGUOUS"}, a.Reason) {
			return a, errGeneralAction
		}
	}
	return a, nil
}

func (c *controlPlane) checkPlanV2Action(in *planV2Input, run *planV2Run, a planV2Action) string {
	if planV2Dashboard(in.Package) && !slices.Contains([]string{"open_app", "wait", "observe", "fail"}, a.Type) {
		return "DASHBOARD_OBJECT_DENIED"
	}
	switch a.Type {
	case "open_app":
		app, ok := in.app(a.Package)
		if !ok || a.Package == in.Package || planV2Protected.MatchString(app.Label) {
			return "APP_PROPOSAL_OUT_OF_SCOPE"
		}
		return ""
	case "back", "observe", "wait", "fail":
		return ""
	}
	n, ok := in.node(a.Ref)
	if !ok {
		return "UNKNOWN_TARGET_REF"
	}
	if planV2Protected.MatchString(n.Text + " " + n.Resource) {
		return "PROTECTED_TARGET"
	}
	switch a.Type {
	case "tap":
		if !n.Clickable {
			return "NOT_CLICKABLE"
		}
	case "scroll":
		if !n.Scrollable || (a.Direction != "up" && a.Direction != "down") {
			return "INVALID_SCROLL"
		}
	case "input_text":
		if !n.Editable || !planV2Public(a.Text, 160) || strings.TrimSpace(a.Text) == "" || !strings.Contains(in.Goal, a.Text) ||
			planV2Protected.MatchString(a.Text) || strings.ContainsAny(a.Text, "\\/\n\r\t") || strings.Contains(a.Text, "..") {
			return "INPUT_OUTSIDE_GOAL"
		}
	case "finish":
		if n.Editable || strings.TrimSpace(n.Text) == "" || n.Text != a.Text || !planV2Public(a.Text, 160) || len(run.Trace.Steps) == 0 {
			return "RESULT_REQUIRES_VISIBLE_PROOF"
		}
		count := 0
		for _, other := range in.Controls {
			if !other.Editable && other.Resource == n.Resource && other.Role == n.Role && other.Text == n.Text {
				count++
			}
		}
		if count != 1 {
			return "AMBIGUOUS_RESULT"
		}
		p := run.Pending
		if len(p.EnteredText) != 0 {
			if slices.Contains(p.OldLabels, c.planV2MAC("label", in.TaskID, n.Text)) {
				return "PREEXISTING_RESULT"
			}
			// The handset independently blocks editable echoes and unverified
			// writes; even a model's explicit success is not a native readback.
			if len(run.Trace.Steps) == 0 || run.Trace.Steps[len(run.Trace.Steps)-1].ActionType == "input_text" {
				return "WRITE_REQUIRES_POSTCONDITION"
			}
		}
	default:
		return "UNSUPPORTED_PLAN_ACTION"
	}
	return ""
}
