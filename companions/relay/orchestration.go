package main

import (
	"context"
	"crypto/rand"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"time"
)

// Generic child slot kinds only. No business-specific content.
var allowedParentSlots = []string{"login_verify", "clear_popup", "main_collect"}

const defaultHumanHoldTimeout = 30 * time.Minute

type parentChildSpec struct {
	Kind string `json:"slot_kind"`
}

type sessionVars map[string]any

func newOrchestrationID(prefix string) string {
	var b [12]byte
	_, _ = rand.Read(b[:])
	return prefix + hex.EncodeToString(b[:])
}

func validParentSlots(slots []string) error {
	if len(slots) == 0 || len(slots) > len(allowedParentSlots) {
		return errors.New("parent requires 1..N generic slots")
	}
	seen := map[string]bool{}
	allowed := map[string]bool{}
	for _, k := range allowedParentSlots {
		allowed[k] = true
	}
	for _, k := range slots {
		if !allowed[k] || seen[k] {
			return fmt.Errorf("invalid or duplicate slot %q", k)
		}
		seen[k] = true
	}
	return nil
}

// createParentTask inserts a VPS-only parent with ordered generic child slots and
// an empty session_vars blackboard. Child control_tasks are attached later.
func createParentTask(ctx context.Context, db *sql.DB, deviceID, workflowID string, slots []string, now time.Time) (string, error) {
	if !workflowIDPattern.MatchString(deviceID) || !workflowIDPattern.MatchString(workflowID) {
		return "", errors.New("invalid parent identifiers")
	}
	if err := validParentSlots(slots); err != nil {
		return "", err
	}
	parentID := newOrchestrationID("par_")
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		return "", err
	}
	defer tx.Rollback()
	if _, err = tx.ExecContext(ctx, `INSERT INTO control_parent_tasks(id,device_id,workflow_id,status,session_vars,created_at,updated_at)
 VALUES(?,?,?,'QUEUED','{}',?,?)`, parentID, deviceID, workflowID, now.Unix(), now.Unix()); err != nil {
		return "", err
	}
	for i, kind := range slots {
		if _, err = tx.ExecContext(ctx, `INSERT INTO control_parent_children(parent_id,slot_index,slot_kind,status)
 VALUES(?,?,?,'PENDING')`, parentID, i, kind); err != nil {
			return "", err
		}
	}
	if err = tx.Commit(); err != nil {
		return "", err
	}
	return parentID, nil
}

func mergeSessionVars(ctx context.Context, tx *sql.Tx, parentID string, patch sessionVars, now time.Time) error {
	if patch == nil {
		return nil
	}
	var raw string
	if err := tx.QueryRowContext(ctx, `SELECT session_vars FROM control_parent_tasks WHERE id=?`, parentID).Scan(&raw); err != nil {
		return err
	}
	cur := sessionVars{}
	if err := json.Unmarshal([]byte(raw), &cur); err != nil {
		return err
	}
	for k, v := range patch {
		k = strings.TrimSpace(k)
		if k == "" || strings.ContainsAny(k, ".\n\r\t") || len(k) > 64 {
			continue
		}
		cur[k] = v
	}
	out, err := json.Marshal(cur)
	if err != nil {
		return err
	}
	_, err = tx.ExecContext(ctx, `UPDATE control_parent_tasks SET session_vars=?, updated_at=? WHERE id=?`, string(out), now.Unix(), parentID)
	return err
}

