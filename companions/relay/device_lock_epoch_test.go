package main

import (
	"context"
	"database/sql"
	"path/filepath"
	"strings"
	"testing"
)

// An authenticated V2 customer reuses its installation, not a lock generation.
// A past active epoch or FREE receipt must not authorize a new task, even if
// the caller supplies that new task's current ID and a fresh idempotency key.
func TestDeviceLockEpochStalePredecessorHTTP(t *testing.T) {
	f := newCancelWireFixture(t)
	a := f.start("v2", "a")
	cancel := func(task, key string, epoch int64, want int) string {
		t.Helper()
		body := cancelWireBody(task, "v2")
		body["expected_lock_epoch"] = epoch
		body["cancel_idempotency_key"] = key
		return f.post("tasks/state", "v2", true, body, want)
	}
	cancel(a, "cancel-a", 1, 200)
	f.check(a, stateCancelled, 2, 1)
	b := f.startAt("v2", "b", 3)
	for _, stale := range []int64{1, 2} {
		denied := cancel(b, "stale-epoch", stale, 409)
		if !strings.Contains(denied, `"LOCK_EPOCH_MISMATCH"`) || !strings.Contains(denied, b) || !strings.Contains(denied, `"lock_epoch":3`) {
			t.Fatalf("wrong stale-lock reply: %s", denied)
		}
		f.check(b, stateRunning, 3, 0)
	}
	cancel(b, "cancel-b", 3, 200)
	f.check(b, stateCancelled, 4, 1)
	f.check(a, stateCancelled, 2, 1)
}

const insertEpochFixture = `INSERT INTO control_tasks
 (id,device_id,tenant_id,request_id,request_hash,workflow_id,workflow_version,input,status,created_at,quota_day)
 VALUES(?1,?2,?3,?1,'fixture',?4,?5,'','QUEUED',1,'')`

func TestDeviceLockEpochSQLiteContenders(t *testing.T) {
	f := newCancelWireFixture(t)
	old := f.start("v2", "a")
	body := cancelWireBody(old, "v2")
	body["expected_lock_epoch"] = 1
	body["cancel_idempotency_key"] = "previous"
	f.post("tasks/state", "v2", true, body, 200)
	db := f.g.control.store.db
	ctx := context.Background()
	var wf, tenant string
	var version int
	if err := db.QueryRow(`SELECT workflow_id,workflow_version,tenant_id FROM control_tasks WHERE id=?`, old).Scan(&wf, &version, &tenant); err != nil {
		t.Fatal(err)
	}
	id := controlIdentity{id: f.device, tenant: tenant}
	// A transaction that fails later must not reserve a generation.
	tx, err := db.Begin()
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()
	if _, err = tx.Exec(insertEpochFixture, "aborted", id.id, tenant, wf, version); err != nil {
		t.Fatal(err)
	}
	if epoch, e := deviceLockEpoch(ctx, tx, id); e != nil || epoch != 3 {
		t.Fatalf("in-transaction epoch=%d: %v", epoch, e)
	}
	if err = tx.Rollback(); err != nil {
		t.Fatal(err)
	}
	if epoch, e := deviceLockEpoch(ctx, db, id); e != nil || epoch != 2 {
		t.Fatalf("rollback consumed epoch %d: %v", epoch, e)
	}
	// Two actual SQLite transactions on different physical connections.
	// Production also serializes writers in-process, so this tests the database
	// mutex even under contention from another process.
	db.SetMaxOpenConns(2)
	type outcome struct {
		task string
		err  error
	}
	ready := make(chan struct{})
	done := make(chan outcome, 2)
	for _, task := range []string{"queue-a", "queue-b"} {
		candidate, e := db.BeginTx(ctx, nil)
		if e != nil {
			close(ready)
			t.Fatal(e)
		}
		go func() {
			<-ready
			_, e := candidate.ExecContext(ctx, insertEpochFixture, task, id.id, tenant, wf, version)
			if e != nil {
				candidate.Rollback()
			} else {
				e = candidate.Commit()
			}
			done <- outcome{task, e}
		}()
	}
	close(ready)
	a, b := <-done, <-done
	if a.err != nil {
		a, b = b, a
	}
	if a.err != nil || b.err == nil || !strings.Contains(b.err.Error(), "UNIQUE constraint failed: control_tasks.device_id") {
		t.Fatalf("expected exactly one SQLite device-mutex winner, got %v and %v", a.err, b.err)
	}
	holder, status, epoch, _, err := deviceLockSnapshot(ctx, db, id)
	if err != nil || holder != a.task || status != stateQueued || epoch != 3 {
		t.Fatalf("wrong holder %q %q %d: %v", holder, status, epoch, err)
	}
	f.check(old, stateCancelled, 2, 1)
	var n int
	if err = db.QueryRow("SELECT COUNT(*) FROM control_tasks WHERE device_id=?", id.id).Scan(&n); err != nil || n != 2 {
		t.Fatalf("partial task left over: count=%d err=%v", n, err)
	}
}

