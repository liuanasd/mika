package main

import (
	"context"
	"database/sql"
	"strconv"
)

// The Feedback API is an evidence protocol, not an upstream model DTO.
// Only this closed vocabulary and per-request ordinal aliases leave Relay.
// A newly added telemetry field must not implicitly become training input.
type knowledgePlannerReport struct {
	Outcome string                   `json:"outcome"`
	Reason  string                   `json:"reason,omitempty"`
	Actions []knowledgePlannerAction `json:"actions,omitempty"`
	Points  []string                 `json:"checkpoints"`
}

type knowledgePlannerAction struct {
	Tool   string `json:"tool"`
	Result string `json:"result"`
}

// A syntactically valid failure code is not necessarily safe free text.
// Do not forward transport/verification details, salts, refs or screen labels.
func knowledgeFailureClass(code string) string {
	switch code {
	case "EXPLICIT_HARD_DENY", "HUMAN_HANDOFF_NO_ACTION", "RELAY_ACTION_REJECTED",
		"USER_MISMATCH", "ACTION_FAILED", "GENERAL_CHECK_NOT_MET", "FALSE_DONE",
		"OUT_OF_SCOPE", "PARTIAL_DONE", "STALE", "STEP_LIMIT", "MAX_STEPS",
		"ACTIVITY_SWITCH_NOT_CONFIRMED", "POPUP", "AD", "RISK_CONTROL":
		return code
	}
	return "EXECUTION_UNKNOWN"
}

func plannerProjection(report feedbackReport, kind string) (knowledgePlannerReport, bool) {
	p := knowledgePlannerReport{Points: []string{}}
	if report.Package != settingsPkg || len(report.Actions) > 100 || len(report.Checkpoints) > 24 {
		return p, false
	}
	switch kind {
	case "workflow_proposal", "trajectory_fragment":
		if report.Status != stateVerified || report.Code != "" || len(report.Checkpoints) == 0 ||
			report.GuardViolations == nil || *report.GuardViolations != 0 || len(report.GuardEvents) != 0 {
			return p, false
		}
		p.Outcome = "verified"
		for i := range report.Checkpoints {
			p.Points = append(p.Points, "point_"+strconv.Itoa(i+1))
		}
	case "general_avoidance", "l2_rule":
		p.Outcome = "avoidance_only"
		p.Reason = knowledgeFailureClass(report.Code)
	default:
		return p, false
	}
	for _, a := range report.Actions {
		if !allowedStepTools[a.Tool] {
			return p, false
		}
		action := knowledgePlannerAction{Tool: a.Tool, Result: "OTHER"}
		switch a.Code {
		case "OK", "FAILED", "BLOCKED", "UNCHANGED", "NOT_FOUND", "UNSUPPORTED", "OUT_OF_SCOPE", "STALE", "CANCELLED", "NO_OP", "UNKNOWN":
			action.Result = a.Code
		}
		if p.Outcome == "verified" && action.Result != "OK" {
			return p, false
		}
		p.Actions = append(p.Actions, action)
	}
	return p, true
}

// Re-check the receipt and original feedback digest immediately before handing
// a request to the transport, not just before building the model payload.
// A blocked review never suppresses the ordinary task or replays an action.
func (o knowledgeOrigin) plannerFence(db *sql.DB, taskID string) *stepKnowledgeFence {
	return &stepKnowledgeFence{db: db, current: func(ctx context.Context, tx *sql.Tx) bool {
		ok, err := o.current(ctx, tx, taskID)
		return err == nil && ok
	}}
}