// attachChildTask binds an existing phone-visible control_tasks row to the next
// PENDING slot (or a named slot). Serial: only one non-terminal child may run.
func attachChildTask(ctx context.Context, db *sql.DB, parentID, childTaskID, slotKind string, now time.Time) error {
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var parentStatus string
	if err = tx.QueryRowContext(ctx, `SELECT status FROM control_parent_tasks WHERE id=?`, parentID).Scan(&parentStatus); err != nil {
		return err
	}
	if parentStatus == "FAILED" || parentStatus == "CANCELLED" || parentStatus == "VERIFIED_DONE" || parentStatus == "PAUSED_FOR_HUMAN" {
		return fmt.Errorf("parent %s cannot dispatch in status %s", parentID, parentStatus)
	}
	var active int
	if err = tx.QueryRowContext(ctx, `SELECT COUNT(*) FROM control_parent_children
 WHERE parent_id=? AND status IN ('QUEUED','RUNNING','PAUSED_FOR_HUMAN')`, parentID).Scan(&active); err != nil {
		return err
	}
	if active > 0 {
		return errors.New("parent already has an in-flight child")
	}
	var slotIndex int
	if slotKind == "" {
		err = tx.QueryRowContext(ctx, `SELECT slot_index,slot_kind FROM control_parent_children
 WHERE parent_id=? AND status='PENDING' ORDER BY slot_index LIMIT 1`, parentID).Scan(&slotIndex, &slotKind)
	} else {
		err = tx.QueryRowContext(ctx, `SELECT slot_index FROM control_parent_children
 WHERE parent_id=? AND slot_kind=? AND status='PENDING'`, parentID, slotKind).Scan(&slotIndex)
	}
	if errors.Is(err, sql.ErrNoRows) {
		return errors.New("no pending child slot")
	}
	if err != nil {
		return err
	}
	if _, err = tx.ExecContext(ctx, `UPDATE control_parent_children SET child_task_id=?, status='QUEUED' WHERE parent_id=? AND slot_index=?`,
		childTaskID, parentID, slotIndex); err != nil {
		return err
	}
	if _, err = tx.ExecContext(ctx, `UPDATE control_parent_tasks SET status='RUNNING', updated_at=? WHERE id=?`, now.Unix(), parentID); err != nil {
		return err
	}
	return tx.Commit()
}

// onChildTerminal updates the parent blackboard link and parent status.
// Parent reaches VERIFIED_DONE only when every child is VERIFIED_DONE.
// A failed or suspended child stops the parent.
func onChildTerminal(ctx context.Context, db *sql.DB, childTaskID, childStatus string, vars sessionVars, now time.Time) error {
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var parentID string
	var slotIndex int
	err = tx.QueryRowContext(ctx, `SELECT parent_id,slot_index FROM control_parent_children WHERE child_task_id=?`, childTaskID).
		Scan(&parentID, &slotIndex)
	if errors.Is(err, sql.ErrNoRows) {
		return nil // not an orchestrated child
	}
	if err != nil {
		return err
	}
	if _, err = tx.ExecContext(ctx, `UPDATE control_parent_children SET status=? WHERE parent_id=? AND slot_index=?`,
		childStatus, parentID, slotIndex); err != nil {
		return err
	}
	if err = mergeSessionVars(ctx, tx, parentID, vars, now); err != nil {
		return err
	}
	parentStatus := "RUNNING"
	switch childStatus {
	case stateHuman:
		parentStatus = stateHuman
	case "FAILED", "CANCELLED", "PARTIAL_DONE", "FALSE_DONE", "OUT_OF_SCOPE":
		parentStatus = "FAILED"
	case stateVerified:
		var pending, failed int
		if err = tx.QueryRowContext(ctx, `SELECT
 SUM(CASE WHEN status!='VERIFIED_DONE' THEN 1 ELSE 0 END),
 SUM(CASE WHEN status IN ('FAILED','CANCELLED') THEN 1 ELSE 0 END)
 FROM control_parent_children WHERE parent_id=?`, parentID).Scan(&pending, &failed); err != nil {
			return err
		}
		if failed > 0 {
			parentStatus = "FAILED"
		} else if pending == 0 {
			parentStatus = stateVerified
		} else {
			parentStatus = "RUNNING"
		}
	default:
		parentStatus = "RUNNING"
	}
	if _, err = tx.ExecContext(ctx, `UPDATE control_parent_tasks SET status=?, updated_at=? WHERE id=?`,
		parentStatus, now.Unix(), parentID); err != nil {
		return err
	}
	return tx.Commit()
}

