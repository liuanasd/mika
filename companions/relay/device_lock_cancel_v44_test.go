package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
)

// C03-2: a device cancel is one guarded atomic UPDATE; replaying it must never
// bump the generation twice, and a stale generation must be rejected outright.
func TestCancelTaskAtomicIdempotent(t *testing.T) {
	ctx := context.Background()
	store, err := openControlStore(ctx, filepath.Join(t.TempDir(), "control.db"), "owner-test-cancel-v44")
	if err != nil {
		t.Fatal(err)
	}
	defer store.db.Close()
	seedRunningTask(t, store, "task-1", "dev-1")
	if _, err := store.db.ExecContext(ctx, `UPDATE control_tasks SET tenant_id='t-1', lock_epoch=1 WHERE id='task-1'`); err != nil {
		t.Fatal(err)
	}
	id := controlIdentity{id: "dev-1", tenant: "t-1"}
	st, gen, err := cancelTaskAtomic(ctx, store.db, id, "task-1", 1)
	if err != nil || st != stateCancelled || gen != 2 {
		t.Fatalf("first cancel: st=%s gen=%d err=%v", st, gen, err)
	}
	st, gen, err = cancelTaskAtomic(ctx, store.db, id, "task-1", 1)
	if err != nil || st != stateCancelled || gen != 2 {
		t.Fatalf("replay must be idempotent: st=%s gen=%d err=%v", st, gen, err)
	}
	var src string
	var epoch int64
	if err := store.db.QueryRowContext(ctx, `SELECT terminal_source, lock_epoch FROM control_tasks WHERE id='task-1'`).Scan(&src, &epoch); err != nil {
		t.Fatal(err)
	}
	if src != "device_cancel" || epoch != 2 {
		t.Fatalf("provenance/epoch wrong: src=%s epoch=%d", src, epoch)
	}
}

func TestCancelTaskAtomicGenerationConflict(t *testing.T) {
	ctx := context.Background()
	store, err := openControlStore(ctx, filepath.Join(t.TempDir(), "control.db"), "owner-test-cancel-conflict-v44")
	if err != nil {
		t.Fatal(err)
	}
	defer store.db.Close()
	seedRunningTask(t, store, "task-1", "dev-1")
	if _, err := store.db.ExecContext(ctx, `UPDATE control_tasks SET tenant_id='t-1', lock_epoch=5 WHERE id='task-1'`); err != nil {
		t.Fatal(err)
	}
	id := controlIdentity{id: "dev-1", tenant: "t-1"}
	if _, _, err := cancelTaskAtomic(ctx, store.db, id, "task-1", 4); !errors.Is(err, errLockEpochConflict) {
		t.Fatalf("stale generation must conflict, got %v", err)
	}
	var status string
	var epoch int64
	if err := store.db.QueryRowContext(ctx, `SELECT status, lock_epoch FROM control_tasks WHERE id='task-1'`).Scan(&status, &epoch); err != nil {
		t.Fatal(err)
	}
	if status != stateRunning || epoch != 5 {
		t.Fatalf("conflict must not mutate the row: status=%s epoch=%d", status, epoch)
	}
	st, gen, err := cancelTaskAtomic(ctx, store.db, id, "task-1", 5)
	if err != nil || st != stateCancelled || gen != 6 {
		t.Fatalf("fresh generation cancel: st=%s gen=%d err=%v", st, gen, err)
	}
}

