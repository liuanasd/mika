package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"
)

const learningDay = 86400 * 20000

// Exercise the production selector, navigation admission, device feedback,
// append-only ledger and scoring transaction. Isolated SQLite, no handset,
// remote service, provider, credential or production row is involved.
func newLearningFixture(t *testing.T) portableFixture {
	f := newPortableFixture(t)
	f.c.redeemKey = []byte("test-only-private-admission-key")
	f.c.now = func() time.Time { return time.Unix(learningDay+86399, 0) }
	f.exec(`ALTER TABLE control_plan_v2 ADD pending_json TEXT DEFAULT '{}';
 ALTER TABLE control_plan_v2 ADD step_no INTEGER DEFAULT 0; ALTER TABLE control_plan_v2 ADD step_no_v2 INTEGER;
 CREATE TABLE control_tasks(id TEXT PRIMARY KEY, tenant_id TEXT, device_id TEXT,status TEXT,terminal_source TEXT,terminal_at INTEGER);
 CREATE TABLE control_feedback(task_id TEXT PRIMARY KEY,status TEXT,package_name TEXT,target_app_version TEXT,error_code TEXT,report TEXT,stored_at INTEGER,worker_status TEXT);
 CREATE TABLE control_user_tasks(user_task_id TEXT PRIMARY KEY,goal_tree_json TEXT);
 CREATE TABLE control_steps(task_id TEXT,step_id TEXT,PRIMARY KEY(task_id,step_id));
 INSERT INTO control_devices VALUES('device','tenant',0);` + planV2SessionSchema)
	return f
}

