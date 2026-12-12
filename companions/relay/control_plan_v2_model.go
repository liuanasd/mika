package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"net/http"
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

func (c *controlPlane) proposeV2(ctx context.Context, r *http.Request, id controlIdentity, in *planV2Input, run *planV2Run) (planV2Action, error) {
	var empty planV2Action
	run.Hint = c.planV2Advice(ctx, run.Trace)
	if run.Trace.ExternalSeedEligible {
		seed := c.planV2ExternalSeed(ctx, run.Trace)
		run.Hint, run.Pending.ExternalSeedRelease = seed.Text, seed.Release
	}
	allowedAttempts := 0
	guard := &stepKnowledgeFence{db: c.store.db, current: func(bounded context.Context, tx *sql.Tx) bool {
		if allowedAttempts >= planV2MaxCalls || !c.currentPlanV2(bounded, tx, r, id, in, run) ||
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
	// Output corrections, gateway fallback, cold replan and ref correction
	// all share the same pre-network fence, frame, action ID and deadline.
	// A valid action is checked below; policy failures never enter this loop.
	for correction := false; ; {
		var a planV2Action
		if err == nil {
			a, err = decodePlanV2Reply(response)
		}
		if (errors.Is(err, errEmptyOutput) || errors.Is(err, errPlanReply)) &&
			allowedAttempts > 0 && allowedAttempts < planV2MaxCalls && ctx.Err() == nil &&
			time.Until(cutoff) >= minRetryWindow && !c.upstream.inCooldown() {
			meter := run.Trace.Metrics
			calls := 0
			if meter != nil {
				calls = len(meter.Calls)
			}
			retry := planV2ReplyCorrection(spec, run, allowedAttempts > 1 || errors.Is(err, errEmptyLength))
			if allowedAttempts == 1 && retry.Model == spec.Model {
				// At most two slots left. Reserve time for the configured
				// alternate on a timeout or a second malformed reply.
				response, err = c.upstream.planV2Chat(ctx, retry, cutoff)
			} else {
				// No nested failover on the final slot.
				response, err = c.upstream.chat(ctx, retry)
			}
			if meter != nil {
				meter.ReplyCorrections += len(meter.Calls) - calls
			}
			continue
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
			case errors.Is(err, errPlanReply):
				return empty, planV2Error{422, "INVALID_PLAN_REPLY"}
			case errors.Is(err, errGeneralAction), errors.Is(err, errPreEvidenceRefused):
				return empty, planV2Error{422, "MODEL_PROPOSAL_REJECTED"}
			default:
				return empty, planV2Error{502, stepFailureCode(err)}
			}
		}
		if !slices.Contains(in.Capabilities, a.Type) {
			return empty, planV2Error{422, "CAPABILITY_NOT_OFFERED"}
		}
		code := c.checkPlanV2Action(in, run, a)
		if code == "UNKNOWN_TARGET_REF" && !correction && allowedAttempts < 2 && ctx.Err() == nil &&
			time.Until(cutoff) >= minRetryWindow && !c.upstream.inCooldown() {
			if retry, ok := planV2RefCorrection(spec, run); ok {
				correction = true
				meter := run.Trace.Metrics
				calls := 0
				if meter != nil {
					calls = len(meter.Calls)
				}
				response, err = c.upstream.chat(ctx, retry)
				if meter != nil && len(meter.Calls) > calls {
					meter.RefCorrections++
				}
				continue
			}
		}
		run.Pending.Action = a.Type
		if n, ok := run.Offered.node(a.Ref); ok {
			run.Pending.Resource = planV2Resource(in.Package, n.Resource)
			run.Pending.Role = n.Role
			if strings.HasPrefix(n.Resource, "android:id/") {
				run.Pending.AuditResource = planV2Resource("android", n.Resource)
			}
		}
		if code != "" {
			return empty, planV2Error{422, code}
		}
		return a, nil
	}
}

func decodePlanV2Reply(response modelResponse) (planV2Action, error) {
	if len(response.Choices) == 0 {
		return planV2Action{}, errEmptyOutput
	}
	choice := response.Choices[0]
	var raw string
	if len(response.Choices) != 1 || (choice.Finish != "" && choice.Finish != "stop") ||
		len(choice.Message.ToolCalls) != 0 || json.Unmarshal(choice.Message.Content, &raw) != nil {
		return planV2Action{}, errPlanReply
	}
	action, err := parsePlanV2Action(raw)
	if err != nil {
		return planV2Action{}, errPlanReply
	}
	return action, nil
}

// Correct the envelope, not the decision. Never include malformed output
// in another request. The alternate must fit the original observation.
func planV2ReplyCorrection(spec modelRequest, run *planV2Run, preferFast bool) modelRequest {
	if preferFast && spec.recoveryModel == defaults3A.Fast && spec.Model != spec.recoveryModel {
		window, output := planV2GatewayBudget(spec.recoveryModel)
		if output >= 128 && planV2InputTokens(spec.Messages) <= window-128 {
			spec.Model = spec.recoveryModel
		}
	}
	const fix = "\nCorrection: no action ran. Return exactly one nonempty JSON action object matching the schema above, without markdown, commentary or extra fields."
	retry := spec
	retry.Messages = slices.Clone(spec.Messages)
	retry.Messages[0] = stringMessage("system", planV2Grammar(run.Offered, run.Trace)+fix)
	window, output := planV2GatewayBudget(retry.Model)
	retry.MaxTokens = min(spec.MaxTokens, output, window-planV2InputTokens(retry.Messages))
	if retry.MaxTokens < 128 {
		return spec
	}
	return retry
}

// Correct the ref protocol only. No model output or untrusted UI data is
// echoed into the system role, logged or stored in the task ledger.
func planV2RefCorrection(spec modelRequest, run *planV2Run) (modelRequest, bool) {
	if len(spec.Messages) != 2 || run.Offered == nil || len(run.Offered.Controls) == 0 {
		return spec, false
	}
	const fix = "\nCorrection: no action ran. The previous target_ref was absent from this screen. Re-evaluate the goal from this same observation. For a targeted action, select a listed valid_target_refs entry for that action and copy its exact target_ref string from the matching control."
	spec.Messages = slices.Clone(spec.Messages)
	spec.Messages[0] = stringMessage("system", planV2Grammar(run.Offered, run.Trace)+fix)
	window, output := planV2GatewayBudget(spec.Model)
	spec.MaxTokens = min(spec.MaxTokens, output, window-planV2InputTokens(spec.Messages))
	return spec, spec.MaxTokens >= 128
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

func (n planV2Node) canProve() bool {
	return !n.Editable && (strings.TrimSpace(n.Text) != "" || n.Checked != nil)
}

func (c *controlPlane) checkPlanV2Action(in *planV2Input, run *planV2Run, a planV2Action) string {
	if planV2Dashboard(in.Package) && !slices.Contains([]string{"open_app", "wait", "observe", "fail"}, a.Type) {
		return "DASHBOARD_OBJECT_DENIED"
	}
	switch a.Type {
	case "open_app":
		app, ok := run.Offered.app(a.Package)
		if !ok || a.Package == in.Package || planV2Protected.MatchString(app.Label) {
			return "APP_PROPOSAL_OUT_OF_SCOPE"
		}
		return ""
	case "back", "observe", "wait", "fail":
		return ""
	}
	n, ok := run.Offered.node(a.Ref)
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
		if !n.Editable || !planV2Public(a.Text, 160) || strings.TrimSpace(a.Text) == "" || planV2Protected.MatchString(a.Text) {
			return "INVALID_FIELD_VALUE"
		}
	case "finish":
		if !n.canProve() || !planV2Public(a.Text, 320) || strings.TrimSpace(a.Text) == "" || len(run.Trace.Steps) == 0 {
			return "RESULT_REQUIRES_VISIBLE_PROOF"
		}
		proof := c.planV2Proof(in, n)
		count := 0
		for _, other := range in.Controls {
			if other.canProve() && c.planV2Proof(in, other) == proof {
				count++
			}
		}
		if count != 1 {
			return "AMBIGUOUS_RESULT"
		}
	default:
		return "UNSUPPORTED_PLAN_ACTION"
	}
	return ""
}