func readSessionVars(ctx context.Context, db *sql.DB, parentID string) (sessionVars, error) {
	var raw string
	if err := db.QueryRowContext(ctx, `SELECT session_vars FROM control_parent_tasks WHERE id=?`, parentID).Scan(&raw); err != nil {
		return nil, err
	}
	out := sessionVars{}
	err := json.Unmarshal([]byte(raw), &out)
	return out, err
}

func needHumanReason(code string) (string, bool) {
	excType, action, ok := classifyException(code)
	if !ok || action != "need_human" {
		return "", false
	}
	switch excType {
	case "captcha", "login_expired", "risk_control":
		return excType, true
	default:
		return "", false
	}
}

// suspendNeedHuman marks the phone-visible task PAUSED_FOR_HUMAN, records the
// VPS NEED_HUMAN reason, writes a local alert row, and arms a timeout.
func suspendNeedHuman(ctx context.Context, db *sql.DB, taskID, reason, detail string, now time.Time, timeout time.Duration) error {
	if normalized, ok := needHumanReason(strings.ToUpper(reason)); ok {
		reason = normalized
	} else {
		switch reason {
		case "captcha", "login_expired", "risk_control":
		default:
			return fmt.Errorf("unsupported NEED_HUMAN reason %q", reason)
		}
	}
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if err = requireHoldUpdate(tx.ExecContext(ctx, `UPDATE control_tasks SET status=?
		WHERE id=? AND status IN ('RUNNING','PAUSED_FOR_HUMAN')`, stateHuman, taskID)); err != nil {
		return err
	}
	if err = storeHumanHoldTx(ctx, tx, taskID, reason, detail, now, timeout); err != nil {
		return err
	}
	return tx.Commit()
}

// storeHumanHoldTx follows the caller's scoped PAUSED transition. A repeat
// cannot extend an open timeout, clear a circuit break or erase a pending read.
func storeHumanHoldTx(ctx context.Context, tx *sql.Tx, taskID, reason, detail string, now time.Time, timeout time.Duration) error {
	if timeout <= 0 {
		timeout = defaultHumanHoldTimeout
	}
	if !reviewedHint(detail) && detail != "" {
		detail = ""
	}
	if len(detail) > 450 {
		detail = detail[:450]
	}
	timeoutAt := now.Add(timeout).Unix()
	err := requireHoldUpdate(tx.ExecContext(ctx, `INSERT INTO control_human_holds(task_id,reason,detail,suspended_at,timeout_at,resume_observe_pending)
 SELECT id,?,?,?,?,0 FROM control_tasks WHERE id=? AND status=?
 ON CONFLICT(task_id) DO UPDATE SET reason=excluded.reason, detail=excluded.detail,
 suspended_at=excluded.suspended_at, timeout_at=excluded.timeout_at,
 resolved_at=NULL
 WHERE control_human_holds.resolved_at IS NOT NULL AND control_human_holds.circuit_broken=0
 AND control_human_holds.resume_observe_pending=0`,
		reason, detail, now.Unix(), timeoutAt, taskID, stateHuman))
	if err != nil {
		return err
	}
	payload, _ := json.Marshal(map[string]any{
		"task_id": taskID, "reason": reason, "detail": detail, "timeout_at": timeoutAt,
	})
	if _, err = tx.ExecContext(ctx, `INSERT INTO control_alert_records(id,kind,task_id,payload_json,created_at)
 VALUES(?,?,?,?,?)`, newOrchestrationID("alrt_"), "NEED_HUMAN", taskID, string(payload), now.Unix()); err != nil {
		return err
	}
	return transitionHoldParentTx(ctx, tx, taskID, stateHuman, now)
}

var errStaleHumanHold = errors.New("human hold no longer resumable")

