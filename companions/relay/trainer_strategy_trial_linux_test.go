package main

import (
	"encoding/json"
	"fmt"
	"os"
	"strings"
	"testing"
	"time"
)

func (f *strategyPairFixture) trialPins() {
	path := f.g.control.trainerTokenFile + ".routes"
	f.t.Cleanup(func() { os.Remove(path) })
	pairMust(f.t, os.WriteFile(path, []byte(`{"version":1,
 "primary":{"model":"normal","backend_id":"supplier-a","model_id":"model-a","context_tokens":16384,"output_tokens":1024,"format":"text","output_field":"max_tokens","reasoning":false,"vision":false},
 "backup":{"model":"alternate","backend_id":"supplier-b","model_id":"model-b","context_tokens":16384,"output_tokens":1024,"format":"text","output_field":"max_tokens","reasoning":false,"vision":false}}`), 0600))
	f.pins = newPlanV2Gateway(path)
}

func (f *strategyPairFixture) armSetup() map[string]any {
	f.trialPins()
	f.publish(1, "adaptive")
	f.task(1, "long")
	f.task(2, "long")
	f.check(1, "active", 70)
	id := f.task(3, "long")
	f.check(1, "active", 75)
	f.publish(2, "backup")
	f.check(2, "canary", 60)
	return map[string]any{"operation": "arm_strategy", "asset_id": "pair", "version": 2, "baseline_version": 1, "baseline_task_id": id}
}

func TestC10TrialRollbackHTTP(t *testing.T) {
	f := newStrategyPair(t)
	db := f.g.control.store.db
	body := f.armSetup()
	for _, k := range []string{f.review, f.draft} {
		f.request("trainer/evaluations", k, body, 403)
	}
	f.request("trainer/evaluations", f.master, body, 200)
	f.request("trainer/evaluations", f.master, body, 409)
	for _, n := range []int{4, 5, 6} {
		id := f.task(n, "adverse")
		var hit, reg int
		var raw string
		pairMust(t, db.QueryRow(`SELECT r.hit,r.regression,p.trace_json FROM control_trainer_runs r JOIN control_plan_v2 p USING(task_id)
 WHERE r.task_id=? AND r.kind='strategies'`, id).Scan(&hit, &reg, &raw))
		if hit != 1 || (n == 6) != (reg == 1) {
			t.Fatalf("sample=%d hit=%d regression=%d", n-3, hit, reg)
		}
		for _, denied := range []string{"supplier-a", "supplier-b", "model-a", "model-b", "Reader details", "Reader list", f.master, body["baseline_task_id"].(string)} {
			if strings.Contains(raw, denied) {
				t.Fatal("raw attribution material persisted")
			}
		}
		if n < 6 {
			f.check(2, "canary", 60)
		}
		f.check(1, "active", 75)
	}
	f.check(2, "degraded", 35)
	var audits int
	pairMust(t, db.QueryRow(`SELECT count(*) FROM control_trainer_events WHERE asset_id='pair' AND version=2 AND operation='rollback' AND prior_status='canary' AND new_status='degraded' AND confidence=35 AND length(related_id)=64 AND related_version=1`).Scan(&audits))
	if audits != 1 {
		t.Fatalf("missing audit count=%d", audits)
	}
	f.task(7, "long")
	f.check(1, "active", 80)
	f.check(2, "degraded", 35)
	t.Log("3 disjoint verified ledger sessions, score 60→60→60→35 and rollback audit; next eligible session selected previous active 75→80")
}

