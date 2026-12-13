package main

import (
	"context"
	"database/sql"
	"errors"
	"testing"
	"time"
)

func seedRunningTask(t *testing.T, s *controlStore, taskID, deviceID string) {
	t.Helper()
	ctx := context.Background()
	if _, err := s.db.ExecContext(ctx, `INSERT OR IGNORE INTO control_users(id,tier,daily_quota) VALUES('u1','free',10)`); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.ExecContext(ctx, `INSERT OR IGNORE INTO control_devices(id,user_id,fingerprint_hash,token_hash)
 VALUES(?,?,?,?)`, deviceID, "u1", "fp_"+deviceID, "tok_"+deviceID); err != nil {
		t.Fatal(err)
	}
	contract := testRuleWF()
	raw, err := s.protect(contract)
	if err != nil {
		t.Fatal(err)
	}
	if _, err = s.db.ExecContext(ctx, `INSERT OR IGNORE INTO control_workflows(id,version,contract,active) VALUES(?,?,?,1)`,
		contract.ID, 1, raw); err != nil {
		t.Fatal(err)
	}
	if _, err = s.db.ExecContext(ctx, `INSERT INTO control_tasks
 (id,device_id,request_id,request_hash,workflow_id,workflow_version,input,status,created_at,quota_day)
 VALUES(?,?,?,?,?,?,?,'RUNNING',?,?)`,
		taskID, deviceID, "req_"+taskID, "hash_"+taskID, contract.ID, 1, "{}", time.Now().Unix(), "2026-12-11"); err != nil {
		t.Fatal(err)
	}
}

func TestParentChildOrchestration(t *testing.T) {
	s := demoStore(t)
	ctx := context.Background()
	now := time.Unix(1_700_000_000, 0)
	device := "dev_parent_1"
	parentID, err := createParentTask(ctx, s.db, device, "device_info", []string{"login_verify", "clear_popup", "main_collect"}, now)
	if err != nil {
		t.Fatal(err)
	}
	vars, err := readSessionVars(ctx, s.db, parentID)
	if err != nil || len(vars) != 0 {
		t.Fatalf("empty blackboard expected: %v %v", vars, err)
	}
	if _, err = createParentTask(ctx, s.db, device, "device_info", []string{"boss_login"}, now); err == nil {
		t.Fatal("business-specific slot must be rejected")
	}

	seedRunningTask(t, s, "task_child_a", device)
	if err = attachChildTask(ctx, s.db, parentID, "task_child_a", "login_verify", now); err != nil {
		t.Fatal(err)
	}
	seedRunningTask(t, s, "task_child_b", device+"_b")
	if err = attachChildTask(ctx, s.db, parentID, "task_child_b", "clear_popup", now); err == nil {
		t.Fatal("serial dispatch must block second in-flight child")
	}
	if err = onChildTerminal(ctx, s.db, "task_child_a", stateVerified, sessionVars{"login_ok": true}, now); err != nil {
		t.Fatal(err)
	}
	vars, err = readSessionVars(ctx, s.db, parentID)
	if err != nil || vars["login_ok"] != true {
		t.Fatalf("session_vars not merged: %v %v", vars, err)
	}
	var parentStatus string
	if err = s.db.QueryRow(`SELECT status FROM control_parent_tasks WHERE id=?`, parentID).Scan(&parentStatus); err != nil || parentStatus != "RUNNING" {
		t.Fatalf("parent should stay RUNNING until all children done: %s %v", parentStatus, err)
	}
	if err = attachChildTask(ctx, s.db, parentID, "task_child_b", "clear_popup", now); err != nil {
		t.Fatal(err)
	}
	if err = onChildTerminal(ctx, s.db, "task_child_b", "FAILED", nil, now); err != nil {
		t.Fatal(err)
	}
	if err = s.db.QueryRow(`SELECT status FROM control_parent_tasks WHERE id=?`, parentID).Scan(&parentStatus); err != nil || parentStatus != "FAILED" {
		t.Fatalf("failed child must stop parent: %s %v", parentStatus, err)
	}

	// Fresh parent that completes fully.
	parentID, err = createParentTask(ctx, s.db, "dev_parent_2", "device_info", []string{"login_verify", "main_collect"}, now)
	if err != nil {
		t.Fatal(err)
	}
	seedRunningTask(t, s, "task_c1", "dev_parent_2")
	seedRunningTask(t, s, "task_c2", "dev_parent_2b")
	if err = attachChildTask(ctx, s.db, parentID, "task_c1", "", now); err != nil {
		t.Fatal(err)
	}
	if err = onChildTerminal(ctx, s.db, "task_c1", stateVerified, sessionVars{"a": 1}, now); err != nil {
		t.Fatal(err)
	}
	if err = attachChildTask(ctx, s.db, parentID, "task_c2", "", now); err != nil {
		t.Fatal(err)
	}
	if err = onChildTerminal(ctx, s.db, "task_c2", stateVerified, sessionVars{"b": 2}, now); err != nil {
		t.Fatal(err)
	}
	if err = s.db.QueryRow(`SELECT status FROM control_parent_tasks WHERE id=?`, parentID).Scan(&parentStatus); err != nil || parentStatus != stateVerified {
		t.Fatalf("parent completes only when all children VERIFIED_DONE: %s %v", parentStatus, err)
	}
	vars, _ = readSessionVars(ctx, s.db, parentID)
	if vars["a"] != float64(1) || vars["b"] != float64(2) {
		t.Fatalf("blackboard merge broken: %#v", vars)
	}
}

