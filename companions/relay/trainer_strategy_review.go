package main

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"slices"
	"time"
)

// Operator-only evaluation of two verified routing sessions. The comparison
// measures cost, not causality. A preview cannot change selection or scoring.
type strategyReviewAsset struct {
	trainerAsset
	Published     int64
	Score         int
	LastEvent     int64
	LastOperation string
}

func readStrategyReviewAsset(ctx context.Context, tx *sql.Tx, id string, version int, status string) (strategyReviewAsset, error) {
	var a strategyReviewAsset
	err := tx.QueryRowContext(ctx, `SELECT a.asset_id,a.version,a.package_name,a.rom_family,a.android_api,
 a.app_version,a.scope,a.intent,a.hint,a.route,a.created_at,a.confidence,e.id,e.operation
 FROM control_trainer_assets a JOIN control_trainer_events e USING(asset_id,version)
 WHERE a.asset_id=? AND a.version=? AND a.kind='strategies' AND a.status=? AND a.confidence>=40
 AND NOT EXISTS(SELECT 1 FROM control_trainer_strategy_limits l WHERE l.asset_id=a.asset_id AND l.version=a.version)
 AND NOT EXISTS(SELECT 1 FROM control_trainer_assets b WHERE b.asset_id=a.asset_id AND b.version>a.version
 AND (a.status='canary' OR b.status='active' AND b.app_version=a.app_version))
 ORDER BY e.id DESC LIMIT 1`, id, version, status).Scan(&a.ID, &a.Version, &a.Package, &a.ROM, &a.AndroidAPI, &a.AppVersion, &a.Scope, &a.Intent, &a.Hint, &a.Route, &a.Published, &a.Score, &a.LastEvent, &a.LastOperation)
	if err == nil && (!a.valid("strategies") || a.Route == "primary") {
		err = sql.ErrNoRows
	}
	return a, err
}

type strategyReviewProof struct {
	Control string `json:"-"` // derived from the trace, not a change to legacy review MACs
	// Scope is the server MAC over tenant, device, signer, goal key,
	// exact application/platform and consent epochs. Never returned.
	Scope, Anchor, TraceDigest string
	Started, Terminal          int64
	Calls                      int
}

// Re-open the authenticated terminal ledger and current grants. Never accept
// a client-supplied call count, target, score, outcome, or a selection alone.
func (c *controlPlane) strategyReviewProof(ctx context.Context, tx *sql.Tx, a strategyReviewAsset, task, status string) (strategyReviewProof, error) {
	var proof strategyReviewProof
	var raw, tenant, device, signer string
	err := tx.QueryRowContext(ctx, `SELECT p.trace_json,r.tenant_id,r.device_id,r.signing_digest,t.created_at
 FROM control_trainer_runs r JOIN control_plan_v2 p ON p.task_id=r.task_id AND p.invalidated=0
 JOIN control_tasks t ON t.id=r.task_id AND t.device_id=r.device_id AND t.tenant_id=r.tenant_id
 JOIN control_devices d ON d.id=t.device_id AND d.tenant_id=t.tenant_id AND d.revoked=0
 WHERE r.task_id=? AND r.asset_id=? AND r.version=? AND r.kind='strategies'
 AND r.hit=1 AND r.regression=0 AND r.burst_executed=0 AND r.burst_broken=0
 AND r.outcome='VERIFIED_DONE' AND r.outcome=p.state AND r.outcome=t.status AND length(p.trace_json)<=32768
 AND r.package_name=? AND r.app_version=? AND r.rom_family=? AND r.android_api=?`,
		task, a.ID, a.Version, a.Package, a.AppVersion, a.ROM, a.AndroidAPI).Scan(&raw, &tenant, &device, &signer, &proof.Started)
	if err != nil {
		return proof, err
	}
	var t planV2Trace
	if json.Unmarshal([]byte(raw), &t) != nil || t.TaskID != task || t.TenantID != tenant || t.DeviceID != device ||
		t.EntrySigningDigest != signer || t.TrainerContext == nil || len(t.TrainerHits) != 1 || len(t.Steps) < 2 ||
		t.State != stateVerified || !t.Confirmed || t.FailureCode != "" || len(t.Web) != 0 || t.BurstExecuted || t.BurstBroken {
		return proof, sql.ErrNoRows
	}
	h := t.TrainerHits[0]
	if h.Kind != "strategies" || h.Status != status || h.ID != a.ID || h.Version != a.Version || h.MaxSteps != 0 ||
		h.ROM != a.ROM || h.AndroidAPI != a.AndroidAPI || h.Scope != a.Scope || h.Package != a.Package || h.AppVersion != a.AppVersion ||
		h.Intent != a.Intent || h.Hint != a.Hint || h.Route != a.Route || !h.matchesTerminal(&t) || !trainerObserved(&t, h) ||
		!trainerLive(ctx, tx, h) || !c.trainerConsent(ctx, tx, &t, "distill") || !c.trainerConsent(ctx, tx, &t, "private_reuse") {
		return proof, sql.ErrNoRows
	}
	if !cleanTrialCalls(&t) {
		return proof, sql.ErrNoRows
	}
	for _, s := range t.Steps[:len(t.Steps)-1] {
		if s.Result != "APPLIED" || !slices.Contains([]string{"open_app", "observe", "wait", "back", "scroll"}, s.ActionType) {
			return proof, sql.ErrNoRows
		}
	}
	proof.Control = c.trialControl(&t)
	proof.Scope = c.trainerScopeBinding(&t, h.ROM, h.AndroidAPI)
	if resource := t.Steps[len(t.Steps)-1].TargetResource; resource != "" {
		proof.Anchor = c.planV2MAC("trainer-review-anchor-v1", proof.Scope, resource)
	}
	proof.Terminal = trainerTerminalAt(ctx, tx, &t, "device_terminal_feedback")
	if proof.Scope == "" || proof.Anchor == "" || proof.Started < a.Published || proof.Terminal <= 0 || proof.Terminal < proof.Started {
		return proof, sql.ErrNoRows
	}
	proof.Calls = len(t.Metrics.Calls)
	proof.TraceDigest = digest(raw)
	return proof, nil
}