func TestDeviceLockEpochDoesNotRotateOnSessionHandoff(t *testing.T) {
	h := newSessionHarness(t, "1")
	first := h.issue("open_app")
	h.status(first.Pending.ID, 200)
	next := h.issue("open_app")
	if first.Trace.TaskID != next.Trace.TaskID || next.Session.ID == first.Session.ID || next.Pending.ID == first.Pending.ID {
		t.Fatal("invalid session handoff")
	}
	h.status(first.Pending.ID, 409)
	h.status(next.Pending.ID, 200)
	holder, status, epoch, _, err := deviceLockSnapshot(context.Background(), h.c.store.db, h.id)
	if err != nil || holder != first.Trace.TaskID || status != stateRunning || epoch != 1 {
		t.Fatalf("session renewed the device lease: %q %q %d %v", holder, status, epoch, err)
	}
}

// Simulate an existing pre-widening CHECK with tenant IDs and non-monotonic
// history. Migration may add indexes/triggers, never rewrite old ownership.
func TestDeviceLockEpochLegacyMigration(t *testing.T) {
	ctx := context.Background()
	path := filepath.Join(t.TempDir(), "legacy.db")
	dsn, err := controlDSN(path)
	if err != nil {
		t.Fatal(err)
	}
	db, err := sql.Open("sqlite", dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	_, err = db.Exec(controlSchema + `
 ALTER TABLE control_tasks ADD COLUMN tenant_id TEXT NOT NULL DEFAULT 'default';
 ALTER TABLE control_tasks ADD COLUMN terminal_source TEXT CHECK(terminal_source IN ('authenticated_device_state','relay_claim_expiry'));
 ALTER TABLE control_tasks ADD COLUMN lock_epoch INTEGER NOT NULL DEFAULT 1;
 INSERT INTO control_users(id) VALUES('user');
 INSERT INTO control_devices(id,user_id,fingerprint_hash,token_hash) VALUES('d','user','f','t'),('other','user','g','u');
 INSERT INTO control_workflows(id,version,contract) VALUES('wf',1,X'00');
 INSERT INTO control_tasks(id,device_id,tenant_id,request_id,request_hash,workflow_id,workflow_version,input,status,created_at,quota_day,lock_epoch,terminal_source)
 VALUES ('highest','d','tenant','r1','h1','wf',1,'alpha','FAILED',1,'',41,'relay_claim_expiry'),
 ('later','d','tenant','r2','h2','wf',1,'beta','CANCELLED',2,'',2,'authenticated_device_state'),
 ('another-tenant','d','foreign','r3','h3','wf',1,'gamma','FAILED',3,'',90,'relay_claim_expiry'),
 ('another-device','other','tenant','r4','h4','wf',1,'delta','FAILED',4,'',91,'relay_claim_expiry');`)
	if err != nil {
		t.Fatal(err)
	}
	if err = db.Close(); err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 2; i++ {
		store, e := openControlStore(ctx, path, "fixture-epoch")
		if e != nil {
			t.Fatal(e)
		}
		database := store.db
		var history, quick string
		e = database.QueryRow(`SELECT group_concat(record,';') FROM (
     SELECT id||':'||device_id||':'||tenant_id||':'||input||':'||lock_epoch||':'||terminal_source AS record
     FROM control_tasks WHERE id!='next' ORDER BY created_at)`).Scan(&history)
		if e != nil || history != "highest:d:tenant:alpha:41:relay_claim_expiry;later:d:tenant:beta:2:authenticated_device_state;another-tenant:d:foreign:gamma:90:relay_claim_expiry;another-device:other:tenant:delta:91:relay_claim_expiry" {
			t.Fatalf("open=%d unexpected historical rows %q %v", i+1, history, e)
		}
		if i == 0 {
			if _, e = database.Exec(insertEpochFixture, "next", "d", "tenant", "wf", 1); e != nil {
				t.Fatal(e)
			}
		}
		id := controlIdentity{id: "d", tenant: "tenant"}
		holder, status, epoch, _, e := deviceLockSnapshot(ctx, database, id)
		if e != nil || holder != "next" || status != stateQueued || epoch != 42 {
			t.Fatalf("wrong lock after reopen: %q %q %d %v", holder, status, epoch, e)
		}
		if current, e := deviceLockEpoch(ctx, database, id); e != nil || current != epoch {
			t.Fatalf("holder/high-water mismatch: %d %d %v", epoch, current, e)
		}
		if e = database.QueryRow("PRAGMA quick_check").Scan(&quick); e != nil || quick != "ok" {
			t.Fatal(quick, e)
		}
		if e = database.Close(); e != nil {
			t.Fatal(e)
		}
	}
}
