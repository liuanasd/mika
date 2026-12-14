package main

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"fmt"
	"strings"
	"testing"
)

func taskFKExec(t *testing.T, db *sql.DB, statement string) {
	t.Helper()
	if _, err := db.Exec(statement); err != nil {
		t.Fatal(err)
	}
}

func taskFKValue(t *testing.T, db *sql.DB, query string) string {
	t.Helper()
	var result string
	if err := db.QueryRow(query).Scan(&result); err != nil {
		t.Fatal(err)
	}
	return result
}

const countLegacyTaskEdges = `SELECT count(*) FROM sqlite_schema s,pragma_foreign_key_list(s.name) f
 WHERE s.type='table' AND f."table"='control_tasks_v43_pre_cancel'`

// Hash all values with their storage types and physical rowids. Include the
// healthy handoff, grandchildren, attached triggers, CHECKs and explicit indexes.
func taskFKSnapshot(t *testing.T, db *sql.DB) map[string]string {
	t.Helper()
	snapshot := map[string]string{}
	for _, table := range []string{
		"control_tasks", "control_steps", "control_feedback", "control_general_routes",
		"control_general_dispatch_entries", "control_task_user_ratings", "control_general_scope_pins",
		"control_v1_claim_receipts", "control_plan_v2", "control_plan_v2_checkpoint",
		"control_plan_v2_ledger", "control_plan_v2_frames", "control_plan_v2_handoff", "schema",
	} {
		query := "SELECT rowid,* FROM " + table + " ORDER BY rowid"
		switch table {
		case "schema":
			query = `SELECT type,name,replace(sql,'"control_tasks"','control_tasks') FROM sqlite_schema
 WHERE tbl_name IN ('control_steps','control_feedback','control_general_routes','control_general_dispatch_entries',
 'control_task_user_ratings','control_general_scope_pins','control_v1_claim_receipts','control_plan_v2',
 'control_plan_v2_handoff') ORDER BY type,name`
		case "control_plan_v2_frames", "control_plan_v2_handoff":
			query = "SELECT * FROM " + table + " ORDER BY 1,2"
		}
		rows, err := db.Query(query)
		if err != nil {
			t.Fatal(err)
		}
		columns, err := rows.Columns()
		if err != nil {
			t.Fatal(err)
		}
		data := make([]any, len(columns))
		dest := make([]any, len(data))
		for i := range dest {
			dest[i] = &data[i]
		}
		hash := sha256.New()
		n := 0
		for rows.Next() {
			if err = rows.Scan(dest...); err != nil {
				t.Fatal(err)
			}
			fmt.Fprintf(hash, "%#v\n", data)
			n++
		}
		if err = rows.Err(); err != nil || n == 0 {
			t.Fatalf("incomplete %s fixture: %d %v", table, n, err)
		}
		snapshot[table] = fmt.Sprintf("%d:%x", n, hash.Sum(nil))
	}
	return snapshot
}

func assertTaskFKSnapshot(t *testing.T, db *sql.DB, before map[string]string) {
	t.Helper()
	for table, digest := range taskFKSnapshot(t, db) {
		if before[table] != digest {
			t.Fatalf("historical %s changed: %s -> %s", table, before[table], digest)
		}
	}
	if taskFKValue(t, db, "PRAGMA foreign_keys") != "1" ||
		taskFKValue(t, db, "SELECT count(*) FROM sqlite_schema WHERE name='mika_task_fk_stage'") != "0" ||
		taskFKValue(t, db, "SELECT count(*) FROM fk_insert_audit") != "0" {
		t.Fatal("foreign keys disabled, staging table leaked or historical trigger replayed")
	}
}

// Only the in-process signed HTTP handlers and a disposable SQLite file. Use
// SQLite's original rename operation, not manually edited schema metadata.
func legacyTaskFKFixture(t *testing.T) (*groupWire, planV2Input, map[string]string) {
	t.Helper()
	t.Setenv("MIKA_PLAN_V2_MAX_STEPS", "1")
	h, in := newGroupWire(t, 1)
	history := in
	history.TaskID = "task_" + strings.Repeat("e", 32)
	for _, group := range []int{0, 1, 1} {
		ticket := h.ticket(history, group, 1)
		h.status(history, ticket.ActionID, 200)
		history = h.follow(history, ticket, "next")
	}
	h.terminal(history, stateVerified, 1, 3)
	db := h.g.control.store.db
	taskFKExec(t, db, `
 INSERT INTO control_general_dispatch_entries SELECT id,tenant_id,'key','example.app','entry:com.wangzan101.mika/dashboard_v1' FROM control_tasks;
 INSERT INTO control_general_scope_pins SELECT id,hex(zeroblob(32)) FROM control_tasks;
 INSERT INTO control_task_user_ratings SELECT id,'completed',7 FROM control_tasks;
 INSERT INTO control_v1_claim_receipts(task_id,binding_hash) SELECT id,hex(zeroblob(32)) FROM control_tasks;
 ALTER TABLE control_steps ADD COLUMN "extra payload" BLOB;
 ALTER TABLE control_steps ADD COLUMN other_key TEXT REFERENCES control_devices(id);
 UPDATE control_steps SET rowid=rowid+100,"extra payload"=x'0041FF00',other_key=(SELECT id FROM control_devices);
 CREATE INDEX fk_other_key ON control_steps(other_key) WHERE other_key IS NOT NULL;
 CREATE TABLE fk_insert_audit(task_id TEXT);
 CREATE TRIGGER fk_audit AFTER INSERT ON control_steps BEGIN INSERT INTO fk_insert_audit VALUES(NEW.task_id); END;`)
	before := taskFKSnapshot(t, db)
	parent := taskFKValue(t, db, "SELECT sql FROM sqlite_schema WHERE name='control_tasks'")
	handoff := taskFKValue(t, db, "SELECT sql FROM sqlite_schema WHERE name='control_plan_v2_handoff'")
	taskFKExec(t, db, `PRAGMA foreign_keys=OFF;
 BEGIN;
 CREATE TABLE saved_handoff AS SELECT * FROM control_plan_v2_handoff;
 DROP TABLE control_plan_v2_handoff;
 ALTER TABLE control_tasks RENAME TO control_tasks_v43_pre_cancel;
 `+parent+`;
 INSERT INTO control_tasks SELECT * FROM control_tasks_v43_pre_cancel;
 DROP TABLE control_tasks_v43_pre_cancel;
 `+handoff+`;
 INSERT INTO control_plan_v2_handoff SELECT * FROM saved_handoff;
 DROP TABLE saved_handoff;
 COMMIT;
 PRAGMA foreign_keys=ON;`)
	if err := migrateControlTasksDeviceCancel(context.Background(), db); err != nil {
		t.Fatal(err)
	}
	if taskFKValue(t, db, countLegacyTaskEdges) != "8" || taskFKValue(t, db, "PRAGMA quick_check") != "ok" {
		t.Fatal("fixture must reproduce all eight dangling edges despite quick_check=ok")
	}
	return h, in, before
}