func cleanTrialCalls(t *planV2Trace) bool {
	m := t.Metrics
	if m == nil || m.Version != 1 || m.Incomplete || m.Outages != 0 || m.Resumes != 0 || m.Replanned != 0 ||
		m.RefCorrections != 0 || m.ReplyCorrections != 0 || m.PageCycleStops != 0 || m.PageCycleHints != 0 ||
		len(m.Calls) != len(t.Steps) || m.Attempts != len(t.Steps) || m.Settled != len(t.Steps) {
		return false
	}
	for i := range t.Steps {
		call := m.Calls[i]
		if call.Step != i+1 || call.Status != 200 || call.Overflow || call.Fast || call.Route != "primary" ||
			call.DecisionAdmission != "validated_proposal" || call.WebContextBytes != 0 {
			return false
		}
	}
	return true
}

func strategyReviewMAC(key []byte, domain string, values ...any) string {
	body, _ := json.Marshal(values)
	mac := hmac.New(sha256.New, key)
	mac.Write([]byte("mika/trainer/route-review/v1/" + domain + "\x00"))
	mac.Write(body)
	return hex.EncodeToString(mac.Sum(nil))
}

func strategyReviewAction(raw []byte) string {
	var envelope struct {
		Operation string `json:"operation"`
	}
	if json.Unmarshal(raw, &envelope) == nil && slices.Contains([]string{"bind_strategy", "compare_strategy", "retire_strategy", "arm_strategy", "disarm_strategy"}, envelope.Operation) {
		return envelope.Operation
	}
	return ""
}

