package main

import (
	"context"
	"database/sql"
	"encoding/json"
)

// Recheck the exact terminal edge against the authenticated task, its feedback
// and the append-only device ledger. Neither a model verdict nor a newer
// revision may score an older proposal. Pre-checkpoint clients have no ledger:
// their signed receipts remain observable but cannot establish an experiment.
func trainerTerminalAt(ctx context.Context, tx *sql.Tx, t *planV2Trace, source string) int64 {
	// External UI interruptions can consume even a correctly scoped limit.
	// Keep the diagnostic trace, but don't label the cap as an asset hit,
	// positive evidence or a regression for either selected kind.
	if t.TrainerLimitStop != "" || t.FailureCode == "STEP_LIMIT" {
		return 0
	}
	if source != "device_terminal_feedback" || !t.Durable || t.Revision != 1 || len(t.Steps) == 0 ||
		t.State != stateVerified && t.State != stateFailed || t.Confirmed != (t.State == stateVerified) ||
		t.AppPackage != t.EntryPackage || t.AppVersion != t.EntryVersion || t.SigningDigest != t.EntrySigningDigest ||
		!validDigest(t.EntrySigningDigest) || t.ExternalSeedEligible || t.ArchivedSteps != 0 {
		return 0
	}
	last := t.Steps[len(t.Steps)-1]
	if last.Number != len(t.Steps) || last.Number > planV2MaxSteps ||
		t.State == stateVerified && (last.ActionType != "finish" || last.Result != "VERIFIED") {
		return 0
	}
	// A preflight by itself is not an action. In particular NOT_ISSUED
	// must not be converted to a successful experiment by a later finish.
	applied := false
	seen := make(map[string]bool, len(t.Steps))
	for i, step := range t.Steps {
		if seen[step.EvidenceID] || step.Number != i+1 || step.AppPackage != t.EntryPackage || !planV2ActionID.MatchString(step.EvidenceID) || step.ExternalSeedRelease != "" ||
			step.Reason == "NOT_ISSUED" || step.Result == "UNKNOWN" || step.Result == "HELD" || step.Result == "REJECTED" {
			return 0
		}
		seen[step.EvidenceID] = true
		applied = applied || step.Result == "APPLIED"
	}
	if !applied {
		return 0
	}
	raw, err := json.Marshal(t.Steps)
	if err != nil {
		return 0
	}
	var at int64
	err = tx.QueryRowContext(ctx, `SELECT t.terminal_at FROM control_tasks t
 JOIN control_feedback f ON f.task_id=t.id AND f.status=t.status AND f.worker_status='v2_recorded'
 WHERE t.id=? AND t.device_id=? AND t.tenant_id=? AND t.status=? AND t.terminal_source='device_terminal_feedback'
 AND f.package_name=? AND f.target_app_version=? AND f.error_code=? AND json_extract(f.report,'$.confirmed')=?
 AND (SELECT count(*) FROM control_plan_v2_ledger r WHERE r.task_id=t.id)=?
 AND (SELECT count(*) FROM json_each(?) s JOIN control_plan_v2_ledger r ON r.task_id=t.id AND r.step_no=s.key+1
      WHERE r.goal_revision_id=1 AND r.action_id=json_extract(s.value,'$.EvidenceID') AND r.receipt_json=s.value)=?`,
		t.TaskID, t.DeviceID, t.TenantID, t.State, t.EntryPackage, t.EntryVersion, t.FailureCode, t.Confirmed, last.Number, string(raw), last.Number).Scan(&at)
	if err != nil {
		return 0
	}
	return at
}

// A hit is a snapshot, not authority. Never attach a stale version or another
// actor's selection to this receipt, even for portable third-party hints.
func (h trainerHit) matchesTerminal(t *planV2Trace) bool {
	m := t.TrainerContext
	return t.Revision == 1 && h.ID != "" && h.Version > 0 && h.Device == t.DeviceID && h.Tenant == t.TenantID &&
		h.Package == t.EntryPackage && h.AppVersion == t.EntryVersion && h.Signer == t.EntrySigningDigest &&
		h.ROM == m.ROM && h.AndroidAPI == m.AndroidAPI && h.Scope == m.Scope &&
		t.AppPackage == t.EntryPackage && t.AppVersion == t.EntryVersion && t.SigningDigest == t.EntrySigningDigest
}

