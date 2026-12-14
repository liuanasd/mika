package main

import (
	"context"
	"testing"
	"time"
)

func TestPlanV2TerminalEvidenceReadDoesNotTreatCorruptionAsVerified(t *testing.T) {
	ctx := context.Background()
	db := openTestControlDB(t)
	check := func(document, want string, failed bool) {
		t.Helper()
		_, err := db.ExecContext(ctx, `INSERT INTO control_user_tasks(user_task_id,device_id,tenant_id,active_session_id,session_epoch,user_goal_revision,status,goal_tree_json,evidence_json,created_at,updated_at)
 VALUES('ut-proof','dev-1','t-1','cp-test',1,1,'ACTIVE',?,'[]',1,1)
 ON CONFLICT(user_task_id) DO UPDATE SET goal_tree_json=excluded.goal_tree_json`, document)
		if err != nil {
			t.Fatal(err)
		}
		got, err := terminalEvidenceVerdict(ctx, db, "ut-proof")
		if got != want || (err != nil) != failed {
			t.Fatalf("expected %q failed=%v, got %q err=%v", want, failed, got, err)
		}
	}
	if out, err := terminalEvidenceVerdict(ctx, db, "old-untracked"); err != nil || out != stateVerified {
		t.Fatalf("old single-effect gate regressed: %q %v", out, err)
	}
	check(`{"subgoals":[{"id":"a","required_count":2,"verified_count":1}]}`, stateFalse, false)
	check(`{"subgoals":[{"id":"a","required_count":2,"verified_count":2}]}`, stateVerified, false)
	check(`{"subgoals":[{"id":"a","verified_count":2},{"id":"a","verified_count":2}]}`, "", true)
	check(`{"subgoals":null}`, "", true)
	check(`{"subgoals":"unreadable"}`, "", true)
	check(`[]`, "", true)
	check(`{"scope_mac":"existing-private-metadata-only"}`, stateVerified, false)
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
	if verdict, err := terminalEvidenceVerdict(ctx, db, "ut-proof"); err == nil || verdict == stateVerified {
		t.Fatalf("database error misreported as completion: %q %v", verdict, err)
	}
}

func TestPlanV2VerifiedNativeReadCannotCompleteWithBrokenStoredEvidence(t *testing.T) {
	ctx := context.Background()
	db := openTestControlDB(t)
	_, err := db.ExecContext(ctx, `INSERT INTO control_user_tasks(user_task_id,device_id,tenant_id,active_session_id,session_epoch,user_goal_revision,status,goal_tree_json,evidence_json,created_at,updated_at)
 VALUES('ut-broken','dev-1','t-1','cp-test',1,1,'ACTIVE','{"subgoals":"corrupted"}','[]',1,1)`)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now()
	c := &controlPlane{now: func() time.Time { return now }, redeemKey: []byte("local terminal proof fixture")}
	n := planV2Node{Ref: "e1", Role: "TextView", Text: "Result independently visible"}
	in := &planV2Input{TaskID: "ut-broken", Package: "org.example.demo", Version: "1", Step: 2,
		Apps:     []planV2App{{Package: "org.example.demo", Version: "1", Signer: digest("fixture")}},
		Controls: []planV2Node{n}, Receipt: &planV2Receipt{ActionID: "action_fixture", Result: "VERIFIED"}}
	run := &planV2Run{Created: now.Unix() - 1, Step: 1, Trace: planV2Trace{TaskID: in.TaskID, State: stateRunning},
		Pending: planV2Pending{ID: "action_fixture", Action: "finish", IssuedAt: now.UnixMilli(), Proof: c.planV2Proof(in, n)}}
	if !c.confirmPlanV2(in, run.Pending) {
		t.Fatal("expected valid independent native match in this negative fixture")
	}
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()
	err = c.receivePlanV2(ctx, tx, in, run)
	if err == nil || run.Trace.Confirmed || run.Trace.State != stateRunning || run.Pending.ID == "" {
		t.Fatalf("invalid stored proof prematurely consumed a real verified receipt: state=%q confirmed=%v still_pending=%v err=%v", run.Trace.State, run.Trace.Confirmed, run.Pending.ID != "", err)
	}
}