func (f portableFixture) learningRun(n int, mode string) planV2Trace {
	t, ctx, c := f.t, context.Background(), f.c
	t.Helper()
	const pkg = "org.example.reader"
	id := fmt.Sprintf("task_%032x", n)
	signer := digest("fixture-app")
	system := false
	in := planV2Input{TaskID: id, Step: 1, GoalRevision: 1, ROMFamily: "OriginOS", AndroidAPI: 36, Goal: "search", Package: pkg, Version: "123",
		Apps: []planV2App{{Package: pkg, Version: "123", Signer: signer, System: &system}}, Capabilities: []string{"open_app", "tap", "back", "finish", "fail"},
		Burst: &burstObservation{Page: digest("home"), ExactText: true}}
	tr := planV2Trace{TaskID: id, TaskKey: "ge_" + c.planV2MAC("intent", "tenant", normalizeAlias(in.Goal))[:24], TenantID: "tenant", DeviceID: "device",
		EntryPackage: pkg, EntryVersion: "123", EntrySigningDigest: signer, AppPackage: pkg, AppVersion: "123", SigningDigest: signer,
		Revision: 1, Durable: true, StepLimit: planV2SessionSteps, State: stateRunning, LearningEpoch: 1, LearningAllowed: true, ReuseAllowed: true}
	run := planV2Run{Step: 1, Created: c.now().Unix(), Trace: tr, Session: &planV2Session{ExpiresAt: c.now().Unix() + 3600}}
	// Session exhaustion now rolls over. Only the original V2 protocol
	// without a durable checkpoint has a terminal, unscoped STEP_LIMIT.
	if mode == "step_limit" {
		in.GoalRevision, in.Burst = 0, nil
		run.Trace.Durable, run.Session = false, nil
		run.Trace.StepLimit = 2
	}
	if strings.HasPrefix(mode, "anonymous") {
		run.Trace.LearningAllowed, run.Trace.ReuseAllowed, run.Trace.LearningEpoch = false, false, 0
		run.Trace.ExperienceV1, run.Trace.ExperienceOn = true, true
	} else {
		for _, p := range []string{"distill", "private_reuse"} {
			f.exec("INSERT INTO control_plan_learning_live VALUES(?,?,?,?,?,?,?,1)", id, p, tr.TenantID, tr.DeviceID, signer, pkg, "123")
		}
	}
	if strings.HasPrefix(mode, "cap") {
		limit := 1
		if mode == "cap_interruptions" {
			limit = 6
		}
		f.exec("INSERT INTO control_trainer_strategy_limits VALUES('trial',2,?,?)", c.trainerScopeBinding(&tr, in.ROMFamily, in.AndroidAPI), limit)
	}
	run.Hint = c.trainerRecallWithin(ctx, &in, &run, 2*time.Second)
	if run.Hint == "" || run.Trace.TrainerContext == nil {
		t.Fatal("real trial was not selected")
	}
	spec := modelRequest{Model: "main", routes: &planV2Routes{primary: planV2Capabilities{name: "main", window: 16384, output: 1024}}}
	if err := planV2BuildContext(&spec, &in, &run); err != nil {
		t.Fatal(err)
	}
	body, err := json.Marshal(spec.Messages)
	if err != nil || run.Hint == "" || strings.Contains(string(body), tr.TaskKey) {
		t.Fatal("invalid local-only advice boundary", err)
	}
	for _, h := range run.Trace.TrainerHits {
		if strings.Contains(string(body), trainerHints[h.Hint]) || strings.Contains(string(body), h.ID+`"`) {
			t.Fatal("private asset in provider projection")
		}
	}
	f.exec("INSERT INTO control_tasks VALUES(?,'tenant','device','RUNNING',NULL,NULL)", id)
	f.exec(`INSERT INTO control_user_tasks VALUES(?,'{"subgoals":[]}')`, id)
	f.exec("INSERT INTO control_plan_v2(task_id,state,invalidated,trace_json) VALUES(?,'RUNNING',0,'{}')", id)
	f.tx(func(tx *sql.Tx) {
		must := func(err error) {
			t.Helper()
			if err != nil {
				t.Fatal(err)
			}
		}
		mutate := func(q string, args ...any) { _, err := tx.Exec(q, args...); must(err) }
		issue := func(action string) {
			t.Helper()
			run.Step = in.Step
			c.markPlanV2Progress(&in, &run.Trace)
			run.Pending = planV2Pending{ID: fmt.Sprintf("act_%032x", n*10+in.Step), Action: action, IssuedAt: c.now().UnixMilli(), Checked: action != "finish" && action != "fail"}
			p := &run.Pending
			if action == "open_app" {
				p.OpenPackage = pkg
			}
			if action == "finish" {
				p.Proof = c.planV2Proof(&in, in.Controls[0])
			}
			p.AdviceMAC = c.planV2AdviceMAC(&run, run.Hint)
			out := planV2Action{Type: action, Ref: "e1", Package: pkg}
			if action == "fail" {
				out.Reason = "NO_SAFE_PATH"
			}
			if strings.HasPrefix(mode, "burst") && in.Step != 2 {
				if run.Trace.Metrics == nil {
					run.Trace.Metrics = &planV2Metrics{Version: 1}
				}
				meter := context.WithValue(ctx, planV2MeterKey{}, run.Trace.Metrics)
				recordPlanV2Call(meter, time.Millisecond, planV2Call{Step: in.Step, Status: 200})
			}
			c.issueBurst(ctx, tx, &in, &run, &planV2Output{planV2Action: out})
		}
		receive := func(result, reason string) {
			t.Helper()
			in.Step++
			in.Receipt = &planV2Receipt{ActionID: run.Pending.ID, Result: result, Reason: reason}
			if !run.matchesReceipt(&in) {
				t.Fatalf("invalid receipt at step %d", run.Step)
			}
			must(c.receivePlanV2(ctx, tx, &in, &run))
		}
		issue("open_app")
		if mode == "cap_edit" {
			issue("input_text")
		}
		if strings.HasPrefix(mode, "route") || mode == "joint" {
			run.ordinaryRoutes = &planV2Routes{primary: planV2Capabilities{name: "main"}, backup: planV2Capabilities{name: "standby"}}
			round := 0
			if mode == "route_retry" {
				round = 1
			}
			if mode == "route_fallback" {
				run.ordinaryRoutes = nil
			}
			run.noteTrainerRoute(modelRequest{Model: "standby"}, round, mode == "route_vision")
			if mode == "route_mismatch" {
				run.Pending.ID = "act_" + strings.Repeat("d", 32)
			}
			if mode == "route_unchecked" {
				run.Pending.AdviceMAC = ""
			}
		}
		if in.Burst != nil {
			in.Burst.Page = digest("entry")
			in.Burst.NavigationText = []string{"e1"}
		}
		in.Controls = []planV2Node{{Ref: "e1", Text: "Reader list", Role: "TextView", Resource: pkg + ":id/title", Clickable: true}}
		receive("APPLIED", "")
		if mode == "cap_interruptions" {
			// A normal five-step navigation plus two legitimate, exogenous
			// dismissals. The sixth step is an applied navigation, not a
			// rejected, protected, unissued or failed action.
			run.Offered = &in
			for _, label := range []string{"Reader list", "Close announcement", "Dismiss invitation", "Details"} {
				in.Controls[0].Text = label
				if code := c.checkPlanV2Action(&in, &run, planV2Action{Type: "tap", Ref: "e1"}); code != "" {
					t.Fatal("not a live clickable target", code)
				}
				issue("tap")
				in.Burst.Page = digest(label)
				receive("APPLIED", "")
				if run.Trace.State != stateRunning {
					t.Fatal("limit triggered early")
				}
			}
			issue("back")
			receive("APPLIED", "")
		}
		if strings.HasPrefix(mode, "cap") {
			if run.Trace.TrainerLimitStop != "trial" || run.Trace.FailureCode != "STEP_LIMIT" {
				t.Fatal("did not hit scoped cap")
			}
			must(tx.Commit())
			return
		}
		if mode != "selection" && mode != "step_limit" && !strings.HasPrefix(mode, "route") {
			issue("tap")
			if run.Trace.BurstSample == nil || !run.Trace.BurstSample.ExactText {
				t.Fatal("navigation sample was not admitted")
			}
			if mode != "unchanged" && (!strings.HasPrefix(mode, "burst") || mode == "burst_success") {
				in.Burst.Page = digest("detail")
			}
			if strings.HasPrefix(mode, "burst") {
				if !c.liveBurst(ctx, tx, &run.Trace) {
					t.Fatal("five eligible independent samples did not arm the real burst gate")
				}
				if mode == "burst_failure" || mode == "burst_unissued" || mode == "burst_other_stop" {
					// The device reports this exact navigation as ineffective.
					// Running out of a durable session is not a terminal failure.
					reason := "NO_EFFECT"
					if mode == "burst_unissued" {
						reason = "NOT_ISSUED"
					}
					receive("NO_CHANGE", reason)
					if run.Trace.State != stateRunning || !run.Trace.BurstBroken {
						t.Fatal("ineffective burst must first return control to the planner")
					}
					issue("fail")
					reason = "NO_PATH"
					if mode == "burst_other_stop" {
						reason = "APP_UNAVAILABLE"
					}
					receive("FAILED", reason)
					if !run.Trace.BurstBroken || run.Trace.State != stateFailed || run.Trace.FailureCode != "FAILED" {
						t.Fatal("exact burst failure not recognized")
					}
					must(tx.Commit())
					return
				}
			}
			if mode == "not_issued" {
				receive("NO_CHANGE", "NOT_ISSUED")
			} else {
				receive("APPLIED", "")
			}
		}
		switch mode {
		case "anonymous_epoch":
			mutate("INSERT INTO control_device_experience VALUES('device','tenant',1,2)")
		case "anonymous_off":
			mutate("INSERT INTO control_device_experience VALUES('device','tenant',0,1)")
		case "anonymous_witness":
			mutate("UPDATE control_knowledge_head SET frozen=1")
		case "anonymous_revoked":
			mutate("UPDATE control_devices SET revoked=1")
		case "revoke":
			mutate("DELETE FROM control_plan_learning_live WHERE task_id=? AND purpose='private_reuse'", id)
		case "consent":
			mutate("UPDATE control_plan_learning_live SET learning_epoch=2 WHERE task_id=?", id)
		case "version":
			mutate("UPDATE control_trainer_assets SET status='superseded'")
		case "actor":
			run.Trace.TrainerHits[0].Device = "other"
		case "signer":
			run.Trace.TrainerHits[0].Signer = digest("different")
		case "revision":
			run.Trace.Revision = 2
		case "ledger":
			mutate("UPDATE control_plan_v2_ledger SET receipt_json='{}' WHERE task_id=? AND step_no=1", id)
		case "missing_key":
			c.redeemKey = nil
		case "stale":
			mutate("UPDATE control_plan_v2_ledger SET goal_revision_id=2 WHERE task_id=?", id)
		case "guard":
			run.Trace.Guarded = true
		case "step_limit":
			issue("back")
			receive("APPLIED", "")
			if run.Trace.FailureCode != "STEP_LIMIT" {
				t.Fatal("missing uncapped limit")
			}
			must(tx.Commit())
			return
		}
		issue("finish")
		if mode == "unverified" {
			run.Pending.Proof = digest("not proven")
		}
		receive("VERIFIED", "")
		if mode == "unverified" || mode == "guard" {
			if run.Trace.FailureCode != "UNVERIFIED" {
				t.Fatal("missing unverified terminal")
			}
		} else if run.Trace.State != stateVerified {
			t.Fatal("native readback not verified", run.Trace.State, run.Trace.FailureCode)
		}
		must(tx.Commit())
	})
	return run.Trace
}

