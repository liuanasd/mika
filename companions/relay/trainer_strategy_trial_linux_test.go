package main

import (
	"os"
	"strings"
	"testing"
	"time"
)

func (f *strategyPairFixture) armSetup() map[string]any {
	path := f.g.control.trainerTokenFile + ".routes"
	f.t.Cleanup(func() { os.Remove(path) })
	pairMust(f.t, os.WriteFile(path, []byte(`{"version":1,
 "primary":{"model":"normal","backend_id":"supplier-a","model_id":"model-a","context_tokens":16384,"output_tokens":1024,"format":"text","output_field":"max_tokens","reasoning":false,"vision":false},
 "backup":{"model":"alternate","backend_id":"supplier-b","model_id":"model-b","context_tokens":16384,"output_tokens":1024,"format":"text","output_field":"max_tokens","reasoning":false,"vision":false}}`), 0600))
	f.pins = newPlanV2Gateway(path)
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
	for _, mode := range []string{"no_arm", "no_pins", "reused_frame", "retry", "tampered", "stale_pins", "rotate", "disarm", "expired", "adjust", "changed", "goal", "signer", "content", "missing", "model", "notissued", "default", "loss", "abort"} {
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
			f.task(4, "adverse")
			f.task(5, "adverse")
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
			f.task(6, shape)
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