func TestCancelIdempotencyStoreAndConflictBody(t *testing.T) {
	ctx := context.Background()
	store, err := openControlStore(ctx, filepath.Join(t.TempDir(), "control.db"), "owner-test-cancel-idem-v44")
	if err != nil {
		t.Fatal(err)
	}
	defer store.db.Close()
	seedRunningTask(t, store, "task-1", "dev-1")
	if _, err := store.db.ExecContext(ctx, `UPDATE control_tasks SET tenant_id='t-1', lock_epoch=2 WHERE id='task-1'`); err != nil {
		t.Fatal(err)
	}
	id := controlIdentity{id: "dev-1", tenant: "t-1"}
	tx, err := store.db.BeginTx(ctx, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err := cancelIdempotencyStore(ctx, tx, id, "key-1", "task-1", stateCancelled, 3, `{"first":1}`); err != nil {
		t.Fatal(err)
	}
	if err := cancelIdempotencyStore(ctx, tx, id, "key-1", "task-1", stateCancelled, 9, `{"second":2}`); err != nil {
		t.Fatal(err)
	}
	if err := tx.Commit(); err != nil {
		t.Fatal(err)
	}
	tx2, err := store.db.BeginTx(ctx, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer tx2.Rollback()
	body, ok, err := cancelIdempotencyLookup(ctx, tx2, id, "key-1", "task-1")
	if err != nil || !ok || body != `{"first":1}` {
		t.Fatalf("replay must return the first stored answer: body=%s ok=%v err=%v", body, ok, err)
	}
	if _, ok, err := cancelIdempotencyLookup(ctx, tx2, id, "missing", "task-1"); err != nil || ok {
		t.Fatalf("unknown key must miss cleanly: ok=%v err=%v", ok, err)
	}
	conflict := lockConflictBody(ctx, tx2, id)
	if conflict["error"] != "LOCK_EPOCH_MISMATCH" || conflict["lock_state"] != "BUSY" {
		t.Fatalf("conflict body wrong: %v", conflict)
	}
	active, ok := conflict["active_task"].(map[string]any)
	if !ok || active["task_id"] != "task-1" || active["status"] != stateRunning {
		t.Fatalf("conflict must name the live holder: %v", conflict)
	}
	if conflict["lock_epoch"] != int64(2) {
		t.Fatalf("conflict epoch wrong: %v", conflict["lock_epoch"])
	}
}

// Exercise the authenticated production dispatch, SQLite transaction and
// public lock-v1 HTTP response, not only a helper against a seeded task.
func TestPlanV2WrongEpochDoesNotProjectUncommittedCancellation(t *testing.T) {
	g := installGateway(t)
	device := newTestInstallation(t)
	token, _ := device.register(t, g, device.fp, 200)
	up := newStepUpstream("offline-lock-epoch-fixture")
	up.client.Transport = v33ReplyTransport(func(r *http.Request) (*http.Response, error) {
		return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(
			`{"choices":[{"message":{"content":"{\"action_type\":\"wait\"}"},"finish_reason":"stop"}]}`))}, nil
	})
	g.control.upstream = up
	request := func(method, path string, body any) (int, map[string]any, string) {
		t.Helper()
		wire, err := json.Marshal(body)
		if err != nil {
			t.Fatal(err)
		}
		r := httptest.NewRequest(method, g.base+path, bytes.NewReader(wire))
		r.Header.Set("Content-Type", "application/json")
		if method == http.MethodPost {
			r.Header.Set("X-Mika-Plan", "v2")
		}
		r.Header.Set("X-Mika-Lock", "v1")
		r.Header.Set("X-Mika-Version-Code", "89")
		r.Header.Set("Authorization", "Bearer "+token)
		r.Header.Set("X-Mika-Device-Fingerprint", device.fp)
		w := httptest.NewRecorder()
		g.ServeHTTP(w, r)
		var out map[string]any
		if err = json.Unmarshal(w.Body.Bytes(), &out); err != nil {
			t.Fatalf("status=%d: non-JSON response %v", w.Code, err)
		}
		return w.Code, out, strings.TrimSpace(w.Body.String())
	}
	in := fixtureV36Image(t)
	in.Step = 1
	in.FrameID = strings.Repeat("c", 32)
	in.Apps = []planV2App{{Package: in.Package, Version: "1", Label: "Demo", Signer: digest("fixture")}}
	in.TaskID = "task_" + strings.Repeat("b", 32)
	in.Package = "com.wangzan101.mika.dev"
	in.Version = "1"
	in.Level, in.Image, in.Controls = "", "", nil
	in.Capabilities = []string{"tap", "wait", "observe", "fail"}
	code, initially, _ := request(http.MethodPost, "/api/v1/agent/step", &in)
	if code != 200 || initially["action_type"] != "wait" {
		t.Fatalf("create actual V2 task: status=%d output=%v", code, initially)
	}
	code, lock, _ := request(http.MethodGet, "/api/v1/auth/device", nil)
	if code != 200 || lock["lock_state"] != "BUSY" {
		t.Fatalf("expected active lock: %d %v", code, lock)
	}
	epoch, ok := lock["lock_epoch"].(float64)
	if !ok || epoch <= 0 {
		t.Fatalf("invalid lock generation: %v", lock)
	}
	cancel := func(gen int, key string) (int, map[string]any, string) {
		return request(http.MethodPost, "/api/v1/tasks/state", map[string]any{
			"task_id": in.TaskID, "state": "CANCELLED", "expected_lock_epoch": gen, "cancel_idempotency_key": key,
		})
	}
	code, conflict, _ := cancel(int(epoch)+1, "cancel_stale_generation")
	holder, holderOK := conflict["active_task"].(map[string]any)
	if code != 409 || conflict["lock_state"] != "BUSY" || conflict["lock_epoch"] != epoch ||
		!holderOK || holder["task_id"] != in.TaskID || holder["status"] != stateRunning {
		t.Fatalf("stale cancel reply must name the unchanged live holder: %d %v", code, conflict)
	}
	code, lock, _ = request(http.MethodGet, "/api/v1/auth/device", nil)
	if code != 200 || lock["lock_state"] != "BUSY" || lock["lock_epoch"] != epoch {
		t.Fatalf("wrong epoch changed committed device state: %d %v", code, lock)
	}
	code, done, first := cancel(int(epoch), "cancel_current_generation")
	if code != 200 || done["state"] != stateCancelled {
		t.Fatalf("actual cancel: %d %v", code, done)
	}
	code, _, replay := cancel(int(epoch), "cancel_current_generation")
	if code != 200 || replay != first {
		t.Fatalf("idempotent replay did not return the same receipt")
	}
	code, lock, _ = request(http.MethodGet, "/api/v1/auth/device", nil)
	if code != 200 || lock["lock_state"] != "FREE" || lock["lock_epoch"] != epoch+1 || lock["active_task"] != nil {
		t.Fatalf("valid cancel must commit exactly one generation advance: %d %v", code, lock)
	}
}