func (f portableFixture) replayLearning(tr planV2Trace) {
	f.tx(func(tx *sql.Tx) {
		if err := f.c.trainerRecord(context.Background(), tx, &tr, "device_terminal_feedback"); err != nil {
			f.t.Fatal(err)
		}
		if err := tx.Commit(); err != nil {
			f.t.Fatal(err)
		}
	})
}
func (f portableFixture) countLearning(q string, want int) {
	f.t.Helper()
	var got int
	if err := f.c.store.db.QueryRow("SELECT count(*) FROM " + q).Scan(&got); err != nil || got != want {
		f.t.Fatalf("%s: got %d want %d, %v", q, got, want, err)
	}
}

func (f portableFixture) checkLearningDay(start int64, verified, regressions, plus, minus int) {
	f.t.Helper()
	var key, raw string
	var end int64
	if err := f.c.store.db.QueryRow(`SELECT job_id,window_to_ts,stats_json FROM control_learning_jobs WHERE
 window_from_ts=? AND status='COLLECTING' AND completed_at=0`, start).Scan(&key, &end, &raw); err != nil {
		f.t.Fatal(err)
	}
	var m map[string]int
	if !validDigest(key) || end != start+86400 || json.Unmarshal([]byte(raw), &m) != nil || len(m) != 4 ||
		m["verified"] != verified || m["regressions"] != regressions || m["reinforced_assets"] != plus || m["penalized_assets"] != minus {
		f.t.Fatalf("unexpected private day window: %d %s", end, raw)
	}
	for _, k := range []string{"verified", "regressions", "reinforced_assets", "penalized_assets"} {
		if _, ok := m[k]; !ok {
			f.t.Fatal("non-closed aggregate", raw)
		}
	}
}

