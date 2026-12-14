package main

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// C03-1: an atomic FREE snapshot must never turn a SQLite failure into an absence.
func TestDeviceStatusV1DistinguishesNoRowsAndDBError(t *testing.T) {
	ctx := context.Background()
	store, err := openControlStore(ctx, filepath.Join(t.TempDir(), "control.db"), "owner-test-lock-v44")
	if err != nil {
		t.Fatal(err)
	}
	id := controlIdentity{id: "dev-1", tenant: "t-1"}
	task, status, epoch, side, err := deviceLockSnapshot(ctx, store.db, id)
	if err != nil || task != "" || status != "" || epoch != 1 || side != "" {
		t.Fatalf("empty live database must explicitly prove no holder: task=%q epoch=%d err=%v", task, epoch, err)
	}
	_ = store.db.Close()
	_, _, _, _, err = deviceLockSnapshot(ctx, store.db, id)
	if err == nil {
		t.Fatal("expected storage error, not free, after database close")
	}
}

func TestDeviceStatusLegacyCompatibility(t *testing.T) {
	ctx := context.Background()
	store, err := openControlStore(ctx, filepath.Join(t.TempDir(), "control.db"), "owner-test-lock-v44-legacy")
	if err != nil {
		t.Fatal(err)
	}
	defer store.db.Close()
	seedRunningTask(t, store, "task-1", "dev-1")
	if _, err := store.db.ExecContext(ctx, `UPDATE control_tasks SET tenant_id='t-1',
 status='PAUSED_FOR_HUMAN', lock_epoch=3, side_effect_state='UNKNOWN' WHERE id='task-1'`); err != nil {
		t.Fatal(err)
	}
	tid, st, gen, side, err := deviceLockSnapshot(ctx, store.db, controlIdentity{id: "dev-1", tenant: "t-1"})
	if err != nil || tid != "task-1" || st != stateHuman || gen != 3 || side != "UNKNOWN" {
		t.Fatalf("unexpected row: tid=%s st=%s gen=%d side=%s err=%v", tid, st, gen, side, err)
	}
	// Legacy callers (no X-Mika-Lock header) keep the exact two-field shape.
	c := &controlPlane{store: store, now: time.Now}
	w := httptest.NewRecorder()
	c.deviceStatus(w, httptest.NewRequest(http.MethodGet, "/api/v1/auth/device", nil),
		controlIdentity{id: "dev-1", tenant: "t-1", version: 83, general: true})
	if w.Code != http.StatusOK {
		t.Fatalf("legacy status: %d %s", w.Code, w.Body.String())
	}
	out := map[string]any{}
	if err := json.Unmarshal(w.Body.Bytes(), &out); err != nil {
		t.Fatal(err)
	}
	holder, ok := out["active_task"].(map[string]any)
	if !ok || holder["task_id"] != "task-1" || holder["status"] != stateHuman || len(holder) != 2 {
		t.Fatalf("legacy projection changed shape: %v", out["active_task"])
	}
	if _, has := out["lock_state"]; has {
		t.Fatalf("legacy projection must not carry lock_state: %v", out)
	}
}

// v1 projection: BUSY carries epoch + side-effect state, FREE carries the device's
// last epoch with a null active_task, and a closed DB yields 503 (never "free").
func TestDeviceStatusV1ProjectionAndStorageFailure(t *testing.T) {
	ctx := context.Background()
	store, err := openControlStore(ctx, filepath.Join(t.TempDir(), "control.db"), "owner-test-lock-v44-proj")
	if err != nil {
		t.Fatal(err)
	}
	seedRunningTask(t, store, "task-p1", "dev-p")
	if _, err := store.db.ExecContext(ctx, `UPDATE control_tasks SET tenant_id='t-p', lock_epoch=7
 WHERE id='task-p1'`); err != nil {
		t.Fatal(err)
	}
	c := &controlPlane{store: store, now: time.Now}
	read := func(device string) (int, map[string]any, http.Header) {
		t.Helper()
		req := httptest.NewRequest(http.MethodGet, "/api/v1/auth/device", nil)
		req.Header.Set("X-Mika-Lock", "v1")
		w := httptest.NewRecorder()
		c.deviceStatus(w, req, controlIdentity{id: device, tenant: "t-p", version: 84, general: true})
		out := map[string]any{}
		if len(w.Body.Bytes()) > 0 {
			if err := json.Unmarshal(w.Body.Bytes(), &out); err != nil {
				t.Fatal(err)
			}
		}
		return w.Code, out, w.Header()
	}
	code, out, hdr := read("dev-p")
	if code != http.StatusOK || hdr.Get("X-Mika-Lock") != "v1" {
		t.Fatalf("v1 busy: %d %v", code, out)
	}
	if out["lock_state"] != "BUSY" || out["lock_epoch"] != float64(7) {
		t.Fatalf("v1 busy projection: %v", out)
	}
	at, ok := out["active_task"].(map[string]any)
	if !ok || at["task_id"] != "task-p1" || at["side_effect_state"] != "NOT_ISSUED" {
		t.Fatalf("v1 active_task: %v", out["active_task"])
	}
	code, out, _ = read("dev-free")
	if code != http.StatusOK || out["lock_state"] != "FREE" || out["active_task"] != nil {
		t.Fatalf("v1 free projection: %d %v", code, out)
	}
	if out["lock_epoch"] != float64(1) {
		t.Fatalf("free device epoch must default to 1: %v", out)
	}
	_ = store.db.Close()
	code, out, _ = read("dev-p")
	if code != http.StatusServiceUnavailable {
		t.Fatalf("storage failure must be 503, got %d %v", code, out)
	}
	errObj, ok := out["error"].(map[string]any)
	if !ok || errObj["code"] != "CONTROL_STORAGE_UNAVAILABLE" {
		t.Fatalf("storage failure code: %v", out)
	}
}