// Legacy marker-level check only. Production issuance is bound to a durable step.
// consumeForcedObserve returns true once if the next phone action must be phone_observe.
func consumeForcedObserve(ctx context.Context, db *sql.DB, taskID string) (bool, error) {
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		return false, err
	}
	defer tx.Rollback()
	var pending int
	err = tx.QueryRowContext(ctx, `SELECT resume_observe_pending FROM control_human_holds WHERE task_id=?`, taskID).Scan(&pending)
	if errors.Is(err, sql.ErrNoRows) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	if pending != 1 {
		return false, nil
	}
	if _, err = tx.ExecContext(ctx, `UPDATE control_human_holds SET resume_observe_pending=0 WHERE task_id=?`, taskID); err != nil {
		return false, err
	}
	if err = tx.Commit(); err != nil {
		return false, err
	}
	return true, nil
}

func TestNeedHumanSuspendResumeAndTimeout(t *testing.T) {
	s := demoStore(t)
	ctx := context.Background()
	now := time.Unix(1_700_000_100, 0)
	device := "dev_human_1"
	taskID := "task_human_1"
	seedRunningTask(t, s, taskID, device)

	if err := suspendNeedHuman(ctx, s.db, taskID, "CAPTCHA_BLOCK", "验证码出现", now, time.Minute); err != nil {
		t.Fatal(err)
	}
	var status, reason string
	var pending, alerts int
	if err := s.db.QueryRow(`SELECT status FROM control_tasks WHERE id=?`, taskID).Scan(&status); err != nil || status != stateHuman {
		t.Fatalf("want PAUSED_FOR_HUMAN, got %s %v", status, err)
	}
	if err := s.db.QueryRow(`SELECT reason,resume_observe_pending FROM control_human_holds WHERE task_id=?`, taskID).Scan(&reason, &pending); err != nil {
		t.Fatal(err)
	}
	if reason != "captcha" || pending != 0 {
		t.Fatalf("hold record wrong: %s %d", reason, pending)
	}
	if err := s.db.QueryRow(`SELECT COUNT(*) FROM control_alert_records WHERE kind='NEED_HUMAN' AND task_id=?`, taskID).Scan(&alerts); err != nil || alerts != 1 {
		t.Fatalf("alert missing: %d %v", alerts, err)
	}

	if err := resumeNeedHuman(ctx, s.db, taskID, now.Add(time.Second)); err != nil {
		t.Fatal(err)
	}
	if err := s.db.QueryRow(`SELECT status FROM control_tasks WHERE id=?`, taskID).Scan(&status); err != nil || status != stateRunning {
		t.Fatalf("resume status: %s %v", status, err)
	}
	force, err := consumeForcedObserve(ctx, s.db, taskID)
	if err != nil || !force {
		t.Fatalf("forced observe pending: %v %v", force, err)
	}
	force, err = consumeForcedObserve(ctx, s.db, taskID)
	if err != nil || force {
		t.Fatalf("forced observe must be one-shot: %v %v", force, err)
	}
	resp := forcedPhoneObserveResponse()
	if len(resp.Choices) != 1 || len(resp.Choices[0].Message.ToolCalls) != 1 ||
		resp.Choices[0].Message.ToolCalls[0].Function.Name != "phone_observe" {
		t.Fatalf("forced response not phone_observe: %#v", resp)
	}

	// Timeout circuit-break
	task2 := "task_human_2"
	seedRunningTask(t, s, task2, "dev_human_2")
	if err := suspendNeedHuman(ctx, s.db, task2, "login_expired", "", now, time.Minute); err != nil {
		t.Fatal(err)
	}
	n, err := circuitBreakExpiredHolds(ctx, s.db, now.Add(2*time.Minute))
	if err != nil || n != 1 {
		t.Fatalf("circuit break: n=%d err=%v", n, err)
	}
	if err := s.db.QueryRow(`SELECT status FROM control_tasks WHERE id=?`, task2).Scan(&status); err != nil || status != "FAILED" {
		t.Fatalf("timeout should FAIL task: %s %v", status, err)
	}
	if err := resumeNeedHuman(ctx, s.db, task2, now.Add(3*time.Minute)); err == nil {
		t.Fatal("cannot resume after circuit break")
	}
}