// resumeNeedHuman returns the task to RUNNING and arms exactly one forced phone_observe.
func resumeNeedHuman(ctx context.Context, db *sql.DB, taskID string, now time.Time) error {
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var resolved sql.NullInt64
	var broken int
	err = tx.QueryRowContext(ctx, `SELECT resolved_at,circuit_broken FROM control_human_holds WHERE task_id=?`, taskID).
		Scan(&resolved, &broken)
	if errors.Is(err, sql.ErrNoRows) {
		// Resume without a hold record: still allow RUNNING transition by caller.
		return nil
	}
	if err != nil {
		return err
	}
	if broken == 1 || resolved.Valid {
		return errors.New("human hold already closed")
	}
	res, err := tx.ExecContext(ctx, `UPDATE control_tasks SET status=? WHERE id=? AND status=?`,
		stateRunning, taskID, stateHuman)
	if err != nil {
		return err
	}
	if n, _ := res.RowsAffected(); n != 1 {
		return errors.New("task not paused for human")
	}
	if err = resolveHumanHoldTx(ctx, tx, taskID, now); err != nil {
		return err
	}
	return tx.Commit()
}

// resolveHumanHoldTx runs after the caller's PAUSED_FOR_HUMAN -> RUNNING CAS.
// A manual pause can have no NEED_HUMAN row, or only an older resolved one.
// Never allow a broken or expired hold to fall through as a manual pause.
func resolveHumanHoldTx(ctx context.Context, tx *sql.Tx, taskID string, now time.Time) error {
	var resolved sql.NullInt64
	var broken int
	err := tx.QueryRowContext(ctx, `SELECT resolved_at,circuit_broken FROM control_human_holds WHERE task_id=?`, taskID).
		Scan(&resolved, &broken)
	if errors.Is(err, sql.ErrNoRows) {
		// Pre-upgrade feedback could commit before its automatic hold. Do not
		// invent a receipt or silently resume such a gap as a manual pause.
		var code string
		err = tx.QueryRowContext(ctx, `SELECT error_code FROM control_feedback WHERE task_id=? AND status<>?`, taskID, stateVerified).Scan(&code)
		if errors.Is(err, sql.ErrNoRows) {
			return nil
		}
		if err != nil {
			return err
		}
		if _, needed := needHumanReason(code); needed {
			return errStaleHumanHold
		}
		return nil
	}
	if err != nil {
		return err
	}
	if broken != 0 {
		return errStaleHumanHold
	}
	if resolved.Valid {
		return nil
	}
	if err = requireHoldUpdate(tx.ExecContext(ctx, `UPDATE control_human_holds
		SET resume_observe_pending=1, resolved_at=?
		WHERE task_id=? AND resolved_at IS NULL AND circuit_broken=0 AND timeout_at>?`,
		now.Unix(), taskID, now.Unix())); err != nil {
		return err
	}
	return transitionHoldParentTx(ctx, tx, taskID, stateRunning, now)
}

// A phone hold may stop its own task, never a different tenant's child.
// Only an unambiguous paused pair can resume. A stale parent cannot veto
// blocking the phone task or be revived by a late pause or timeout.
func transitionHoldParentTx(ctx context.Context, tx *sql.Tx, taskID, next string, now time.Time) error {
	var count int
	var parentID, parentState, childState string
	err := tx.QueryRowContext(ctx, `SELECT COUNT(*), COALESCE(MIN(p.id),''), COALESCE(MIN(p.status),''), COALESCE(MIN(c.status),'')
		FROM control_parent_children c JOIN control_tasks t ON t.id=c.child_task_id
		LEFT JOIN control_parent_tasks p ON p.id=c.parent_id AND p.device_id=t.device_id AND p.tenant_id=t.tenant_id
			AND p.workflow_id=t.workflow_id
		WHERE c.child_task_id=?`, taskID).Scan(&count, &parentID, &parentState, &childState)
	if err != nil || count == 0 {
		return err
	}
	paused := count == 1 && parentState == stateHuman && childState == stateHuman
	switch next {
	case stateRunning:
		if !paused {
			return errStaleHumanHold
		}
	case stateFailed:
		if !paused {
			return nil
		}
	case stateHuman:
		// Attached slots remain QUEUED until their first parent transition.
		if count != 1 || (parentState != stateRunning && parentState != stateHuman) ||
			(childState != stateQueued && childState != stateRunning && childState != stateHuman) {
			return nil
		}
	default:
		return errStaleHumanHold
	}
	if err = requireHoldUpdate(tx.ExecContext(ctx, `UPDATE control_parent_children SET status=?
		WHERE child_task_id=? AND parent_id=? AND status=?`, next, taskID, parentID, childState)); err != nil {
		return err
	}
	return requireHoldUpdate(tx.ExecContext(ctx, `UPDATE control_parent_tasks SET status=?, updated_at=?
		WHERE id=? AND status=?`, next, now.Unix(), parentID, parentState))
}