// A nonempty private hint fences issuance; it is not proof the planner
// used it. Remember only a validated first-choice strategy reroute. A
// gateway retry, vision call or cold fallback cannot claim this decision.
func (run *planV2Run) noteTrainerRoute(spec modelRequest, round int, vision bool) {
	original := run.ordinaryRoutes
	if original == nil || vision || round != 0 || run.Hint == "" || original.backup.name == "" ||
		spec.Model != original.backup.name || spec.Model == original.primary.name || !planV2ActionID.MatchString(run.Pending.ID) {
		return
	}
	switch run.Pending.Action {
	case "open_app", "scroll", "back":
	default:
		return
	}
	for i := range run.Trace.TrainerHits {
		h := &run.Trace.TrainerHits[i]
		if h.Kind == "strategies" && (h.Route == "backup" || h.Route == "adaptive" && (run.Trace.Unchanged || run.Trace.PagePeriod > 0)) {
			h.RoutedAction = run.Pending.ID
		}
	}
}

// Require an applied, scoped local effect. Knowledge trials may gather
// their first exact, guarded navigation edge in issueBurst before they
// qualify for accelerated execution. A hint alone is never such an edge.
func trainerObserved(t *planV2Trace, h trainerHit) bool {
	if t.TrainerContext == nil || !t.TrainerContext.Advised || t.BurstBroken {
		return false
	}
	if h.Kind == "strategies" && h.RoutedAction != "" && (h.Route == "backup" || h.Route == "adaptive") {
		for _, step := range t.Steps {
			if step.EvidenceID == h.RoutedAction && step.Result == "APPLIED" &&
				(step.ActionType == "open_app" || step.ActionType == "scroll" || step.ActionType == "back") {
				return true
			}
		}
		return false
	}
	edge := t.BurstSample
	if h.Kind != "knowledge" || edge == nil || len(t.Steps) < 3 || t.Steps[0].ActionType != "open_app" ||
		t.Steps[0].Result != "APPLIED" || t.Steps[1].ActionType != edge.Type || t.Steps[1].Result != "APPLIED" ||
		!validDigest(edge.Page) || !validDigest(edge.TargetMAC) || !validDigest(edge.BeforeMAC) || !validDigest(edge.AfterMAC) ||
		edge.BeforeMAC == edge.AfterMAC {
		return false
	}
	if t.BurstExecuted {
		return h.Status == "active" && h.Burst && h.Streak >= 5 && (edge.Type == "tap" || edge.Type == "scroll")
	}
	return edge.Type == "tap" && edge.ExactText && t.BurstAdmission == "confirmed"
}

// Only an attributable, checked navigation failure may penalize an asset.
// A generic STEP_LIMIT, failed verification, provider outage, user stop or
// uncertain edit is not evidence against every co-selected card.
func trainerRegression(t *planV2Trace, h trainerHit) bool {
	// A broken burst alone is not proof: withdrawal, a stale page or an
	// early stop also break it. Require the same exact, issued navigation,
	// an explicit device NO_EFFECT and the immediately related NO_PATH
	// terminal. No interruption, quota, unissued action or later side effect
	// may be converted into a penalty for this or a co-selected card.
	if t.State != stateFailed || t.FailureCode != "FAILED" || t.TrainerLimitStop != "" ||
		t.TrainerContext == nil || !t.TrainerContext.Advised || len(t.Steps) != 3 ||
		h.Kind != "knowledge" || h.Status != "active" || !h.Burst || h.Streak < 5 ||
		!t.BurstBroken || t.BurstExecuted || t.BurstAdmission != "no_effect_observed" {
		return false
	}
	// The handset's structural digest omits labels and dynamic values.
	// Independently require matching keyed control sets on both sides of
	// the tap, and exactly the launch and stop model calls (no failover).
	m := t.Metrics
	if !t.Unchanged || len(t.PageHistory) != 3 || !validDigest(t.PageMAC) ||
		t.PageHistory[1] != t.PageMAC || t.PageHistory[2] != t.PageMAC ||
		m == nil || m.Version != 1 || m.Incomplete || m.Outages != 0 || m.Resumes != 0 || m.Replanned != 0 ||
		len(m.Calls) != 2 || m.Calls[0].Step != 1 || m.Calls[1].Step != 3 ||
		m.Calls[0].Status != 200 || m.Calls[1].Status != 200 || m.Calls[0].Overflow || m.Calls[1].Overflow {
		return false
	}
	launch, edge, stop := t.Steps[0], t.Steps[1], t.Steps[2]
	return launch.ActionType == "open_app" && launch.Result == "APPLIED" &&
		edge.ActionType == "tap" && edge.Result == "NO_CHANGE" && edge.ReasonSource == "device_reported" && edge.Reason == "NO_EFFECT" &&
		stop.ActionType == "fail" && stop.Result == "FAILED" && stop.ReasonSource == "device_reported" && stop.Reason == "NO_PATH"
}

