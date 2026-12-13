package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"
	"time"
)

func readTerminal(t *testing.T, s *controlStore, taskID string) (string, string) {
	t.Helper()
	var status, source string
	if err := s.db.QueryRow(`SELECT status,COALESCE(terminal_source,'') FROM control_tasks WHERE id=?`, taskID).
		Scan(&status, &source); err != nil {
		t.Fatal(err)
	}
	return status, source
}

// The partial unique index is the device lock: a second active task for the same
// device can only be inserted once the previous one has left the active states.
func deviceLocked(t *testing.T, s *controlStore, deviceID string) bool {
	t.Helper()
	var active bool
	if err := s.db.QueryRow(`SELECT EXISTS(SELECT 1 FROM control_tasks WHERE device_id=?
 AND status IN ('QUEUED','RUNNING','PAUSED_FOR_HUMAN'))`, deviceID).Scan(&active); err != nil {
		t.Fatal(err)
	}
	return active
}

func queueForLockedDevice(t *testing.T, s *controlStore, deviceID string, at time.Time) error {
	t.Helper()
	_, err := s.db.ExecContext(context.Background(), `INSERT INTO control_tasks
 (id,device_id,request_id,request_hash,workflow_id,workflow_version,input,status,created_at,quota_day)
 SELECT 'task_after_unlock',?, 'req_after_unlock','hash_after_unlock',workflow_id,workflow_version,'{}','QUEUED',?,'2026-12-13'
 FROM control_tasks WHERE id='task_hold_long'`, deviceID, at.Unix())
	return err
}

// A killed app stops reporting steps. Its claim ends with the reporting window,
// so the device is free without waiting for the session. A claim that is still
// reporting, or was taken inside the window, is left running.
func TestSilentClaimReleasesDeviceAfterWindow(t *testing.T) {
	s := demoStore(t)
	ctx := context.Background()
	now := time.Unix(1_700_000_400, 0)
	if deviceSilenceWindow != 10*time.Minute {
		t.Fatalf("reporting window must stay at 10 minutes, got %v", deviceSilenceWindow)
	}
	tasks := []struct{ id, device string }{
		{"task_silent", "dev_silent"},
		{"task_reporting", "dev_reporting"},
		{"task_fresh", "dev_fresh"},
	}
	for _, task := range tasks {
		seedRunningTask(t, s, task.id, task.device)
	}
	claim := func(id string, at time.Time) {
		t.Helper()
		if _, err := s.db.ExecContext(ctx, `UPDATE control_tasks SET claimed_at=? WHERE id=?`, at.Unix(), id); err != nil {
			t.Fatal(err)
		}
	}
	claim(tasks[0].id, now.Add(-20*time.Minute))
	claim(tasks[1].id, now.Add(-20*time.Minute))
	claim(tasks[2].id, now.Add(-9*time.Minute))
	// A long task that keeps reporting is alive, however old its claim is.
	if _, err := s.db.ExecContext(ctx, `INSERT INTO control_steps(task_id,step_id,request_hash,started_at)
 VALUES('task_reporting','step-9','hash_reporting',?)`, now.Add(-5*time.Minute).Unix()); err != nil {
		t.Fatal(err)
	}
	if !deviceLocked(t, s, tasks[0].device) {
		t.Fatal("fixture must start with a locked device")
	}
	if err := expireSilent(ctx, s.db, now); err != nil {
		t.Fatal(err)
	}
	if status, source := readTerminal(t, s, tasks[0].id); status != stateFailed || source != "relay_claim_expiry" {
		t.Fatalf("silent claim must fail from the reporting window: %s %s", status, source)
	}
	var terminalAt int64
	if err := s.db.QueryRow(`SELECT terminal_at FROM control_tasks WHERE id=?`, tasks[0].id).Scan(&terminalAt); err != nil || terminalAt != now.Unix() {
		t.Fatalf("terminal time: %d %v", terminalAt, err)
	}
	if deviceLocked(t, s, tasks[0].device) {
		t.Fatal("silent claim still holds its device")
	}
	for _, task := range tasks[1:] {
		if status, _ := readTerminal(t, s, task.id); status != stateRunning {
			t.Fatalf("%s must keep running, got %s", task.id, status)
		}
	}
}