func TestC10TrialRejectsDrift(t *testing.T) {
	for _, mode := range []string{"no_arm", "no_pins", "reused_frame", "retry", "tampered", "stale_pins", "rotate", "disarm", "expired", "terminal_at_expiry", "adjust", "changed", "goal", "signer", "content", "missing", "model", "notissued", "default", "loss", "abort"} {
		t.Run(mode, func(t *testing.T) {
			f := newStrategyPair(t)
			body := f.armSetup()
			db := f.g.control.store.db
			switch mode {
			case "no_arm":
			case "no_pins":
				pairMust(t, os.Rename(f.pins.path, f.pins.path+".hold"))
				t.Cleanup(func() { os.Remove(f.pins.path + ".hold") })
				f.request("trainer/evaluations", f.master, body, 409)
			default:
				f.request("trainer/evaluations", f.master, body, 200)
			}
			expiry := f.now.Add(24 * time.Hour)
			f.task(4, "adverse")
			start := f.now
			f.task(5, "adverse")
			sampleDuration := f.now.Sub(start)
			f.check(2, "canary", 60)
			shape := "adverse_" + mode
			switch mode {
			case "disarm":
				cancel := map[string]any{"operation": "disarm_strategy", "asset_id": "pair", "version": 2}
				f.request("trainer/evaluations", f.review, cancel, 403)
				f.request("trainer/evaluations", f.master, cancel, 200)
				f.request("trainer/evaluations", f.master, cancel, 409)
			case "rotate":
				pairMust(t, os.WriteFile(f.g.control.trainerTokenFile, []byte("mktr_"+digest(secret())), 0600))
			case "stale_pins":
				pairMust(t, os.WriteFile(f.pins.path, []byte("{}"), 0600))
			case "expired":
				f.now = f.now.Add(24 * time.Hour)
			case "terminal_at_expiry":
				// Start under a live arm; the final device receipt must
				// still be strictly inside the window, not on its edge.
				f.now = expiry.Add(-sampleDuration)
			case "adjust":
				for _, change := range []int{1, -1} {
					f.request("trainer/evaluations", f.master, map[string]any{"operation": "adjust", "asset_id": "pair", "version": 2, "delta": change}, 200)
				}
			case "loss":
				f.request("telemetry/feedback", f.token, map[string]bool{"enabled": false}, 200)
				f.request("telemetry/feedback", f.token, map[string]bool{"enabled": true}, 200)
			case "tampered":
				// Corrupt only one prior synthetic witness, never create a score or evidence record.
				n, err := db.Exec(`UPDATE control_plan_v2 SET trace_json=json_set(trace_json,'$.TrainerHits[0].Trial.Seal',?) WHERE task_id=(SELECT task_id FROM control_trainer_runs WHERE asset_id='pair' AND version=2 AND hit=1 LIMIT 1)`, strings.Repeat("0", 64))
				pairMust(t, requireHoldUpdate(n, err))
			case "abort":
				_, err := db.Exec(`CREATE TRIGGER refuse_rollback BEFORE INSERT ON control_trainer_events WHEN NEW.operation='rollback' BEGIN SELECT RAISE(ABORT,'test'); END`)
				pairMust(t, err)
			}
			id := f.task(6, shape)
			if mode == "terminal_at_expiry" {
				var started, terminal, arm int64
				pairMust(t, db.QueryRow(`SELECT t.created_at,t.terminal_at,json_extract(p.trace_json,'$.TrainerHits[0].Trial.Arm')
 FROM control_tasks t JOIN control_plan_v2 p ON p.task_id=t.id WHERE t.id=?`, id).Scan(&started, &terminal, &arm))
				if arm <= 0 || started >= expiry.Unix() || terminal != expiry.Unix() {
					t.Fatal("expected an armed task to finish exactly at expiry")
				}
			}
			f.check(2, "canary", 60)
			f.check(1, "active", 75)
			var events int
			pairMust(t, db.QueryRow("SELECT count(*) FROM control_trainer_events WHERE operation='rollback'").Scan(&events))
			if events != 0 {
				t.Fatal("unauthorized rollback")
			}
		})
	}
}

func TestC10TrialNoActiveControlHTTP(t *testing.T) {
	for _, mode := range []string{"first_version", "retired_control"} {
		t.Run(mode, func(t *testing.T) {
			f := newStrategyPair(t)
			version := 1
			reject := func(body map[string]any, status int) {
				t.Helper()
				raw := f.request("trainer/evaluations", f.master, body, status)
				if !strings.Contains(string(raw), "TRAINER_MUTATION_REJECTED") {
					t.Fatal("expected closed mutation error")
				}
			}
			if mode == "first_version" {
				f.trialPins()
				f.publish(1, "backup")
				// A syntactically valid task ID alone cannot substitute for a
				// positive previous version, nor can v1 be its own control.
				for _, baseline := range []int{0, 1} {
					reject(map[string]any{"operation": "arm_strategy", "asset_id": "pair", "version": 1,
						"baseline_version": baseline, "baseline_task_id": fmt.Sprintf("task_%032x", 1)}, 400)
				}
			} else {
				version = 2
				body := f.armSetup()
				// Even an authentic prior successful active receipt is no
				// substitute for a fallback that is still eligible now.
				f.request("trainer/evaluations", f.master, map[string]any{"operation": "stale", "asset_id": "pair", "version": 1}, 200)
				reject(body, 409)
			}
			for n := 4; n <= 6; n++ {
				id := f.task(n, "adverse")
				var selected, versionSeen, unarmed, regression int
				pairMust(t, f.g.control.store.db.QueryRow(`SELECT
 json_extract(p.trace_json,'$.TrainerContext.Advised'),json_extract(p.trace_json,'$.TrainerHits[0].Version'),
 json_extract(p.trace_json,'$.TrainerHits[0].Trial') IS NULL,r.regression
 FROM control_trainer_runs r JOIN control_plan_v2 p USING(task_id)
 WHERE r.task_id=? AND r.kind='strategies' AND r.outcome='FAILED'`, id).Scan(&selected, &versionSeen, &unarmed, &regression))
				if selected != 1 || versionSeen != version || unarmed != 1 || regression != 0 {
					t.Fatal("expected selected canary and no trial or regression")
				}
				f.check(version, "canary", 60)
			}
			var events int
			pairMust(t, f.g.control.store.db.QueryRow("SELECT count(*) FROM control_trainer_events WHERE operation IN ('strategy_armed','regression','rollback')").Scan(&events))
			if events != 0 {
				t.Fatal("unauthorized trial or penalty")
			}
			// Explicit retirement remains an operator decision, not an
			// automatic side effect of the absence of a baseline.
			retire := map[string]any{"operation": "stale", "asset_id": "pair", "version": version}
			f.request("trainer/evaluations", f.review, retire, 403)
			f.request("trainer/evaluations", f.draft, retire, 403)
			f.request("trainer/evaluations", f.master, retire, 200)
			f.check(version, "stale", 60)
		})
	}
}

