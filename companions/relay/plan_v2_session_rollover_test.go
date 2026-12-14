package main

import (
	"context"
	"database/sql"
	"path/filepath"
	"testing"
)

// openTestControlDB opens a fresh control store (running all v4.4 migrations,
// including M03 control_user_tasks) and returns its *sql.DB for direct seeding.
func openTestControlDB(t *testing.T) *sql.DB {
	t.Helper()
	store, err := openControlStore(context.Background(), filepath.Join(t.TempDir(), "control.db"), "owner-test-rollover-v44")
	if err != nil {
		t.Fatalf("open control store: %v", err)
	}
	t.Cleanup(func() { store.db.Close() })
	return store.db
}

func testRolloverTx(db *sql.DB, task string, revision int) (rolloverResult, error) {
	tx, err := db.Begin()
	if err != nil {
		return rolloverResult{}, err
	}
	defer tx.Rollback()
	r, err := rolloverInferenceSession(context.Background(), tx, &planV2Trace{TaskID: task, DeviceID: "dev-1", TenantID: "t-1", Revision: revision}, 2)
	if err != nil {
		return rolloverResult{}, err
	}
	return r, tx.Commit()
}

func TestRolloverPreservesActiveUserTaskAcrossSessionExpiry(t *testing.T) {
	db := openTestControlDB(t)
	_, err := db.Exec(`INSERT INTO control_user_tasks(user_task_id,device_id,tenant_id,active_session_id,session_epoch,user_goal_revision,status,goal_tree_json,evidence_json,created_at,updated_at) VALUES('ut-1','dev-1','t-1','ut-1-s1',1,5,'ACTIVE','{"goal":"投递10份","done":4}','[]',1,1)`)
	if err != nil {
		t.Fatalf("insert failed: %v", err)
	}
	res, err := testRolloverTx(db, "ut-1", 5)
	if err != nil {
		t.Fatalf("rollover failed: %v", err)
	}
	if res.SessionEpoch != 2 || res.NextSessionID != "ut-1-s2" || res.UserGoalRevision != 5 {
		t.Fatalf("unexpected rollover result: %+v", res)
	}
}

func TestRolloverRejectsTerminalUserTask(t *testing.T) {
	db := openTestControlDB(t)
	_, _ = db.Exec(`INSERT INTO control_user_tasks(user_task_id,device_id,tenant_id,active_session_id,session_epoch,user_goal_revision,status,goal_tree_json,evidence_json,created_at,updated_at) VALUES('ut-2','dev-1','t-1','ut-2-s1',1,1,'COMPLETED','{}','[]',1,1)`)
	_, err := testRolloverTx(db, "ut-2", 1)
	if err == nil {
		t.Fatalf("expected error for terminal user task")
	}
}
