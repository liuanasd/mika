package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"os"
	"strconv"
	"strings"
)

const settingGoldenFast = "golden_fast_stack_enabled"
const settingDriftThreshold = "drift_failure_threshold"
const settingDispatchPaused = "dispatch_paused"

// goldenFastEnabled reads the total switch (default false). Env MIKA_GOLDEN_FAST=1
// may force-enable for local acceptance only.
func goldenFastEnabled(ctx context.Context, db *sql.DB) bool {
	if v := strings.TrimSpace(os.Getenv("MIKA_GOLDEN_FAST")); v == "1" || strings.EqualFold(v, "true") {
		return true
	}
	var raw string
	err := db.QueryRowContext(ctx, `SELECT value FROM control_settings WHERE key=?`, settingGoldenFast).Scan(&raw)
	if err != nil {
		return false
	}
	return raw == "1" || strings.EqualFold(raw, "true")
}

func driftFailureThreshold(ctx context.Context, db *sql.DB) int {
	var raw string
	err := db.QueryRowContext(ctx, `SELECT value FROM control_settings WHERE key=?`, settingDriftThreshold).Scan(&raw)
	if err != nil {
		return 3
	}
	n, err := strconv.Atoi(strings.TrimSpace(raw))
	if err != nil || n < 1 {
		return 3
	}
	return n
}

func dispatchPaused(ctx context.Context, db *sql.DB) bool {
	var raw string
	err := db.QueryRowContext(ctx, `SELECT value FROM control_settings WHERE key=?`, settingDispatchPaused).Scan(&raw)
	if err != nil {
		return false
	}
	return raw == "1" || strings.EqualFold(raw, "true")
}

func setControlSetting(ctx context.Context, db *sql.DB, key, value string) error {
	_, err := db.ExecContext(ctx, `INSERT INTO control_settings(key,value) VALUES(?,?)
 ON CONFLICT(key) DO UPDATE SET value=excluded.value`, key, value)
	return err
}

type goldenFastStep struct {
	StepIndex  int             `json:"step_index"`
	PageAnchor string          `json:"page_anchor"`
	Tool       string          `json:"tool"`
	Arguments  json.RawMessage `json:"arguments"`
}

// tryGoldenFastStack returns a synthetic tool-call response only when an active
// golden trajectory has an exact (workflow, app, page_anchor, step_index) hit
// and the tool is on the phone whitelist. Any mismatch returns ok=false.
func tryGoldenFastStack(ctx context.Context, db *sql.DB, workflowID, app, anchor string, stepIndex int, offered map[string]bool, tenantID string) (modelResponse, bool) {
	var resp modelResponse
	if workflowID == "" || app == "" || anchor == "" || stepIndex < 0 {
		return resp, false
	}
	clause, tArgs := assetTenantFilter(tenantID)
	args := append([]any{workflowID, app, anchor}, tArgs...)
	var raw string
	err := db.QueryRowContext(ctx, `SELECT trajectory_json FROM golden_trajectories
 WHERE workflow_id=? AND app_package=? AND page_anchor=? AND status='active' AND approved_at IS NOT NULL
 AND `+clause+`
 ORDER BY version DESC, id LIMIT 1`, args...).Scan(&raw)
	if err != nil {
		return resp, false
	}
	var body struct {
		Steps []goldenFastStep `json:"steps"`
	}
	if json.Unmarshal([]byte(raw), &body) != nil || len(body.Steps) == 0 {
		return resp, false
	}
	var hit *goldenFastStep
	for i := range body.Steps {
		s := &body.Steps[i]
		if s.StepIndex == stepIndex && s.PageAnchor == anchor {
			hit = s
			break
		}
	}
	if hit == nil || !allowedStepTools[hit.Tool] || (offered != nil && !offered[hit.Tool]) {
		return resp, false
	}
	argsJSON := hit.Arguments
	if len(argsJSON) == 0 {
		argsJSON = json.RawMessage(`{}`)
	}
	if !objectJSON(argsJSON, 8192) {
		return resp, false
	}
	call := modelToolCall{ID: "golden_fast_" + newOrchestrationID(""), Type: "function"}
	call.Function.Name = hit.Tool
	call.Function.Arguments = string(argsJSON)
	resp.Choices = []struct {
		Message modelMessage `json:"message"`
		Finish  string       `json:"finish_reason"`
	}{{
		Message: modelMessage{Role: "assistant", ToolCalls: []modelToolCall{call}},
		Finish:  "tool_calls",
	}}
	return resp, true
}

func stepIndexFromID(stepID string) int {
	// Prefer trailing digits: step-0, step_12, s3
	n := 0
	found := false
	for _, r := range stepID {
		if r >= '0' && r <= '9' {
			found = true
			n = n*10 + int(r-'0')
			if n > 10_000 {
				return -1
			}
		} else if found {
			// digits must be a suffix; reset if more non-digits follow
			n = 0
			found = false
		}
	}
	if !found {
		return -1
	}
	return n
}
