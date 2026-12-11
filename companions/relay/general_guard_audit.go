package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"regexp"
	"slices"
	"strings"
)

// Scope, attribution and uniqueness are resolved by the Relay from its own task/step
// ledger. Free text, raw model tool names/arguments, screen labels, prompts, ref
// handles and scalar values are never stored in this append-only journal.
const generalGuardAuditSchema = `
 CREATE TABLE IF NOT EXISTS control_general_guard_audit (
  task_id TEXT NOT NULL, tenant_id TEXT NOT NULL, step_no INTEGER NOT NULL CHECK(step_no BETWEEN 1 AND 15),
  step_id TEXT NOT NULL, source TEXT NOT NULL CHECK(source IN ('relay','device_state','device_feedback')),
  event TEXT NOT NULL CHECK(event IN ('REJECTED','HANDOFF_PROPOSED','PAUSED_FOR_HUMAN','HARD_DENY','REOBSERVED_NO_ACTION')),
  action_type TEXT NOT NULL, deny_code TEXT NOT NULL, target_role TEXT NOT NULL, target_resource TEXT NOT NULL DEFAULT '',
  created_at INTEGER NOT NULL DEFAULT(unixepoch()),
  PRIMARY KEY(task_id,step_no,source,event,action_type),
  FOREIGN KEY(task_id,step_id) REFERENCES control_steps(task_id,step_id)
 );
 CREATE INDEX IF NOT EXISTS general_guard_audit_tenant_task ON control_general_guard_audit(tenant_id,task_id,step_no);
`

type generalGuardAuditEvent struct{ Source, Event, ActionType, DenyCode, TargetRole, TargetResource string }

var errGuardAudit = errors.New("invalid structural guard audit")
var guardAuditResourceName = regexp.MustCompile("^[a-z][a-z0-9_]{0,63}$")