func TestC10CountOncePerUTCDayAndProvenUse(t *testing.T) {
	f := newLearningFixture(t)
	f.card("navigation", "knowledge", "third_party", "OriginOS", 36, "123", 1, "canary")
	f.card("selected_route", "strategies", "third_party", "OriginOS", 36, "123", 1, "canary")
	f.exec(`UPDATE control_trainer_assets SET route='backup' WHERE kind='strategies'`)
	tr := f.learningRun(1, "joint")
	f.replayLearning(tr)
	f.checkLearningDay(learningDay, 1, 0, 2, 0)
	f.countLearning("control_trainer_assets WHERE confidence=65 AND status='canary'", 2)
	f.learningRun(2, "joint")
	f.checkLearningDay(learningDay, 2, 0, 4, 0)
	f.countLearning("control_trainer_assets WHERE confidence=70 AND status='active'", 2)
	f.c.now = func() time.Time { return time.Unix(learningDay+86400, 0) }
	f.learningRun(3, "verified")
	f.checkLearningDay(learningDay+86400, 1, 0, 1, 0)
	f.countLearning("control_learning_jobs", 2)
	f.countLearning("control_trainer_events", 5)
	f.countLearning("control_trainer_assets WHERE kind='strategies' AND confidence=70", 1)
}