func requireHoldUpdate(res sql.Result, err error) error {
	if err != nil {
		return err
	}
	n, err := res.RowsAffected()
	if err != nil {
		return err
	}
	if n != 1 {
		return errStaleHumanHold
	}
	return nil
}

func forcedPhoneObserveResponse() modelResponse {
	call := modelToolCall{ID: "forced_observe_" + newOrchestrationID(""), Type: "function"}
	call.Function.Name = "phone_observe"
	call.Function.Arguments = "{}"
	var resp modelResponse
	resp.Choices = []struct {
		Message modelMessage `json:"message"`
		Finish  string       `json:"finish_reason"`
	}{{
		Message: modelMessage{Role: "assistant", ToolCalls: []modelToolCall{call}},
		Finish:  "tool_calls",
	}}
	return resp
}

// circuitBreakExpiredHolds auto-fails tasks whose NEED_HUMAN timeout elapsed.
func circuitBreakExpiredHolds(ctx context.Context, db *sql.DB, now time.Time) (int, error) {
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		return 0, err
	}
	defer tx.Rollback()
	// Expiry also runs on the request path. Bound each transaction so a
	// backlog cannot monopolise the control connection or delay STOP.
	// Honor explicit timeout_at when > 0 so durable 4h holds are NOT prematurely
	// killed at 30m by the legacy suspended_at fallback.
	rows, err := tx.QueryContext(ctx, `SELECT task_id FROM control_human_holds
 WHERE resolved_at IS NULL AND circuit_broken=0 AND ((timeout_at>0 AND timeout_at<=?) OR (timeout_at<=0 AND suspended_at<=?))
 ORDER BY timeout_at,task_id LIMIT 16`, now.Unix(), now.Add(-defaultHumanHoldTimeout).Unix())
	if err != nil {
		return 0, err
	}
	var ids []string
	for rows.Next() {
		var id string
		if err = rows.Scan(&id); err != nil {
			rows.Close()
			return 0, err
		}
		ids = append(ids, id)
	}
	rows.Close()
	if err = rows.Err(); err != nil {
		return 0, err
	}
	expired := 0
	for _, id := range ids {
		if err = requireHoldUpdate(tx.ExecContext(ctx, `UPDATE control_human_holds SET circuit_broken=1, resolved_at=?, resume_observe_pending=0
			WHERE task_id=? AND resolved_at IS NULL AND circuit_broken=0 AND ((timeout_at>0 AND timeout_at<=?) OR (timeout_at<=0 AND suspended_at<=?))`,
			now.Unix(), id, now.Unix(), now.Add(-defaultHumanHoldTimeout).Unix())); err != nil {
			return 0, err
		}
		result, err := tx.ExecContext(ctx, `UPDATE control_tasks SET status='FAILED',terminal_source='relay_hold_timeout',terminal_at=? WHERE id=? AND status=?`, now.Unix(), id, stateHuman)
		if err != nil {
			return 0, err
		}
		if n, err := result.RowsAffected(); err != nil {
			return 0, err
		} else if n == 0 {
			continue // Already terminal: no timeout alert or parent mutation.
		}
		payload, _ := json.Marshal(map[string]any{"task_id": id, "reason": "NEED_HUMAN_TIMEOUT"})
		if _, err = tx.ExecContext(ctx, `INSERT INTO control_alert_records(id,kind,task_id,payload_json,created_at)
 VALUES(?,?,?,?,?)`, newOrchestrationID("alrt_"), "NEED_HUMAN_TIMEOUT", id, string(payload), now.Unix()); err != nil {
			return 0, err
		}
		if err = transitionHoldParentTx(ctx, tx, id, stateFailed, now); err != nil {
			return 0, err
		}
		expired++
	}
	if err = tx.Commit(); err != nil {
		return 0, err
	}
	return expired, nil
}