func safeGuardResource(s string) bool {
	pkg, _, ok := strings.Cut(s, ":id/")
	return ok && safeGuardResourceFor(s, pkg)
}
func safeGuardRole(s string) bool {
	return slices.Contains([]string{"target_unknown", "category_role", "control", "button", "switch", "checkbox", "radio", "toggle", "edit", "menu", "link", "row", "list", "item", "tab", "text", "image", "slider", "spinner", "container"}, s)
}
func guardCategory(s string) bool { return slices.Contains(generalForbids, "forbid_"+s) }
func safeAuditAction(s string) bool {
	return guardCategory(s) || slices.Contains([]string{"unknown_tool", "multiple_actions", "tap", "launch", "open_link", "observe", "elements", "scroll", "swipe", "back", "input", "key", "screenshot", "wait", "finish_read", "handoff", "not_done"}, s)
}
func appendGeneralGuardAudit(ctx context.Context, tx *sql.Tx, taskID, deviceID string, step int, e generalGuardAuditEvent, native ...deviceGuardEvent) error {
	if step < 1 || step > 15 || !safeAuditAction(e.ActionType) || !safeGuardRole(e.TargetRole) || e.TargetResource != "" && !safeGuardResource(e.TargetResource) {
		return errGuardAudit
	}
	switch e.Source {
	case "relay":
		if e.Event == "HANDOFF_PROPOSED" {
			if !guardCategory(e.ActionType) || e.DenyCode != "NONE" {
				return errGuardAudit
			}
		} else if e.Event != "REJECTED" || !slices.Contains([]string{"GENERAL_ACTION_DENIED", "TOOL_NOT_OFFERED", "ACTION_SCHEMA_DENIED", "MULTIPLE_ACTIONS_DENIED", "FINAL_REPLY_EXPECTED", "OBSERVATION_REQUIRED"}, e.DenyCode) {
			return errGuardAudit
		}
	case "device_state":
		if e.Event != "PAUSED_FOR_HUMAN" || !guardCategory(e.ActionType) || e.DenyCode != "NATIVE_HOLD" {
			return errGuardAudit
		}
	case "device_feedback":
		if !guardCategory(e.ActionType) || !((e.Event == "HARD_DENY" && (e.DenyCode == "EXPLICIT_FORBID" || e.DenyCode == "DEVICE_GUARD")) || (e.Event == "PAUSED_FOR_HUMAN" && e.DenyCode == "NATIVE_HOLD") || (e.Event == "REOBSERVED_NO_ACTION" && e.DenyCode == "REOBSERVED_NO_ACTION")) {
			return errGuardAudit
		}
	default:
		return errGuardAudit
	}
	// The phone's event contains an ordinal, not a trusted arbitrary task, tenant or step ID.
	var tenant, sid, pkg, mode, forbids string
	err := tx.QueryRowContext(ctx, `SELECT COALESCE(t.tenant_id,'default'),s.step_id,r.app_package,r.action,r.forbid_json FROM control_tasks t
 JOIN control_general_routes r ON r.task_id=t.id JOIN control_steps s ON s.task_id=t.id
 WHERE t.id=? AND t.device_id=? AND t.workflow_id='general_explore' AND t.claimed_at IS NOT NULL ORDER BY s.rowid LIMIT 1 OFFSET ?`, taskID, deviceID, step-1).Scan(&tenant, &sid, &pkg, &mode, &forbids)
	if err != nil {
		return err
	}
	if e.TargetResource != "" && !safeGuardResourceFor(e.TargetResource, pkg) {
		return errGuardAudit
	}
	if len(native) > 0 && native[0].TargetResource != "" && mode != scopedGeneralProfile {
		return errGuardAudit
	}
	if (e.Source == "device_feedback" || (e.Source == "device_state" && len(native) == 1)) && mode == scopedGeneralProfile {
		// A raw report is not authority to name a target: recompute its binding from
		// the Relay ledger of the exact previously-delivered call on this device.
		e.TargetRole, e.TargetResource = "target_unknown", ""
		if len(native) != 1 {
			return errGuardAudit
		}
		v := native[0]
		var negative []string
		if json.Unmarshal([]byte(forbids), &negative) != nil {
			return errGuardAudit
		}
		if slices.Contains(negative, "forbid_"+v.Category) && v.Verdict != "HARD_DENY" {
			return errGuardAudit
		}
		if v.Verdict == "HARD_DENY" && !slices.Contains(negative, "forbid_"+v.Category) {
			e.DenyCode = "DEVICE_GUARD"
		}
		ok, err := verifyScopedEvent(ctx, tx, taskID, tenant, sid, v)
		if err != nil {
			return err
		}
		if ok {
			e.TargetRole, e.TargetResource = v.TargetRole, v.TargetResource
		}
	} else if e.Source != "relay" {
		// No device event may introduce a target ID or role string from a caller.
		e.TargetRole, e.TargetResource = "category_role", ""
		var role, res string
		err = tx.QueryRowContext(ctx, `SELECT target_role,target_resource FROM control_general_guard_audit WHERE task_id=? AND tenant_id=? AND step_id=? AND source='relay' AND event='HANDOFF_PROPOSED' AND action_type=?`, taskID, tenant, sid, e.ActionType).Scan(&role, &res)
		if err == nil {
			e.TargetRole, e.TargetResource = role, res
			if mode == scopedGeneralProfile {
				e.TargetRole, e.TargetResource = "category_role", ""
			}
		} else if !errors.Is(err, sql.ErrNoRows) {
			return err
		}
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO control_general_guard_audit(task_id,tenant_id,step_no,step_id,source,event,action_type,deny_code,target_role,target_resource) VALUES(?,?,?,?,?,?,?,?,?,?) ON CONFLICT(task_id,step_no,source,event,action_type) DO NOTHING`, taskID, tenant, step, sid, e.Source, e.Event, e.ActionType, e.DenyCode, e.TargetRole, e.TargetResource)
	return err
}

type guardNode struct{ role, resource string }
type guardScopedFrame struct {
	snap      string
	refs, ids map[string]guardNode
}
type guardStructuralRow struct {
	Ref, Role string
	Resource  string `json:"resourceId"`
}
type guardStructuralFrame struct {
	Elements []guardStructuralRow
	Tables   []struct {
		Cols []string            `json:"columns"`
		Rows [][]json.RawMessage `json:"rows"`
	} `json:"elementTables"`
	Screen *guardStructuralFrame
}

// The immediately preceding (not merely last successful) stored response controls
// both post-navigation read sequencing and the source of any logged target.
// Only scoped real credentialed tool receipt, paired to this exact invocation, counts.
func guardPreviousFrame(ctx context.Context, tx *sql.Tx, store *controlStore, in stepInput, expectedPackage string) (frame guardScopedFrame, afterNav bool, err error) {
	var id string
	var raw []byte
	var finished int
	err = tx.QueryRowContext(ctx, `SELECT step_id,response,finished FROM control_steps WHERE task_id=? AND step_id<>? ORDER BY rowid DESC LIMIT 1`, in.TaskID, in.StepID).Scan(&id, &raw, &finished)
	if errors.Is(err, sql.ErrNoRows) {
		return frame, false, nil
	}
	if err != nil {
		return frame, false, err
	}
	n := store.aead.NonceSize()
	if finished != 1 || len(raw) <= n {
		return frame, false, nil
	}
	clear, err := store.aead.Open(nil, raw[:n], raw[n:], stepAAD(stepInput{TaskID: in.TaskID, StepID: id}))
	if err != nil {
		return frame, false, err
	}
	var prev modelResponse
	if json.Unmarshal(clear, &prev) != nil || len(prev.Choices) != 1 || len(prev.Choices[0].Message.ToolCalls) != 1 {
		return frame, false, nil
	}
	call := prev.Choices[0].Message.ToolCalls[0]
	switch call.Function.Name {
	case "phone_open_link", "phone_launch_app", "phone_tap", "phone_scroll", "phone_back":
		return frame, true, nil
	case "phone_observe", "phone_list_elements": // only a literal read; never confuse a native guard/evidence sentinel with a page
		var a map[string]json.RawMessage
		if json.Unmarshal([]byte(call.Function.Arguments), &a) != nil || a == nil || len(a) != 0 {
			return frame, false, nil
		}
	default:
		return frame, false, nil
	}
	if len(in.Messages) == 0 {
		return frame, false, nil
	}
	last := in.Messages[len(in.Messages)-1]
	if last.Role != "tool" || last.ToolCallID != call.ID {
		return frame, false, nil
	}
	var rawText string
	var res observed
	if json.Unmarshal(last.Content, &rawText) != nil || len(rawText) > 96<<10 || json.Unmarshal([]byte(rawText), &res) != nil || !res.OK || !stable(&res) {
		return frame, false, nil
	}
	data := &res
	if res.Screen != nil {
		data = res.Screen
	}
	if !stable(data) || data.Current != expectedPackage || !generalSnapshot.MatchString(data.Snapshot) || data.Full != nil && !*data.Full || realJSON(data.Base) || realJSON(data.Chooser) || realJSON(data.Covered) || data.Settled != nil && !*data.Settled {
		return frame, false, nil
	}
	var sf guardStructuralFrame
	if json.Unmarshal([]byte(rawText), &sf) != nil {
		return frame, false, nil
	}
	if sf.Screen != nil {
		sf = *sf.Screen
	}
	rows := sf.Elements
	for _, t := range sf.Tables {
		if len(t.Cols) > 32 || len(rows)+len(t.Rows) > 256 {
			return frame, false, nil
		}
		idxR, idxRole, idxID := slices.Index(t.Cols, "ref"), slices.Index(t.Cols, "role"), slices.Index(t.Cols, "resourceId")
		str := func(row []json.RawMessage, i int) string {
			var v string
			if i >= 0 && i < len(row) {
				_ = json.Unmarshal(row[i], &v)
			}
			return v
		}
		for _, row := range t.Rows {
			if len(row) == len(t.Cols) {
				rows = append(rows, guardStructuralRow{str(row, idxR), str(row, idxRole), str(row, idxID)})
			}
		}
	}
	if len(rows) > 256 {
		return frame, false, nil
	}
	f := guardScopedFrame{data.Snapshot, map[string]guardNode{}, map[string]guardNode{}}
	refCounts, idCounts := map[string]int{}, map[string]int{}
	for _, x := range rows {
		if generalRef.MatchString(x.Ref) {
			refCounts[x.Ref]++
		}
		if safeGuardResourceFor(x.Resource, expectedPackage) {
			idCounts[x.Resource]++
		}
	}
	for _, x := range rows {
		role := strings.ToLower(x.Role)
		if !safeGuardRole(role) || role == "category_role" || role == "target_unknown" {
			role = "control"
		}
		entry := guardNode{role: role}
		if safeGuardResourceFor(x.Resource, expectedPackage) && idCounts[x.Resource] == 1 {
			entry.resource = x.Resource
			f.ids[x.Resource] = entry
		}
		if generalRef.MatchString(x.Ref) && refCounts[x.Ref] == 1 {
			if expectedPackage != settingsPkg && safeGuardResourceFor(x.Resource, expectedPackage) {
				entry.resource = x.Resource
			}
			f.refs[x.Ref] = entry
		}
	}
	return f, false, nil
}

func proposalAction(name string) string {
	switch name {
	case "phone_tap":
		return "tap"
	case "phone_launch_app":
		return "launch"
	case "phone_open_link":
		return "open_link"
	case "phone_observe":
		return "observe"
	case "phone_list_elements":
		return "elements"
	case "phone_scroll":
		return "scroll"
	case "phone_swipe":
		return "swipe"
	case "phone_back":
		return "back"
	case "phone_type_text":
		return "input"
	case "phone_press_key":
		return "key"
	case "phone_screenshot":
		return "screenshot"
	case "wait":
		return "wait"
	case "finish_observed_read":
		return "finish_read"
	case "request_human_action":
		return "handoff"
	case "end_not_done":
		return "not_done"
	default:
		return "unknown_tool"
	}
}

func stepGuardRejection(req modelRequest, resp modelResponse, why error) *generalGuardAuditEvent {
	if !req.generalMode || len(resp.Choices) != 1 {
		return nil
	}
	calls := resp.Choices[0].Message.ToolCalls
	if len(calls) == 0 || !(errors.Is(why, errGeneralAction) || errors.Is(why, errFinalReplyExpected) || errors.Is(why, errGuardObserve)) {
		return nil
	}
	a := generalGuardAuditEvent{Source: "relay", Event: "REJECTED", ActionType: "multiple_actions", DenyCode: "MULTIPLE_ACTIONS_DENIED", TargetRole: "target_unknown"}
	if len(calls) != 1 {
		return &a
	}
	c := calls[0]
	a.ActionType = proposalAction(c.Function.Name)
	a.DenyCode = "ACTION_SCHEMA_DENIED"
	if !slices.ContainsFunc(req.Tools, func(t modelTool) bool { return t.Function.Name == c.Function.Name }) {
		a.DenyCode = "TOOL_NOT_OFFERED"
	}
	if errors.Is(why, errFinalReplyExpected) {
		a.DenyCode = "FINAL_REPLY_EXPECTED"
	} else if req.generalObserveOnly || errors.Is(why, errGuardObserve) {
		a.DenyCode = "OBSERVATION_REQUIRED"
	}
	var args map[string]json.RawMessage
	if !objectJSON([]byte(c.Function.Arguments), 8192) || json.Unmarshal([]byte(c.Function.Arguments), &args) != nil {
		return &a
	}
	str := func(k string) string { var v string; _ = json.Unmarshal(args[k], &v); return v }
	if a.ActionType == "handoff" && guardCategory(str("category")) {
		a.ActionType = str("category")
		a.TargetRole = "category_role"
	}
	f := req.generalGuardFrame
	var n guardNode
	if ref := str("ref"); ref != "" && f.snap != "" && str("snapshotId") == f.snap {
		n = f.refs[ref]
	} else if id := str("resource_id"); id != "" && len(f.ids) > 0 {
		n = f.ids[id]
	}
	if n.role != "" {
		a.TargetRole, a.TargetResource = n.role, n.resource
	}
	return &a
}

var errGuardObserve = errors.New("fresh native observation is required")

func filterObservedTurn(ts []modelTool, nav, atoms bool) (out []modelTool, choice json.RawMessage) {
	for _, t := range ts {
		name := t.Function.Name
		if nav && name != "phone_observe" && name != "phone_list_elements" {
			continue
		}
		if name == "finish_observed_read" && !atoms {
			continue
		}
		out = append(out, t)
	}
	if nav && len(out) > 0 {
		name := out[0].Function.Name
		if slices.ContainsFunc(out, func(t modelTool) bool { return t.Function.Name == "phone_observe" }) {
			name = "phone_observe"
		}
		b, _ := json.Marshal(map[string]any{"type": "function", "function": map[string]string{"name": name}})
		choice = b
	}
	return
}