// No new privilege: the existing operator can already retire a version.
// The worker and independent draft reviewer cannot use these verbs.
func (c *controlPlane) reviewStrategy(ctx context.Context, op string, raw, operator []byte) (any, int) {
	var id, baselineTask, trialTask, approval, verb string
	var baseline, version int
	fields := map[string]any{"operation": &verb, "asset_id": &id, "version": &version, "baseline_version": &baseline, "baseline_task_id": &baselineTask}
	beforeTrial := op == "bind_strategy" || op == "arm_strategy"
	if op == "disarm_strategy" {
		delete(fields, "baseline_task_id")
		delete(fields, "baseline_version")
	} else if !beforeTrial {
		fields["candidate_task_id"] = &trialTask
	}
	if op == "retire_strategy" {
		fields["review_digest"] = &approval
	}
	if !trainerRead(raw, fields) || verb != op || !trainerAssetKey.MatchString(id) || version <= baseline || op != "disarm_strategy" && (baseline <= 0 ||
		!planV2TaskID.MatchString(baselineTask) || !beforeTrial && (!planV2TaskID.MatchString(trialTask) || trialTask == baselineTask)) ||
		op == "retire_strategy" && !validDigest(approval) {
		return nil, 400
	}
	if !trainerBearerPattern.Match(operator) || len(c.redeemKey) < 16 {
		return nil, 403
	}
	currentOperator := func() bool {
		key, err := readPlanV2Gateway(c.trainerTokenFile)
		defer clear(key)
		return err == nil && hmac.Equal(bytes.TrimSuffix(key, []byte("\n")), operator)
	}
	ctx, cancel := context.WithTimeout(ctx, 750*time.Millisecond)
	defer cancel()
	tx, err := c.store.db.BeginTx(ctx, nil)
	if err != nil {
		return nil, 503
	}
	defer tx.Rollback()
	fail := func(err error) (any, int) {
		if err != nil && !errors.Is(err, sql.ErrNoRows) || ctx.Err() != nil {
			return nil, 503
		}
		return nil, 409
	}
	candidate, err := readStrategyReviewAsset(ctx, tx, id, version, "canary")
	if err != nil {
		return fail(err)
	}
	if op == "disarm_strategy" {
		if candidate.LastOperation != "strategy_armed" || candidate.Score != 60 || !currentOperator() {
			return nil, 409
		}
		if trainerEvent(ctx, tx, id, version, "strategy_disarmed", "canary", "canary", 60, c.now().Unix(), "", 0) != nil || tx.Commit() != nil {
			return nil, 503
		}
		return map[string]any{"operation": op, "status": "canary", "version": version}, 200
	}
	base, err := readStrategyReviewAsset(ctx, tx, id, baseline, "active")
	if err != nil {
		return fail(err)
	}
	if candidate.Package != base.Package || candidate.AppVersion != base.AppVersion || candidate.Scope != base.Scope ||
		candidate.ROM != base.ROM || candidate.AndroidAPI != base.AndroidAPI || candidate.Intent != base.Intent || candidate.Hint != base.Hint || candidate.Route == base.Route {
		return nil, 409
	}
	before, err := c.strategyReviewProof(ctx, tx, base, baselineTask, "active")
	if err != nil {
		return fail(err)
	}
	now := c.now().Unix()
	if before.Terminal >= candidate.Published || candidate.Published > now {
		return nil, 409
	}
	binding := strategyReviewMAC(operator, "preregister", base, before, candidate.trainerAsset, candidate.Published)
	report := map[string]any{"operation": op, "baseline_version": baseline, "version": version, "baseline_calls": before.Calls, "status": "canary"}
	if beforeTrial {
		// Only the original, unscored trial can be bound. The next verified
		// score event is its one opportunity; no retrospective rebinding.
		if candidate.Score != 60 || (candidate.LastOperation != "publish" && candidate.LastOperation != "approve") {
			return nil, 409
		}
		event := "strategy_bound"
		if op == "arm_strategy" {
			route := c.currentTrialConfig()
			if route == "" || base.Route != "adaptive" || candidate.Route != "backup" || !validDigest(before.Control) || now-before.Terminal >= 86400 || !c.latestTrialControl(ctx, tx, baselineTask, id, baseline) {
				return nil, 409
			}
			event = "strategy_armed"
			binding = trialAuthority(operator, base, before, candidate, now, route)
			report["samples_required"] = 3
			report["expires_at"] = now + 86400
		}
		if !currentOperator() {
			return nil, 401
		}
		if err = trainerEvent(ctx, tx, id, version, event, "canary", "canary", 60, now, binding, baseline); err != nil || tx.Commit() != nil {
			return nil, 503
		}
		return report, 200
	}
	if candidate.Score != 65 || candidate.LastOperation != "verified" {
		return nil, 409
	}
	var event, bound int64
	var signed string
	err = tx.QueryRowContext(ctx, `SELECT id,recorded_at,related_id FROM control_trainer_events WHERE asset_id=? AND version=? AND operation='strategy_bound' AND related_version=?
 AND id=(SELECT id FROM control_trainer_events WHERE asset_id=? AND version=? ORDER BY id DESC LIMIT 1 OFFSET 1)`, id, version, baseline, id, version).Scan(&event, &bound, &signed)
	if err != nil || !hmac.Equal([]byte(binding), []byte(signed)) || now < bound || now-bound >= 86400 {
		return fail(err)
	}
	after, err := c.strategyReviewProof(ctx, tx, candidate, trialTask, "canary")
	if err != nil {
		return fail(err)
	}
	if after.Scope != before.Scope || after.Anchor != before.Anchor || after.Started <= bound || after.Terminal > now {
		return nil, 409
	}
	seal := strategyReviewMAC(operator, "operator-retirement", signed, event, bound, candidate, after)
	report["candidate_calls"], report["retire_eligible"] = after.Calls, after.Calls > before.Calls
	if !currentOperator() {
		return nil, 401
	}
	if op == "compare_strategy" {
		if after.Calls > before.Calls {
			report["review_digest"] = seal
		}
		return report, 200
	}
	if op != "retire_strategy" || after.Calls <= before.Calls || !hmac.Equal([]byte(seal), []byte(approval)) {
		return nil, 409
	}
	// One explicitly selected global version only. Do not fabricate a
	// regression label, subtract points, or modify the prior active asset.
	res, err := tx.ExecContext(ctx, `UPDATE control_trainer_assets SET status='stale' WHERE asset_id=? AND version=? AND status='canary' AND confidence=65`, id, version)
	if err != nil {
		return nil, 503
	}
	if n, err := res.RowsAffected(); err != nil || n != 1 {
		return nil, 409
	}
	if err = trainerEvent(ctx, tx, id, version, "reviewed_retirement", "canary", "stale", 65, now, seal, baseline); err != nil || tx.Commit() != nil {
		return nil, 503
	}
	report["status"] = "stale"
	return report, 200
}
