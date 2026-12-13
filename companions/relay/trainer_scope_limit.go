package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"strings"
)

// An optional experiment on one authenticated actor's exact already-proven
// goal. No shared card, global process limit, credential or native permission
// is rewritten. The binding is an opaque MAC, not a private task identifier.
const trainerCapMax = 30
const trainerCapSchema = `
CREATE TABLE IF NOT EXISTS control_trainer_strategy_limits (
 asset_id TEXT NOT NULL, version INTEGER NOT NULL,
 scope_mac TEXT NOT NULL CHECK(length(scope_mac)=64),
 max_steps INTEGER NOT NULL CHECK(max_steps BETWEEN 1 AND 30),
 PRIMARY KEY(asset_id,version),
 FOREIGN KEY(asset_id,version) REFERENCES control_trainer_assets(asset_id,version)
) WITHOUT ROWID;
CREATE TRIGGER IF NOT EXISTS trainer_strategy_limit_immutable
 BEFORE UPDATE ON control_trainer_strategy_limits BEGIN SELECT RAISE(ABORT,'immutable trainer limit'); END;
CREATE TRIGGER IF NOT EXISTS trainer_strategy_limit_keep
 BEFORE DELETE ON control_trainer_strategy_limits BEGIN SELECT RAISE(ABORT,'retire strategy via lifecycle'); END;`

func (c *controlPlane) trainerScopeBinding(t *planV2Trace, rom string, api int) string {
	if len(c.redeemKey) < 16 || t == nil || !t.Durable || t.Revision != 1 || t.Guarded || t.HadHold || t.Unresolved != 0 ||
		t.TenantID == "" || t.DeviceID == "" || len(t.TaskKey) != 27 || !strings.HasPrefix(t.TaskKey, "ge_") ||
		!validDigest(t.EntrySigningDigest) || !trainerVersion.MatchString(t.EntryVersion) || !packagePattern.MatchString(t.EntryPackage) {
		return ""
	}
	if family, _ := trainerDevicePlatform(rom, api); family == "" {
		return ""
	}
	return c.planV2MAC("trainer-private-limit-v1", t.TenantID, t.DeviceID, t.EntryPackage, t.EntryVersion, t.EntrySigningDigest, t.TaskKey, rom, api,
		t.ExperienceV1, t.ExperienceEpoch, t.LearningEpoch)
}

func (c *controlPlane) trainerScopeFromWitness(ctx context.Context, tx *sql.Tx, a trainerAsset) (string, error) {
	var raw string
	e := tx.QueryRowContext(ctx, `SELECT p.trace_json FROM control_plan_v2 p
 JOIN control_tasks t ON t.id=p.task_id AND t.tenant_id=json_extract(p.trace_json,'$.TenantID') AND t.device_id=json_extract(p.trace_json,'$.DeviceID')
 JOIN control_devices d ON d.id=t.device_id AND d.tenant_id=t.tenant_id AND d.revoked=0
 JOIN control_feedback f ON f.task_id=t.id AND f.status=p.state AND f.worker_status='v2_recorded'
 JOIN control_plan_v2_checkpoint k ON k.task_id=t.id AND k.goal_revision_id=1
 JOIN control_plan_v2_ledger edge ON edge.task_id=t.id AND edge.step_no=k.step_no AND edge.goal_revision_id=1
 WHERE t.id=? AND p.invalidated=0 AND t.status='VERIFIED_DONE' AND p.state=t.status AND t.terminal_source='device_terminal_feedback'
 AND edge.action_id=json_extract(p.trace_json,'$.Steps[#-1].EvidenceID') AND json_extract(edge.receipt_json,'$.Result')='VERIFIED'
 AND k.step_no=(SELECT count(*) FROM control_plan_v2_ledger WHERE task_id=t.id)
 AND f.package_name=? AND f.target_app_version=? AND json_extract(f.report,'$.confirmed')=1`, a.ScopeTask, a.Package, a.AppVersion).Scan(&raw)
	if e != nil {
		return "", e
	}
	var t planV2Trace
	if json.Unmarshal([]byte(raw), &t) != nil || t.TaskID != a.ScopeTask || t.State != stateVerified || !t.Confirmed || len(t.Steps) == 0 ||
		t.Steps[len(t.Steps)-1].Result != "VERIFIED" || t.EntryPackage != a.Package || t.AppPackage != a.Package ||
		t.EntryVersion != a.AppVersion || t.AppVersion != a.AppVersion || t.SigningDigest != t.EntrySigningDigest ||
		t.TrainerContext == nil || t.TrainerContext.Scope != "third_party" || t.TrainerContext.ROM != a.ROM || t.TrainerContext.AndroidAPI != a.AndroidAPI ||
		!c.trainerConsent(ctx, tx, &t, "distill") || !c.trainerConsent(ctx, tx, &t, "private_reuse") {
		return "", sql.ErrNoRows
	}
	key := c.trainerScopeBinding(&t, a.ROM, a.AndroidAPI)
	if key == "" {
		return "", sql.ErrNoRows
	}
	return key, nil
}

// Called only after this device's authenticated receipt has passed the
// ordinary authority/lease/goal checks. A VERIFIED finish and all holds,
// stops and genuine unknown/unverified outcomes retain their own precedence.
func (c *controlPlane) trainerCapReached(ctx context.Context, tx *sql.Tx, in *planV2Input, run *planV2Run) string {
	t := &run.Trace
	if run.Pending.AdviceMAC == "" || t.TrainerContext == nil || in.RevisionNote != "" || !run.matchesReceipt(in) || in.negative() {
		return ""
	}
	for _, h := range t.TrainerHits {
		if h.Kind != "strategies" || h.MaxSteps < 1 || h.MaxSteps > trainerCapMax || h.MaxSteps >= t.stepLimit() || run.Step < h.MaxSteps {
			continue
		}
		hint := c.trainerLiveHint(ctx, tx, t)
		if hint != "" && c.planV2AdviceMAC(run, hint) == run.Pending.AdviceMAC {
			return h.ID
		}
	}
	return ""
}

// Show the planner the actual remaining budget without touching the
// immutable global/session limit, or promising any particular next action.
func (t *planV2Trace) trainerPlanningLimit(hint string) int {
	n := t.stepLimit()
	if hint != "" {
		for _, h := range t.TrainerHits {
			if h.Kind == "strategies" && h.MaxSteps > 0 && h.MaxSteps <= trainerCapMax {
				n = min(n, h.MaxSteps)
			}
		}
	}
	return n
}