// Older databases may have counted a selected but unused hint. Before a
// trial advances, re-prove the preceding success as well as the new one.
// trainerStreak independently enforces the uninterrupted suffix.
func (c *controlPlane) priorTrainerProof(ctx context.Context, tx *sql.Tx, t *planV2Trace, h trainerHit) bool {
	var id, raw string
	err := tx.QueryRowContext(ctx, `SELECT r.task_id,CASE WHEN length(p.trace_json)<=131072 THEN p.trace_json END FROM control_trainer_runs r
 JOIN control_plan_v2 p ON p.task_id=r.task_id AND p.invalidated=0 AND p.state=r.outcome
 WHERE r.asset_id=? AND r.version=? AND r.kind=? AND r.task_id<>? AND r.hit=1 AND r.outcome='VERIFIED_DONE'
 AND r.tenant_id=? AND r.device_id=? AND r.signing_digest=? AND r.package_name=? AND r.app_version=? AND r.rom_family=? AND r.android_api=?
 ORDER BY r.rowid DESC LIMIT 1`, h.ID, h.Version, h.Kind, t.TaskID, h.Tenant, h.Device, h.Signer, h.Package, h.AppVersion, h.ROM, h.AndroidAPI).Scan(&id, &raw)
	var old planV2Trace
	if err != nil || json.Unmarshal([]byte(raw), &old) != nil || old.TaskID != id || old.State != stateVerified ||
		old.TrainerContext == nil || old.Guarded || old.HadHold || old.Unresolved != 0 || old.ExperienceV1 != t.ExperienceV1 ||
		old.ExperienceEpoch != t.ExperienceEpoch || old.LearningEpoch != t.LearningEpoch || !h.matchesTerminal(&old) ||
		!c.trainerConsent(ctx, tx, &old, "distill") || !c.trainerConsent(ctx, tx, &old, "private_reuse") ||
		trainerTerminalAt(ctx, tx, &old, "device_terminal_feedback") == 0 {
		return false
	}
	for _, x := range old.TrainerHits {
		if x.Kind == h.Kind && x.ID == h.ID && x.Version == h.Version && x.Status == h.Status && x.matchesTerminal(&old) &&
			x.Hint == h.Hint && x.Intent == h.Intent && x.Route == h.Route && x.MaxSteps == h.MaxSteps && trainerObserved(&old, x) {
			return true
		}
	}
	return false
}

// The two kind rows are inserted first under PRIMARY KEY(task_id,kind).
// Thus even a joint hit contributes one task, not two, to its UTC day. No
// private identifier, hint, screen, model output or task body enters stats.
// COLLECTING is NOT a completed cron, draft, approval or promotion receipt.
func (c *controlPlane) collectTrainerDay(ctx context.Context, tx *sql.Tx, t *planV2Trace, at int64, reinforced, penalized int) error {
	if at <= 0 || reinforced+penalized == 0 {
		return nil
	}
	start := at / 86400 * 86400
	m := t.TrainerContext
	key := c.planV2MAC("trainer-day-v1", start, t.TenantID, t.DeviceID, t.EntryPackage, t.EntryVersion, t.EntrySigningDigest,
		m.ROM, m.AndroidAPI, m.Scope, t.ExperienceV1, t.ExperienceEpoch, t.LearningEpoch)
	return requireHoldUpdate(tx.ExecContext(ctx, `INSERT INTO control_learning_jobs
 (job_id,window_from_ts,window_to_ts,status,stats_json,created_at)
 VALUES(?1,?2,?3,'COLLECTING',json_object('verified',?4,'regressions',?5,'reinforced_assets',?6,'penalized_assets',?7),?8)
 ON CONFLICT(job_id) DO UPDATE SET stats_json=json_object(
 'verified',json_extract(stats_json,'$.verified')+?4,'regressions',json_extract(stats_json,'$.regressions')+?5,
 'reinforced_assets',json_extract(stats_json,'$.reinforced_assets')+?6,'penalized_assets',json_extract(stats_json,'$.penalized_assets')+?7)
 WHERE status='COLLECTING' AND window_from_ts=?2 AND window_to_ts=?3 AND completed_at=0`,
		key, start, start+86400, reinforced > 0, penalized > 0, reinforced, penalized, at))
}