// A hold ends with its review window even when an older session armed a much
// longer timeout. A hold inside the window stays resumable, and closing a hold
// releases the device lock exactly once.
func TestHumanHoldEndsWithReviewWindow(t *testing.T) {
	s := demoStore(t)
	ctx := context.Background()
	now := time.Unix(1_700_000_500, 0)
	seedRunningTask(t, s, "task_hold_long", "dev_hold_long")
	seedRunningTask(t, s, "task_hold_fresh", "dev_hold_fresh")
	const sessionRemaining = 8 * time.Hour
	for _, hold := range []struct {
		id string
		at time.Time
	}{
		{"task_hold_long", now.Add(-31 * time.Minute)},
		{"task_hold_fresh", now.Add(-29 * time.Minute)},
	} {
		if err := suspendNeedHuman(ctx, s.db, hold.id, "risk_control", "", hold.at, sessionRemaining); err != nil {
			t.Fatal(err)
		}
	}
	var timeoutAt int64
	if err := s.db.QueryRow(`SELECT timeout_at FROM control_human_holds WHERE task_id='task_hold_long'`).Scan(&timeoutAt); err != nil ||
		timeoutAt <= now.Add(sessionRemaining-time.Hour).Unix() {
		t.Fatalf("fixture must reproduce the long session timeout: %d %v", timeoutAt, err)
	}
	if err := queueForLockedDevice(t, s, "dev_hold_long", now); err == nil {
		t.Fatal("a held task must keep the device locked before its window ends")
	}

	n, err := circuitBreakExpiredHolds(ctx, s.db, now)
	if err != nil || n != 1 {
		t.Fatalf("one hold must end: n=%d err=%v", n, err)
	}
	if status, source := readTerminal(t, s, "task_hold_long"); status != stateFailed || source != "relay_hold_timeout" {
		t.Fatalf("expired hold: %s %s", status, source)
	}
	var broken int
	var resolved sql.NullInt64
	if err := s.db.QueryRow(`SELECT circuit_broken,resolved_at FROM control_human_holds WHERE task_id='task_hold_long'`).
		Scan(&broken, &resolved); err != nil || broken != 1 || !resolved.Valid || resolved.Int64 != now.Unix() {
		t.Fatalf("hold row must close at the same instant: broken=%d resolved=%v err=%v", broken, resolved, err)
	}
	var alerts int
	if err := s.db.QueryRow(`SELECT COUNT(*) FROM control_alert_records WHERE kind='NEED_HUMAN_TIMEOUT' AND task_id='task_hold_long'`).
		Scan(&alerts); err != nil || alerts != 1 {
		t.Fatalf("timeout alert: %d %v", alerts, err)
	}
	if deviceLocked(t, s, "dev_hold_long") {
		t.Fatal("ended hold still holds its device")
	}
	if err := queueForLockedDevice(t, s, "dev_hold_long", now); err != nil {
		t.Fatalf("device must accept a new task after the hold ends: %v", err)
	}
	if status, _ := readTerminal(t, s, "task_hold_fresh"); status != stateHuman {
		t.Fatalf("a hold inside its window must stay paused, got %s", status)
	}
	if err := resumeNeedHuman(ctx, s.db, "task_hold_fresh", now); err != nil {
		t.Fatalf("a hold inside its window must stay resumable: %v", err)
	}
	// The reaper runs every 30 seconds. A second pass must change nothing.
	if n, err = circuitBreakExpiredHolds(ctx, s.db, now.Add(30*time.Second)); err != nil || n != 0 {
		t.Fatalf("a closed hold must not be counted again: n=%d err=%v", n, err)
	}
	if err := expireSilent(ctx, s.db, now); err != nil {
		t.Fatal(err)
	}
	if status, _ := readTerminal(t, s, "task_after_unlock"); status != stateQueued {
		t.Fatalf("an unclaimed queued task is not a silent claim, got %s", status)
	}
}

// A restarted app has lost its task ID. The device status names only this
// device's own lock holder, and nothing once that task has ended.
func TestDeviceStatusNamesOnlyOwnActiveTask(t *testing.T) {
	ctx := context.Background()
	store, err := openControlStore(ctx, filepath.Join(t.TempDir(), "control.db"), "owner-test-device-status")
	if err != nil {
		t.Fatal(err)
	}
	defer store.db.Close()
	seedRunningTask(t, store, "task_a1", "dev_status_a")
	seedRunningTask(t, store, "task_b1", "dev_status_b")
	// A dispatched task carries its tenant; the device status is tenant-scoped.
	if _, err := store.db.ExecContext(ctx, `UPDATE control_tasks SET tenant_id='tenant_status'
 WHERE device_id IN ('dev_status_a','dev_status_b')`); err != nil {
		t.Fatal(err)
	}
	c := &controlPlane{store: store, now: time.Now}
	read := func(device string) map[string]any {
		t.Helper()
		w := httptest.NewRecorder()
		c.deviceStatus(w, httptest.NewRequest(http.MethodGet, "/api/v1/auth/device", nil),
			controlIdentity{id: device, tenant: "tenant_status", version: 83, general: true})
		if w.Code != http.StatusOK {
			t.Fatalf("device status: %d %s", w.Code, w.Body.String())
		}
		out := map[string]any{}
		if err := json.Unmarshal(w.Body.Bytes(), &out); err != nil {
			t.Fatal(err)
		}
		return out
	}
	own := read("dev_status_a")["active_task"]
	holder, ok := own.(map[string]any)
	if !ok || holder["task_id"] != "task_a1" || holder["status"] != stateRunning || len(holder) != 2 {
		t.Fatalf("device must see its own lock holder only: %v", own)
	}
	if other := read("dev_status_b")["active_task"].(map[string]any); other["task_id"] != "task_b1" {
		t.Fatalf("a device must never see another device's task: %v", other)
	}
	if read("dev_status_none")["active_task"] != nil {
		t.Fatal("a free device must not report a lock holder")
	}
	if _, err := store.db.ExecContext(ctx, `UPDATE control_tasks SET status='CANCELLED' WHERE id='task_a1'`); err != nil {
		t.Fatal(err)
	}
	if read("dev_status_a")["active_task"] != nil {
		t.Fatal("an ended task must not be reported as the lock holder")
	}
}
