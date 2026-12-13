package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"
	"time"
)

// C03-1: sql.ErrNoRows (legitimately free) must never be confused with a real
// storage failure, and the lock generation must survive the projection.
func TestDeviceStatusV1DistinguishesNoRowsAndDBError(t *testing.T) {
	ctx := context.Background()
	store, err := openControlStore(ctx, filepath.Join(t.TempDir(), "control.db"), "owner-test-lock-v44")
	if err != nil {
		t.Fatal(err)
	}
	id := controlIdentity{id: "dev-1", tenant: "t-1"}
	_, _, _, _, err = deviceActiveTask(ctx, store.db, id)
	if !errors.Is(err, sql.ErrNoRows) {
		t.Fatalf("expected sql.ErrNoRows, got %v", err)
	}
	_ = store.db.Close()
	_, _, _, _, err = deviceActiveTask(ctx, store.db, id)
	if err == nil || errors.Is(err, sql.ErrNoRows) {
		t.Fatalf("expected real db error after close, got %v", err)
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
	tid, st, gen, side, err := deviceActiveTask(ctx, store.db, controlIdentity{id: "dev-1", tenant: "t-1"})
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