func TestC10VerifiedActionNotAdvicePresenceOrGatewayFailover(t *testing.T) {
	for _, mode := range []string{"selection", "route_retry", "route_fallback", "route_vision", "route", "route_unchecked", "route_mismatch", "route_inactive"} {
		t.Run(mode, func(t *testing.T) {
			f := newLearningFixture(t)
			f.card("selected_route", "strategies", "third_party", "OriginOS", 36, "123", 1, "canary")
			if mode != "route_inactive" {
				f.exec("UPDATE control_trainer_assets SET route='backup'")
			}
			tr := f.learningRun(1, mode)
			if mode == "route" {
				f.checkLearningDay(learningDay, 1, 0, 1, 0)
				f.countLearning("control_trainer_assets WHERE confidence=65", 1)
			} else {
				if mode == "selection" && !tr.TrainerContext.Advised {
					t.Fatal("selection did not reach the legacy advised predicate")
				}
				f.countLearning("control_trainer_assets WHERE confidence=60", 1)
				f.countLearning("control_learning_jobs", 0)
				f.countLearning("control_trainer_runs WHERE hit=1", 0)
			}
		})
	}
}
func TestC10BudgetExhaustionIsDiagnosticOnly(t *testing.T) {
	for _, mode := range []string{"cap", "cap_edit", "cap_interruptions"} {
		t.Run(mode, func(t *testing.T) {
			f := newLearningFixture(t)
			f.card("navigation", "knowledge", "third_party", "OriginOS", 36, "123", 1, "canary")
			f.card("trial", "strategies", "third_party", "OriginOS", 36, "123", 1, "active")
			f.card("trial", "strategies", "third_party", "OriginOS", 36, "123", 2, "canary")
			tr := f.learningRun(1, mode)
			f.replayLearning(tr)
			if mode == "cap_interruptions" {
				f.countLearning("control_plan_v2_ledger WHERE json_extract(receipt_json,'$.Result')='APPLIED'", 6)
				f.countLearning("control_plan_v2_ledger WHERE json_extract(receipt_json,'$.ActionType')='tap'", 4)
			}
			f.countLearning("control_plan_v2 WHERE state='FAILED' AND json_extract(trace_json,'$.TrainerLimitStop')='trial'", 1)
			f.countLearning("control_feedback WHERE error_code='STEP_LIMIT' AND worker_status='v2_recorded'", 1)
			f.countLearning("control_trainer_assets WHERE version=1 AND confidence=60", 2)
			f.countLearning("control_trainer_assets WHERE version=2 AND confidence=60 AND status='canary'", 1)
			f.countLearning("control_trainer_events", 0)
			f.countLearning("control_learning_jobs", 0)
			f.countLearning("control_trainer_runs WHERE hit=1 OR regression=1", 0)
		})
	}
}

