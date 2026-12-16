package main

import (
	"context"
	"database/sql"
	"encoding/json"
)

// Called after saving the authenticated terminal trace, within the same tx.
// Optional telemetry failures must not turn a completed task into a retry.
// Even when a task encountered a hold or safety override during live execution,
// we still record eligible non-sensitive structural runs so the private sanitizer
// can strip sensitive steps and train exclusively on the remaining clean steps.
func (c *controlPlane) trainerRecord(ctx context.Context, tx *sql.Tx, t *planV2Trace, source string) error {
	if t.TrainerContext == nil || (!t.LearningAllowed && !t.ExperienceOn) || t.Unresolved != 0 || t.Revision < 1 ||
		(t.State != stateVerified && t.State != stateFailed && t.State != stateCancelled && t.State != stateHuman) || !c.trainerConsent(ctx, tx, t, "distill") {
		return nil
	}
	sanitized := separateSensitiveForTraining(t)
	if len(sanitized.CleanSteps) == 0 && !sanitized.HasLearnableFailure {
		return nil
	}
	if t.State == stateVerified && (!t.Confirmed || source != "device_terminal_feedback" || len(t.Steps) == 0 ||
		t.Steps[len(t.Steps)-1].Result != "VERIFIED" || t.Steps[len(t.Steps)-1].ActionType != "finish" || t.AppPackage != t.EntryPackage || t.AppVersion != t.EntryVersion || t.SigningDigest != t.EntrySigningDigest) {
		return nil
	}
	if _, e := tx.ExecContext(ctx, "SAVEPOINT trainer_receipt"); e != nil {
		return nil
	}
	if e := c.trainerWrite(ctx, tx, t, source); e != nil {
		if _, e = tx.ExecContext(ctx, "ROLLBACK TO trainer_receipt"); e != nil {
			return e
		}
	}
	_, e := tx.ExecContext(ctx, "RELEASE trainer_receipt")
	if e == nil && (len(sanitized.CleanSteps) >= 2 || sanitized.HasLearnableFailure) {
		c.notifyAutoTrainer()
	}
	return e
}

func (c *controlPlane) trainerWrite(ctx context.Context, tx *sql.Tx, t *planV2Trace, source string) error {
	// savePlanV2 writes this same canonical encoding immediately before us.
	raw, err := json.Marshal(t)
	if err != nil {
		return err
	}
	var live bool
	if err = tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM control_plan_v2
 WHERE task_id=? AND invalidated=0 AND state=? AND trace_json=?)`, t.TaskID, t.State, string(raw)).Scan(&live); err != nil || !live {
		return err
	}
	burst, broken := t.BurstExecuted, t.BurstBroken
	at := trainerTerminalAt(ctx, tx, t, source)
	reuse := c.trainerConsent(ctx, tx, t, "private_reuse")
	reinforced, penalized := 0, 0
	m := t.TrainerContext
	for _, kind := range []string{"knowledge", "strategies"} {
		var h trainerHit
		for _, x := range t.TrainerHits {
			if x.Kind == kind && (m.Advised || kind == "knowledge" && x.Burst && (burst || broken)) {
				h = x
				break
			}
		}
		if h.Kind == "strategies" {
			h.capBinding = c.trainerScopeBinding(t, h.ROM, h.AndroidAPI)
		}
		// The receipt index also feeds future streaks. Do not even attribute a
		// hit when its owner, consent, immutable version or terminal proof drifted.
		if !reuse || len(c.redeemKey) < 16 || !h.matchesTerminal(t) || !trainerLive(ctx, tx, h) {
			h = trainerHit{}
		}
		trial := c.decideTrial(ctx, tx, t, h, at)
		regression := trial.Rollback != "" || (h.ID != "" && at > 0 && trainerRegression(t, h))
		if !regression && !trial.Exposure && (at == 0 || !trainerObserved(t, h)) {
			h = trainerHit{}
		}
		hit := h.ID != ""
		_, e := tx.ExecContext(ctx, `INSERT INTO control_trainer_runs(task_id,asset_id,version,kind,package_name,rom_family,android_api,app_version,hit,
 outcome,burst_executed,burst_broken,regression,tenant_id,device_id,signing_digest) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)`,
			t.TaskID, h.ID, h.Version, kind, t.EntryPackage, m.ROM, m.AndroidAPI, t.EntryVersion, hit, t.State, burst, broken, regression, t.TenantID, t.DeviceID, t.EntrySigningDigest)
		if e != nil {
			return e
		}
		if !hit || (!regression && (t.State != stateVerified || broken)) {
			continue
		}
		var score int
		if e = tx.QueryRowContext(ctx, `SELECT confidence FROM control_trainer_assets WHERE asset_id=? AND version=?`, h.ID, h.Version).Scan(&score); e != nil {
			return e
		}
		op, status := "verified", h.Status
		if regression {
			penalized++
			score = max(0, score-25)
			op = "regression"
			if score < 40 {
				status = "degraded"
				op = "rollback"
			}
		} else {
			reinforced++
			score = min(100, score+5)
			if h.Status == "canary" && trainerStreak(ctx, tx, h) >= 2 && c.priorTrainerProof(ctx, tx, t, h) {
				status = "active"
				op = "promote"
			}
		}
		// Prior active versions are retained; selection excludes older versions
		// only while a newer compatible active snapshot exists. Tombstones stay dead.
		if e = requireHoldUpdate(tx.ExecContext(ctx, `UPDATE control_trainer_assets SET status=?,confidence=? WHERE asset_id=? AND version=? AND status=?`, status, score, h.ID, h.Version, h.Status)); e != nil {
			return e
		}
		if e = trainerEvent(ctx, tx, h.ID, h.Version, op, h.Status, status, score, c.now().Unix(), trial.Rollback, trial.Baseline); e != nil {
			return e
		}
	}
	return c.collectTrainerDay(ctx, tx, t, at, reinforced, penalized)
}
