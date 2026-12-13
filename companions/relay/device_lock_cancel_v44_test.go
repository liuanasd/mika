package main

import (
	"context"
	"errors"
	"path/filepath"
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
	body, ok, err := cancelIdempotencyLookup(ctx, tx2, id, "key-1")
	if err != nil || !ok || body != `{"first":1}` {
		t.Fatalf("replay must return the first stored answer: body=%s ok=%v err=%v", body, ok, err)
	}
	if _, ok, err := cancelIdempotencyLookup(ctx, tx2, id, "missing"); err != nil || ok {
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