func TestLegacyTaskForeignKeysReopenAndReceipt(t *testing.T) {
	h, in, before := legacyTaskFKFixture(t)
	db := h.g.control.store.db
	path := taskFKValue(t, db, "SELECT file FROM pragma_database_list WHERE name='main'")
	if body := h.send(in, 503); !strings.Contains(body, "CONTROL_STORAGE_UNAVAILABLE") || len(body)+1 != 89 {
		t.Fatalf("unexpected pre-repair error: %s", body)
	}
	if body := h.status(in, "", 404); !strings.Contains(body, "TASK_NOT_FOUND") || len(body)+1 != 63 {
		t.Fatalf("unexpected pre-repair status: %s", body)
	}
	for i := 0; i < 2; i++ {
		if err := db.Close(); err != nil {
			t.Fatal(err)
		}
		store, err := openControlStore(context.Background(), path, "test-owner-secret-long-enough-for-a-fixture")
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { store.db.Close() })
		h.g.control.store = store
		db = store.db
		assertTaskFKSnapshot(t, db, before)
		if taskFKValue(t, db, countLegacyTaskEdges) != "0" || taskFKValue(t, db, "SELECT count(*) FROM pragma_foreign_key_check") != "0" || taskFKValue(t, db, "PRAGMA quick_check") != "ok" {
			t.Fatalf("integrity failed after open %d", i+1)
		}
	}
	a := h.ticket(in, 0, 1)
	if !strings.Contains(h.status(in, a.ActionID, 200), `"checkpoint_mode":"RECEIPT"`) {
		t.Fatal("no receipt mode")
	}
	h.status(in, a.ActionID, 409)
	h.ticket(h.follow(in, a, "next"), 1, 1)
	if taskFKValue(t, db, "SELECT count(*) FROM fk_insert_audit") != "2" || taskFKValue(t, db, "SELECT count(*) FROM control_plan_v2_ledger WHERE step_no=1") != "2" {
		t.Fatal("missing first receipt, duplicate action, or lost trigger")
	}
}

func TestLegacyTaskForeignKeysRollback(t *testing.T) {
	for _, tc := range []struct{ name, damage, reason string }{
		{"orphan_in_last_child", `PRAGMA foreign_keys=OFF;
 INSERT INTO control_plan_v2(task_id,trace_json,state,step_no,pending_json,binding_hash)
 VALUES('orphan','{}','FAILED',0,'{}',hex(zeroblob(32))); PRAGMA foreign_keys=ON;`, "orphan task child"},
		// Simulate historical invalid data, with checks back on before repair.
		// Re-insertion into the last child must roll back all previous copies.
		{"restore_check_failure", `PRAGMA ignore_check_constraints=ON;
 UPDATE control_plan_v2 SET step_no=16; PRAGMA ignore_check_constraints=OFF;`, "CHECK constraint failed"},
		{"unknown_empty_edge", `CREATE TABLE unrelated_child(task_id TEXT REFERENCES control_tasks_v43_pre_cancel(id))`, "failed integrity check"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			h, _, _ := legacyTaskFKFixture(t)
			db := h.g.control.store.db
			taskFKExec(t, db, tc.damage)
			before := taskFKSnapshot(t, db)
			edges := taskFKValue(t, db, countLegacyTaskEdges)
			err := repairLegacyTaskForeignKeys(context.Background(), db)
			if err == nil || !strings.Contains(err.Error(), tc.reason) {
				t.Fatalf("unexpected repair result: %v", err)
			}
			assertTaskFKSnapshot(t, db, before)
			if taskFKValue(t, db, countLegacyTaskEdges) != edges {
				t.Fatal("partial schema repair committed")
			}
		})
	}
}