// A newly issued proposal does not imply an Android effect. Once preflight
// consumes the ticket, even a revocation or lost response cannot prove no effect.
func TestDeviceStatusV1TreatsConsumedReceiptAsUnknownUntilReconciled(t *testing.T) {
	ctx := context.Background()
	store, err := openControlStore(ctx, filepath.Join(t.TempDir(), "control.db"), "owner-test-lock-receipt")
	if err != nil {
		t.Fatal(err)
	}
	defer store.db.Close()
	seedRunningTask(t, store, "task-locked", "dev-locked")
	if _, err = store.db.ExecContext(ctx, `UPDATE control_tasks SET tenant_id='t-lock', lock_epoch=4 WHERE id='task-locked'`); err != nil {
		t.Fatal(err)
	}
	if _, err = store.db.ExecContext(ctx, `INSERT INTO control_plan_v2(task_id,trace_json,state,step_no,pending_json,binding_hash) VALUES('task-locked','{}','RUNNING',1,'{}',?)`, strings.Repeat("a", 64)); err != nil {
		t.Fatal(err)
	}
	c := &controlPlane{store: store, now: time.Now}
	read := func(id controlIdentity) map[string]any {
		t.Helper()
		req := httptest.NewRequest(http.MethodGet, "/api/v1/auth/device", nil)
		req.Header.Set("X-Mika-Lock", "v1")
		w := httptest.NewRecorder()
		c.deviceStatus(w, req, id)
		var out map[string]any
		if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &out) != nil {
			t.Fatalf("projection unavailable: status=%d", w.Code)
		}
		return out
	}
	id := controlIdentity{id: "dev-locked", tenant: "t-lock", version: 89, general: true}
	for _, x := range []struct {
		action           string
		checked, invalid int
		want             string
	}{
		{"tap", 0, 0, "NOT_ISSUED"}, {"tap", 1, 0, "UNKNOWN"},
		{"input_text", 1, 1, "UNKNOWN"}, {"scroll", 1, 0, "UNKNOWN"},
		{"observe", 0, 0, "NOT_ISSUED"},
	} {
		if _, err = store.db.ExecContext(ctx, `UPDATE control_plan_v2 SET invalidated=?, pending_json=json_object('Action',?,'Checked',?) WHERE task_id='task-locked'`, x.invalid, x.action, x.checked); err != nil {
			t.Fatal(err)
		}
		out := read(id)
		holder, ok := out["active_task"].(map[string]any)
		if !ok || out["lock_state"] != "BUSY" || out["lock_epoch"] != float64(4) || holder["side_effect_state"] != x.want {
			t.Fatalf("action %s checked=%d: %v", x.action, x.checked, out)
		}
	}
	id.tenant = "other-tenant"
	out := read(id)
	if out["lock_state"] != "FREE" || out["active_task"] != nil || out["lock_epoch"] != float64(1) {
		t.Fatalf("cross-tenant projection leaked: %v", out)
	}
}

func TestDeviceLockConflictNeverReportsFreeOnPartialReadFailure(t *testing.T) {
	ctx := context.Background()
	store, err := openControlStore(ctx, filepath.Join(t.TempDir(), "control.db"), "owner-test-lock-race")
	if err != nil {
		t.Fatal(err)
	}
	defer store.db.Close()
	seedRunningTask(t, store, "task-conflict", "dev-conflict")
	if _, err = store.db.ExecContext(ctx, "UPDATE control_tasks SET tenant_id='tenant-conflict', lock_epoch=6 WHERE id='task-conflict'"); err != nil {
		t.Fatal(err)
	}
	tx, err := store.db.BeginTx(ctx, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()
	id := controlIdentity{id: "dev-conflict", tenant: "tenant-conflict"}
	if out := lockConflictBody(ctx, tx, id); out["lock_state"] != "BUSY" || out["lock_epoch"] != int64(6) {
		t.Fatalf("expected busy with exact generation: %v", out)
	}
	// Simulate an inconsistent store where the old MAX query still worked
	// but the active projection cannot be verified.
	if _, err = tx.ExecContext(ctx, "DROP TABLE control_plan_v2"); err != nil {
		t.Fatal(err)
	}
	out := lockConflictBody(ctx, tx, id)
	if out["lock_state"] != "UNKNOWN" || out["active_task"] != nil || out["lock_epoch"] != nil {
		t.Fatalf("partial read must never imply free or expose stale lock proof: %v", out)
	}
}