func TestNeedHumanStopsParent(t *testing.T) {
	s := demoStore(t)
	ctx := context.Background()
	now := time.Unix(1_700_000_200, 0)
	parentID, err := createParentTask(ctx, s.db, "dev_p", "device_info", []string{"login_verify", "main_collect"}, now)
	if err != nil {
		t.Fatal(err)
	}
	seedRunningTask(t, s, "task_p_child", "dev_p")
	if err = attachChildTask(ctx, s.db, parentID, "task_p_child", "login_verify", now); err != nil {
		t.Fatal(err)
	}
	if err = suspendNeedHuman(ctx, s.db, "task_p_child", "risk_control", "", now, time.Minute); err != nil {
		t.Fatal(err)
	}
	var parentStatus, childStatus string
	_ = s.db.QueryRow(`SELECT status FROM control_parent_tasks WHERE id=?`, parentID).Scan(&parentStatus)
	_ = s.db.QueryRow(`SELECT status FROM control_parent_children WHERE child_task_id=?`, "task_p_child").Scan(&childStatus)
	if parentStatus != stateHuman || childStatus != stateHuman {
		t.Fatalf("NEED_HUMAN must pause parent+child: parent=%s child=%s", parentStatus, childStatus)
	}
}

func TestDriftGuardDemotionOnly(t *testing.T) {
	s := demoStore(t)
	ctx := context.Background()
	now := time.Unix(1_700_000_300, 0)
	c := testRuleWF()
	if _, err := s.db.Exec(`INSERT INTO error_taxonomy
 (id,workflow_id,app_package,page_anchor,error_code,category,fingerprint_json,action_policy,hint_text,version,status,approved_at)
 VALUES('rule_drift',?,?,?,'E_DRIFT','execution','{}','retry_local','漂移规则',1,'active',1)`,
		c.ID, qaPkg, qaID); err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 2; i++ {
		stale, err := recordRuleFailure(ctx, s.db, "error_taxonomy", "rule_drift", c.ID, qaPkg, qaID, 3, now)
		if err != nil || stale {
			t.Fatalf("early demotion: stale=%v err=%v", stale, err)
		}
	}
	stale, err := recordRuleFailure(ctx, s.db, "error_taxonomy", "rule_drift", c.ID, qaPkg, qaID, 3, now)
	if err != nil || !stale {
		t.Fatalf("threshold demotion expected: stale=%v err=%v", stale, err)
	}
	var status string
	if err = s.db.QueryRow(`SELECT status FROM error_taxonomy WHERE id='rule_drift'`).Scan(&status); err != nil || status != "stale" {
		t.Fatalf("want stale demotion, got %s %v", status, err)
	}
	var rec int
	if err = s.db.QueryRow(`SELECT COUNT(*) FROM control_recollect_requests WHERE rule_id='rule_drift'`).Scan(&rec); err != nil || rec != 1 {
		t.Fatalf("recollect request missing: %d %v", rec, err)
	}
	if err = recordRuleSuccess(ctx, s.db, "error_taxonomy", "rule_other", now); err != nil {
		t.Fatal(err)
	}
	// Success path must never promote.
	var promoted int
	if err = s.db.QueryRow(`SELECT COUNT(*) FROM error_taxonomy WHERE status='active' AND id='rule_drift'`).Scan(&promoted); err != nil || promoted != 0 {
		t.Fatalf("demoted rule must not auto-promote: %d", promoted)
	}
}

func TestOrchestrationSchemaIdempotent(t *testing.T) {
	s := demoStore(t)
	ctx := context.Background()
	if _, err := s.db.ExecContext(ctx, orchestrationSchema); err != nil {
		t.Fatal(err)
	}
	var n int
	if err := s.db.QueryRow(`SELECT COUNT(*) FROM sqlite_schema WHERE type='table' AND name IN
 ('control_parent_tasks','control_parent_children','control_human_holds','control_alert_records','control_rule_health','control_recollect_requests')`).Scan(&n); err != nil || n != 6 {
		t.Fatalf("tables=%d err=%v", n, err)
	}
}