func TestC10OnlyAttributableRegressionRollsBack(t *testing.T) {
	for _, mode := range []string{"burst_failure", "burst_unissued", "burst_other_stop"} {
		t.Run(mode, func(t *testing.T) {
			f := newLearningFixture(t)
			f.card("navigation", "knowledge", "third_party", "OriginOS", 36, "123", 1, "active")
			f.card("co_selected", "strategies", "third_party", "OriginOS", 36, "123", 1, "canary")
			mutate := func(kind, body string, want int) {
				t.Helper()
				if _, status := f.c.trainerMutation(context.Background(), kind, []byte(body)); status != want {
					t.Fatal("fixture mutation", status)
				}
			}
			// Publish a compatible successor, then take it through the
			// normal two-receipt promotion and five independent live edges.
			mutate("knowledge", `{"asset_id":"navigation","version":2,"package_name":"org.example.reader","rom_family":"OriginOS","android_api":36,"app_version":"123","scope":"third_party","intent":"search","hint":"row_title"}`, 201)
			for n := 1; n <= 5; n++ {
				f.learningRun(n, "verified")
			}
			f.countLearning("control_trainer_assets WHERE version=2 AND status='active' AND confidence=85", 1)
			// Establish the allowed 60-point starting score *before* the
			// failed trial through the bounded operator evaluation protocol.
			for _, delta := range []int{-20, -5} {
				mutate("evaluations", fmt.Sprintf(`{"asset_id":"navigation","version":2,"operation":"adjust","delta":%d}`, delta), 200)
			}
			f.countLearning("control_trainer_assets WHERE version=2 AND status='active' AND confidence=60", 1)
			tr := f.learningRun(6, mode)
			f.replayLearning(tr)
			f.countLearning("control_feedback WHERE status='FAILED' AND worker_status='v2_recorded'", 1)
			f.countLearning("control_trainer_assets WHERE version=1 AND confidence=60", 2)
			if mode == "burst_failure" {
				f.checkLearningDay(learningDay, 5, 1, 5, 1)
				f.countLearning("control_trainer_runs WHERE regression=1 AND asset_id='navigation' AND version=2", 1)
				f.countLearning("control_trainer_assets WHERE version=2 AND confidence=35 AND status='degraded'", 1)
				f.countLearning("control_trainer_events WHERE operation='rollback' AND asset_id='navigation' AND version=2", 1)
				next := f.learningRun(7, "selection")
				if len(next.TrainerHits) != 2 || next.TrainerHits[0].Version != 1 || next.TrainerHits[0].ID != "navigation" ||
					next.TrainerHits[0].Status != "active" || next.TrainerHits[1].ID != "co_selected" {
					t.Fatal("compatible fallback or unrelated strategy lost")
				}
			} else {
				f.checkLearningDay(learningDay, 5, 0, 5, 0)
				f.countLearning("control_trainer_assets WHERE version=2 AND status='active' AND confidence=60", 1)
				f.countLearning("control_trainer_events WHERE operation='rollback' OR operation='regression'", 0)
				f.countLearning("control_trainer_runs WHERE regression=1", 0)
			}
		})
	}
}

func TestC10NoLearningFromUnprovenOrWithdrawnEvidence(t *testing.T) {
	for _, mode := range []string{"not_issued", "unchanged", "revoke", "consent", "version", "actor", "signer", "revision", "ledger", "missing_key", "stale", "guard", "step_limit", "unverified", "job_failure"} {
		t.Run(mode, func(t *testing.T) {
			f := newLearningFixture(t)
			f.card("navigation", "knowledge", "third_party", "OriginOS", 36, "123", 1, "canary")
			if mode == "job_failure" {
				f.exec(`CREATE TRIGGER fail_aggregate BEFORE INSERT ON control_learning_jobs BEGIN SELECT RAISE(ABORT,'failed'); END`)
			}
			f.learningRun(1, mode)
			f.countLearning("control_feedback WHERE worker_status='v2_recorded'", 1)
			f.countLearning("control_trainer_assets WHERE confidence=60", 1)
			f.countLearning("control_trainer_events", 0)
			f.countLearning("control_learning_jobs", 0)
			if mode == "job_failure" {
				f.countLearning("control_tasks WHERE status='VERIFIED_DONE'", 1)
				f.countLearning("control_plan_v2_ledger", 3)
				f.countLearning("control_trainer_runs", 0)
			}
		})
	}
}