// recordRuleFailure increments consecutive failures and demotes to stale at threshold.
// Demotion only: never promotes. Generates a re-collection request.
func recordRuleFailure(ctx context.Context, db *sql.DB, table, ruleID, workflowID, app, anchor string, threshold int, now time.Time) (stale bool, err error) {
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		return false, err
	}
	defer tx.Rollback()
	stale, err = recordRuleFailureTx(ctx, tx, table, ruleID, workflowID, app, anchor, threshold, now)
	if err != nil {
		return false, err
	}
	return stale, tx.Commit()
}

func recordRuleFailureTx(ctx context.Context, tx *sql.Tx, table, ruleID, workflowID, app, anchor string, threshold int, now time.Time) (stale bool, err error) {
	if threshold <= 0 {
		threshold = 3
	}
	switch table {
	case "error_taxonomy", "exception_playbooks", "golden_trajectories":
	default:
		return false, fmt.Errorf("unsupported rule table %q", table)
	}
	var fails int
	err = tx.QueryRowContext(ctx, `SELECT consecutive_failures FROM control_rule_health WHERE rule_table=? AND rule_id=?`, table, ruleID).Scan(&fails)
	if errors.Is(err, sql.ErrNoRows) {
		fails = 1
		_, err = tx.ExecContext(ctx, `INSERT INTO control_rule_health(rule_table,rule_id,consecutive_failures,last_outcome,updated_at)
 VALUES(?,?,1,'failure',?)`, table, ruleID, now.Unix())
	} else if err == nil {
		fails++
		_, err = tx.ExecContext(ctx, `UPDATE control_rule_health SET consecutive_failures=?, last_outcome='failure', updated_at=? WHERE rule_table=? AND rule_id=?`,
			fails, now.Unix(), table, ruleID)
	}
	if err != nil {
		return false, err
	}
	if fails < threshold {
		return false, nil
	}
	if _, err = tx.ExecContext(ctx, `UPDATE `+table+` SET status='stale' WHERE id=? AND status IN ('active','canary')`, ruleID); err != nil {
		return false, err
	}
	if _, err = tx.ExecContext(ctx, `UPDATE control_rule_health SET marked_stale_at=?, recollect_requested=1, updated_at=? WHERE rule_table=? AND rule_id=?`,
		now.Unix(), now.Unix(), table, ruleID); err != nil {
		return false, err
	}
	if _, err = tx.ExecContext(ctx, `INSERT INTO control_recollect_requests(id,rule_table,rule_id,workflow_id,app_package,page_anchor,reason,created_at)
 VALUES(?,?,?,?,?,?,?,?)`, newOrchestrationID("rcl_"), table, ruleID, workflowID, app, anchor, "consecutive_failures", now.Unix()); err != nil {
		return false, err
	}
	return true, nil
}

func recordRuleSuccess(ctx context.Context, db interface {
	ExecContext(context.Context, string, ...any) (sql.Result, error)
}, table, ruleID string, now time.Time) error {
	_, err := db.ExecContext(ctx, `INSERT INTO control_rule_health(rule_table,rule_id,consecutive_failures,last_outcome,updated_at)
 VALUES(?,?,0,'success',?)
 ON CONFLICT(rule_table,rule_id) DO UPDATE SET consecutive_failures=0, last_outcome='success', updated_at=excluded.updated_at`,
		table, ruleID, now.Unix())
	return err
}
