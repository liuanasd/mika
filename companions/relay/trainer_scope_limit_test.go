package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

// Real production selector, receipt handler, SQLite lifecycle and scoped
// fallback; this test fixture is not a physical handset result.
func TestV33ScopedStrategyCapReceiptAndRollback(t *testing.T) {
	ctx := context.Background()
	f := newPortableFixture(t)
	f.c.redeemKey = []byte("test-only-stable-authority-key")
	f.exec(`ALTER TABLE control_plan_v2 ADD pending_json TEXT DEFAULT '{}';
ALTER TABLE control_plan_v2 ADD step_no INTEGER DEFAULT 0; ALTER TABLE control_plan_v2 ADD step_no_v2 INTEGER;
CREATE TABLE control_tasks(id TEXT PRIMARY KEY, tenant_id TEXT, device_id TEXT,status TEXT,terminal_source TEXT,terminal_at INTEGER);
CREATE TABLE control_feedback(task_id TEXT PRIMARY KEY,status TEXT,package_name TEXT,target_app_version TEXT,error_code TEXT,report TEXT,stored_at INTEGER,worker_status TEXT);
CREATE TABLE control_steps(task_id TEXT,step_id TEXT,PRIMARY KEY(task_id,step_id));` + planV2SessionSchema)
	source := "task_" + strings.Repeat("1", 32)
	runID := "task_" + strings.Repeat("2", 32)
	app, ver, rom, signer := "org.example.reader", "123", "OriginOS", digest("test-app")
	goal := "search"
	key := "ge_" + f.c.planV2MAC("intent", "tenant", normalizeAlias(goal))[:24]
	requiredAction := "act_" + strings.Repeat("a", 32)
	m := trainerContext{ROM: rom, AndroidAPI: 36, Scope: "third_party"}
	trace := func(id string) planV2Trace {
		return planV2Trace{TaskID: id, TaskKey: key, TenantID: "tenant", DeviceID: "device", EntryPackage: app, EntryVersion: ver, EntrySigningDigest: signer,
			AppPackage: app, AppVersion: ver, SigningDigest: signer, Revision: 1, Durable: true, StepLimit: planV2SessionSteps, State: stateRunning, LearningEpoch: 1, LearningAllowed: true, ReuseAllowed: true}
	}
	grant := func(t planV2Trace) {
		for _, p := range []string{"distill", "private_reuse"} {
			f.exec(`INSERT INTO control_plan_learning_live VALUES(?,?,?,?,?,?,?,1)`, t.TaskID, p, t.TenantID, t.DeviceID, t.EntrySigningDigest, t.EntryPackage, t.EntryVersion)
		}
	}
	witness := trace(source)
	grant(witness)
	witness.State, witness.Confirmed, witness.TrainerContext = stateVerified, true, &m
	witness.Steps = []planV2TraceStep{{Number: 1, ActionType: "finish", Result: "VERIFIED", EvidenceID: requiredAction}}
	f.exec(`INSERT INTO control_devices VALUES('device','tenant',0)`)
	f.exec(`INSERT INTO control_tasks VALUES(?,'tenant','device','VERIFIED_DONE','device_terminal_feedback',1)`, source)
	b, _ := json.Marshal(witness)
	f.exec(`INSERT INTO control_plan_v2(task_id,state,invalidated,trace_json) VALUES(?,?,0,?)`, source, stateVerified, string(b))
	f.exec(`INSERT INTO control_feedback VALUES(?,'VERIFIED_DONE',?,?,'','{"confirmed":true}',1,'v2_recorded')`, source, app, ver)
	f.exec(`INSERT INTO control_plan_v2_checkpoint VALUES(?,'checkpoint_fixture',1,1,'',1,0,'{}')`, source)
	f.exec(`INSERT INTO control_plan_v2_ledger VALUES(?,1,1,?,'{"Result":"VERIFIED"}')`, source, requiredAction)
	// Precondition: an existing stable uncapped version. No real candidate
	// is promoted in this isolated test.
	f.card("qa_strategy", "strategies", "third_party", rom, 36, ver, 1, "active")
	f.card("qa_knowledge", "knowledge", "third_party", rom, 36, ver, 1, "active")
	n := 1
	a := trainerAsset{ID: "qa_strategy", Version: 2, Package: app, AppVersion: ver, Scope: "third_party", ROM: rom, AndroidAPI: 36, Hint: "verify_detail", Intent: "search", Route: "adaptive", MaxSteps: &n, ScopeTask: source}
	mutate := func(kind string, a trainerAsset, want int) {
		t.Helper()
		b, _ := json.Marshal(a)
		if v, s := f.c.trainerMutation(ctx, kind, b); s != want {
			t.Fatalf("publish %s got %d %#v want %d", kind, s, v, want)
		}
	}
	ifDenied := a
	ifDenied.ScopeTask = runID
	mutate("strategies", ifDenied, 409)
	ifDenied = a
	ifDenied.ScopeTask = ""
	mutate("strategies", ifDenied, 400)
	ifDenied = a
	ifDenied.Scope = "system"
	mutate("strategies", ifDenied, 400)
	ifDenied = a
	ifDenied.ID = "unrelated_card"
	ifDenied.Version = 1
	mutate("strategies", ifDenied, 409)
	mutate("knowledge", a, 400)
	body, _ := json.Marshal(a)
	w := httptest.NewRecorder()
	f.c.serveTrainer(w, httptest.NewRequest("POST", "/api/v1/trainer/strategies", strings.NewReader(string(body))))
	if w.Code != 401 {
		t.Fatalf("uncredentialed mutation reached trainer: %d", w.Code)
	}
	n = 0
	mutate("strategies", a, 400)
	n = 31
	mutate("strategies", a, 400)
	n = 1
	mutate("strategies", a, 201)
	mutate("strategies", a, 200)
	n = 2
	mutate("strategies", a, 409)
	n = 1
	system := false
	in := planV2Input{TaskID: runID, Step: 1, GoalRevision: 1, ROMFamily: rom, AndroidAPI: 36, Goal: goal, Package: app, Version: ver, Apps: []planV2App{{Package: app, Version: ver, Signer: signer, System: &system}}}
	run := planV2Run{Step: 1, Created: time.Now().Unix(), Trace: trace(runID), Session: &planV2Session{ExpiresAt: time.Now().Add(time.Hour).Unix()}}
	grant(run.Trace)
	testRecall := func(run *planV2Run, in *planV2Input, version, limit int) string {
		t.Helper()
		run.Trace.TrainerHits = nil
		run.Trace.TrainerContext = nil
		hint := f.c.trainerRecall(ctx, in, run)
		run.Hint = hint
		if hint == "" || len(run.Trace.TrainerHits) != 2 || run.Trace.TrainerHits[1].ID != a.ID || run.Trace.TrainerHits[1].Version != version ||
			run.Trace.TrainerHits[1].MaxSteps != limit || run.Trace.StepLimit != 2048 || (limit == 0 && run.Trace.trainerPlanningLimit(hint) != 2048) || (limit != 0 && run.Trace.trainerPlanningLimit(hint) != limit) {
			t.Fatalf("unexpected selection/limit: %+v", run.Trace.TrainerHits)
		}
		return hint
	}
	// Even a *newer active* private version must not hide public v1 from
	// other actors. Restore the original canary fixture before exercising
	// the actual capped terminal receipt below.
	f.exec("UPDATE control_trainer_assets SET status='active' WHERE asset_id='qa_strategy' AND version=2")
	for _, changed := range []string{"goal", "tenant", "device", "signer", "rom", "api"} {
		d := run
		o := in
		o.Apps = append([]planV2App(nil), in.Apps...)
		switch changed {
		case "goal":
			d.Trace.TaskKey = "ge_" + strings.Repeat("b", 24)
		case "tenant":
			d.Trace.TenantID = "other"
		case "device":
			d.Trace.DeviceID = "other"
		case "signer":
			d.Trace.EntrySigningDigest = digest("other")
			o.Apps[0].Signer = d.Trace.EntrySigningDigest
		case "rom":
			o.ROMFamily = "HyperOS"
		case "api":
			o.AndroidAPI = 33
		}
		grant(d.Trace)
		testRecall(&d, &o, 1, 0)
	}
	f.exec("UPDATE control_trainer_assets SET status='canary' WHERE asset_id='qa_strategy' AND version=2")
	hint := testRecall(&run, &in, 2, 1)
	run.Pending = planV2Pending{ID: requiredAction, Action: "open_app", OpenPackage: app, IssuedAt: time.Now().UnixMilli(), Checked: true}
	run.Pending.AdviceMAC = f.c.planV2AdviceMAC(&run, hint)
	in.Step = 2
	in.Receipt = &planV2Receipt{ActionID: requiredAction, Result: "APPLIED"}
	f.exec(`INSERT INTO control_tasks VALUES(?,'tenant','device','RUNNING',NULL,NULL)`, runID)
	b, _ = json.Marshal(run.Trace)
	f.exec(`INSERT INTO control_plan_v2(task_id,state,invalidated,trace_json) VALUES(?,'RUNNING',0,?)`, runID, string(b))
	tx, e := f.c.store.db.BeginTx(ctx, nil)
	if e != nil {
		t.Fatal(e)
	}
	defer tx.Rollback()
	run.Pending.Checked = false
	if f.c.trainerCapReached(ctx, tx, &in, &run) != "" {
		t.Fatal("unpreflighted native launch counted")
	}
	run.Pending.Checked = true
	if e = f.c.receivePlanV2(ctx, tx, &in, &run); e != nil {
		t.Fatal(e)
	}
	if e = tx.Commit(); e != nil {
		t.Fatal(e)
	}
	if run.Trace.State != stateFailed || run.Trace.FailureCode != "STEP_LIMIT" || run.Trace.TrainerLimitStop != a.ID || run.Trace.Confirmed || len(run.Trace.Steps) != 1 || run.Trace.Steps[0].Result != "APPLIED" {
		t.Fatalf("not authentic capped failure: %+v", run.Trace)
	}
	f.tx(func(tx *sql.Tx) {
		var event, status string
		var confidence int
		if e := tx.QueryRow(`SELECT t.operation,a.status,a.confidence FROM control_trainer_events t JOIN control_trainer_assets a USING(asset_id,version) WHERE t.asset_id=? AND t.version=2 ORDER BY t.id DESC LIMIT 1`, a.ID).Scan(&event, &status, &confidence); e != nil || event != "publish" || status != "canary" || confidence != 60 {
			t.Fatalf("a budget diagnostic incorrectly changed the trial: %s %s %d %v", event, status, confidence, e)
		}
		if e := tx.QueryRow(`SELECT confidence FROM control_trainer_assets WHERE asset_id='qa_knowledge'`).Scan(&confidence); e != nil || confidence != 60 {
			t.Fatalf("co-selected knowledge paid strategy failure: %d %v", confidence, e)
		}
		if e := tx.QueryRow(`SELECT status FROM control_feedback WHERE task_id=? AND error_code='STEP_LIMIT'`, runID).Scan(&status); e != nil || status != stateFailed {
			t.Fatal("terminal feedback not persisted", e, status)
		}
	})
	next := planV2Run{Step: 1, Trace: trace("task_" + strings.Repeat("3", 32))}
	grant(next.Trace)
	in.TaskID = next.Trace.TaskID
	in.Step = 1
	in.Receipt = nil
	testRecall(&next, &in, 2, 1)
	// The operator may still explicitly retire a diagnostic-only trial.
	// This is distinct from automatic device-evidence rollback.
	if _, status := f.c.trainerMutation(ctx, "evaluations", []byte(`{"asset_id":"qa_strategy","version":2,"operation":"stale"}`)); status != 200 {
		t.Fatal("explicit retirement failed", status)
	}
	testRecall(&next, &in, 1, 0)
}