func TestC10FiveProvenEdgesThenLiveBurstAndRegression(t *testing.T) {
	f := newLearningFixture(t)
	f.card("navigation", "knowledge", "third_party", "OriginOS", 36, "123", 1, "canary")
	for n := 1; n <= 5; n++ {
		if tr := f.learningRun(n, "verified"); tr.BurstExecuted {
			t.Fatal("too early")
		}
	}
	if tr := f.learningRun(6, "burst_success"); !tr.BurstExecuted || tr.BurstBroken {
		t.Fatal("missing proven burst")
	}
	tr := f.learningRun(7, "burst_failure")
	f.replayLearning(tr)
	f.checkLearningDay(learningDay, 6, 1, 6, 1)
	f.countLearning("control_trainer_runs WHERE burst_broken=1 AND regression=1 AND kind='knowledge'", 1)
	f.countLearning("control_trainer_events WHERE operation='regression' AND confidence=65", 1)
}
func TestC10AnonymousConsentFence(t *testing.T) {
	if runtime.GOOS != "linux" {
		t.Skip("operator witness only runs on Linux")
	}
	old := knowledgeHeadPath
	t.Cleanup(func() { knowledgeHeadPath = old })
	dir := filepath.Join(t.TempDir(), "test-witness")
	if err := os.Mkdir(dir, 0700); err != nil {
		t.Fatal(err)
	}
	knowledgeHeadPath = filepath.Join(dir, "knowledge.head")
	marker := digest("isolated-witness")
	if err := os.WriteFile(knowledgeHeadPath, []byte(knowledgeHeadLine(1, marker)), 0600); err != nil {
		t.Fatal(err)
	}
	for _, mode := range []string{"anonymous", "anonymous_off", "anonymous_epoch", "anonymous_witness", "anonymous_revoked"} {
		t.Run(mode, func(t *testing.T) {
			f := newLearningFixture(t)
			f.exec("INSERT INTO control_knowledge_head VALUES(1,0,1,?)", marker)
			f.card("navigation", "knowledge", "third_party", "OriginOS", 36, "123", 1, "canary")
			f.learningRun(1, mode)
			if mode == "anonymous" {
				f.checkLearningDay(learningDay, 1, 0, 1, 0)
			} else {
				f.countLearning("control_trainer_runs", 0)
				f.countLearning("control_trainer_events", 0)
				f.countLearning("control_learning_jobs", 0)
			}
		})
	}
}

func TestC10PreUpgradeSelectedOnlyHitCannotPromote(t *testing.T) {
	f := newLearningFixture(t)
	f.card("navigation", "knowledge", "third_party", "OriginOS", 36, "123", 1, "canary")
	tr := f.learningRun(1, "selection")
	// Model a database left by the old AdviceMAC-only implementation.
	f.exec("UPDATE control_trainer_runs SET hit=1,asset_id='navigation',version=1 WHERE task_id=? AND kind='knowledge'", tr.TaskID)
	f.learningRun(2, "verified")
	f.countLearning("control_trainer_assets WHERE confidence=65 AND status='canary'", 1)
	f.learningRun(3, "verified")
	f.countLearning("control_trainer_assets WHERE confidence=70 AND status='active'", 1)
	f.checkLearningDay(learningDay, 2, 0, 2, 0)
}

// A busy database must not make the live entry point wait for the caller's
// longer deadline. The fixture owns SQLite's only available connection.
func TestC10LiveSelectorRetainsIndependentDeadline(t *testing.T) {
	f := newLearningFixture(t)
	system := false
	in := planV2Input{Goal: "search", Step: 1, ROMFamily: "OriginOS", AndroidAPI: 36, Apps: []planV2App{{Package: "org.example.reader", Version: "123", Signer: digest("test"), System: &system}}}
	run := planV2Run{Step: 1, Trace: planV2Trace{EntryPackage: "org.example.reader", EntryVersion: "123", EntrySigningDigest: digest("test"), Revision: 1, ExperienceV1: true, ExperienceOn: true}}
	f.tx(func(_ *sql.Tx) {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		if hint := f.c.trainerRecall(ctx, &in, &run); hint != "" || len(run.Trace.TrainerHits) != 0 || run.Trace.TrainerAdmission != "selector_unavailable" || ctx.Err() != nil {
			t.Fatalf("live selector did not stop independently and fail closed: %q %s %v", hint, run.Trace.TrainerAdmission, ctx.Err())
		}
	})
}