func TestC10TrialShanghaiMidnightHTTP(t *testing.T) {
	f := newStrategyPair(t)
	// Use the next local day and a controlled Relay clock, not a system
	// timer or an edited receipt. Current Shanghai offset is UTC+08:00.
	zone := time.FixedZone("Asia/Shanghai", 8*60*60)
	year, month, day := f.now.In(zone).Date()
	cut := time.Date(year, month, day+2, 0, 0, 0, 0, zone)
	f.now = cut.Add(-10 * time.Minute)
	body := f.armSetup()
	var arm struct {
		Expires int64 `json:"expires_at"`
	}
	pairMust(t, json.Unmarshal(f.request("trainer/evaluations", f.master, body, 200), &arm))
	if arm.Expires != f.now.Add(24*time.Hour).Unix() {
		t.Fatal("arm is not a rolling 24h interval")
	}
	for _, n := range []int{4, 5} {
		f.task(n, "adverse")
		f.check(2, "canary", 60)
	}
	if !f.now.Before(cut) {
		t.Fatal("first two receipts should precede midnight")
	}
	window := func(start time.Time, hits, regressions int) {
		t.Helper()
		path := fmt.Sprintf("trainer/metrics?kind=strategies&asset_id=pair&version=2&from_ts=%d&to_ts=%d", start.Unix(), start.Add(24*time.Hour).Unix())
		var report struct {
			Metrics []struct{ Tasks, Hits, Regressions int }
		}
		pairMust(t, json.Unmarshal(f.request(path, f.review, nil, 200), &report))
		if len(report.Metrics) != 1 || report.Metrics[0].Tasks != hits || report.Metrics[0].Hits != hits || report.Metrics[0].Regressions != regressions {
			t.Fatalf("unexpected private daily split: %+v", report)
		}
	}
	// Exercise the private prior-day report before the third sample. Its
	// midnight cutoff must neither reset a live arm nor partition the proof.
	f.now = cut.Add(20 * time.Minute)
	window(cut.Add(-24*time.Hour), 2, 0)
	f.now = time.Unix(arm.Expires, 0).Add(-time.Minute)
	f.task(6, "adverse")
	f.check(1, "active", 75)
	f.check(2, "degraded", 35)
	window(cut, 1, 1)
	var arms, rollbacks int
	pairMust(t, f.g.control.store.db.QueryRow(`SELECT SUM(operation='strategy_armed'),SUM(operation='rollback')
 FROM control_trainer_events WHERE asset_id='pair' AND version=2`).Scan(&arms, &rollbacks))
	if arms != 1 || rollbacks != 1 {
		t.Fatalf("arms=%d rollbacks=%d", arms, rollbacks)
	}
	var receipts int
	pairMust(t, f.g.control.store.db.QueryRow(`SELECT COUNT(DISTINCT r.task_id)
 FROM control_trainer_runs r JOIN control_plan_v2 p USING(task_id) JOIN control_tasks t ON t.id=r.task_id
 JOIN control_trainer_events e ON e.id=json_extract(p.trace_json,'$.TrainerHits[0].Trial.Arm')
 WHERE e.asset_id=r.asset_id AND e.version=r.version AND e.operation='strategy_armed'
 AND r.kind='strategies' AND r.asset_id='pair' AND r.version=2 AND r.hit=1 AND r.outcome='FAILED'
 AND t.created_at>e.recorded_at AND t.terminal_at<e.recorded_at+86400`).Scan(&receipts))
	if receipts != 3 {
		t.Fatalf("only %d receipts bound to the same live arm", receipts)
	}
	t.Log("Shanghai daily reports: 2 hits / 0 regressions, 1 hit / 1 regression; three receipts under one arm, one rollback within 24h")
}
