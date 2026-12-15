package main

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"database/sql"
	"encoding/json"
	"slices"
	"strings"
)

// An explicit operator experiment, not a default penalty on unsuccessful
// sessions. Only short observation/back navigation and a verified native
// readback can be a control. Never execute or replay a baseline action.
type strategyTrial struct {
	Arm                int64
	Route, Pages, Stop string
	Frame, Seal        string
	Count              int
}

func (c *controlPlane) trialConfig(r *planV2Routes, prompt string) string {
	if r == nil {
		return ""
	}
	a, b := r.primary, r.backup
	if a.name == "" || b.name == "" || strings.EqualFold(a.name, b.name) || a.backendID == "" || b.backendID == "" || a.modelID == "" || b.modelID == "" ||
		strings.EqualFold(a.backendID, b.backendID) || strings.EqualFold(a.modelID, b.modelID) {
		return ""
	}
	profile := func(p planV2Capabilities) []any {
		return []any{p.name, p.backendID, p.modelID, p.window, p.output, p.emptyRetryOutput, p.emptyRetryEffort, p.jsonObject, p.completionOnly, p.reasoning, p.vision}
	}
	return c.planV2MAC("trainer-trial-pins-v1", profile(a), profile(b), prompt)
}

func (c *controlPlane) currentTrialConfig() string {
	if c.upstream == nil || c.upstream.gateway == nil {
		return ""
	}
	g := c.upstream.gateway
	// Hot reload may legitimately keep a previous good profile after a
	// bad edit. It may not silently authorize a new penalty on that basis.
	body, err := readPlanV2Gateway(g.path)
	if err != nil {
		return ""
	}
	defer clear(body)
	g.mu.Lock()
	defer g.mu.Unlock()
	if !g.external || g.state != "active" || g.hash != sha256.Sum256(body) || (g.promptState != "defaults" && g.promptState != "active") {
		return ""
	}
	return c.trialConfig(g.live, g.currentPrompt().System)
}

func (c *controlPlane) trialControl(t *planV2Trace) string {
	if !validDigest(t.PageMAC) || len(t.Steps) < 3 || len(t.Steps) > 5 || len(t.PageHistory) != len(t.Steps) || t.Unchanged || t.PagePeriod != 0 ||
		t.PageMAC != t.PageHistory[len(t.PageHistory)-1] || t.Steps[0].ActionType != "open_app" || t.Steps[len(t.Steps)-1].ActionType != "finish" {
		return ""
	}
	// History contains only keyed page digests. Its last decision is a fresh
	// non-repeated page, so an adaptive control did not swap the final route.
	var chain string
	for i := 1; i < len(t.Steps); i++ {
		if !validDigest(t.PageHistory[i]) {
			return ""
		}
		action := t.Steps[i].ActionType
		if i == len(t.Steps)-1 {
			action = "back"
		} else if action != "observe" && action != "wait" && action != "back" {
			return ""
		}
		chain = c.planV2MAC("trainer-trial-page-v1", chain, t.PageHistory[i], action)
	}
	return c.planV2MAC("trainer-trial-page-v1", chain, t.PageMAC, "fail")
}

func trialAuthority(key []byte, base strategyReviewAsset, before strategyReviewProof, candidate strategyReviewAsset, when int64, route string) string {
	return strategyReviewMAC(key, "auto-back-v1", base, before, candidate.trainerAsset, candidate.Published, when, route)
}

// Only a live arm for this asset/actor can provide a comparison. Keep the
// control task ID request-local. Snapshot the action witness, not UI data.
func (c *controlPlane) trialReference(ctx context.Context, tx *sql.Tx, run *planV2Run) {
	t := &run.Trace
	if len(t.TrainerHits) != 1 || t.TrainerContext == nil || t.Revision != 1 || run.Step > 6 || !t.Durable || t.HadHold || t.Guarded || t.Unresolved != 0 {
		return
	}
	h := &t.TrainerHits[0]
	if h.Kind != "strategies" || h.Route != "backup" || h.Status != "canary" || h.Version < 2 || h.MaxSteps != 0 || run.Step > 1 && h.Trial == nil {
		return
	}
	var id string
	var event int64
	err := tx.QueryRowContext(ctx, `SELECT r.task_id,e.id FROM control_trainer_events e
 JOIN control_trainer_runs r ON r.asset_id=e.asset_id AND r.version=e.related_version AND r.kind='strategies'
 JOIN control_plan_v2 p ON p.task_id=r.task_id AND p.invalidated=0
 WHERE e.id=(SELECT id FROM control_trainer_events WHERE asset_id=? AND version=? ORDER BY id DESC LIMIT 1)
 AND e.operation='strategy_armed' AND e.recorded_at<? AND e.recorded_at>?
 AND r.hit=1 AND r.outcome='VERIFIED_DONE' AND r.tenant_id=? AND r.device_id=? AND r.signing_digest=? AND r.rom_family=? AND r.android_api=?
 AND r.package_name=? AND r.app_version=? AND json_extract(p.trace_json,'$.TaskKey')=? ORDER BY r.rowid DESC LIMIT 1`,
		h.ID, h.Version, run.Created, c.now().Unix()-86400, h.Tenant, h.Device, h.Signer, h.ROM, h.AndroidAPI, h.Package, h.AppVersion, t.TaskKey).Scan(&id, &event)
	if err != nil {
		return
	}
	if run.Step == 1 {
		h.Trial = &strategyTrial{Arm: event}
	}
	if h.Trial != nil && h.Trial.Arm == event {
		h.trialReference = id
	}
}

// Single observation-only call after validated proposal selection. A route
// name is not an identity. Require the response to confirm every pinned swap.
func (c *controlPlane) noteStrategyTrial(in *planV2Input, run *planV2Run, physical modelRequest, response modelResponse, a planV2Action, round int, vision bool) {
	if len(run.Trace.TrainerHits) != 1 {
		return
	}
	h := &run.Trace.TrainerHits[0]
	w := h.Trial
	if w == nil {
		return
	}
	h.Trial = nil
	r := run.ordinaryRoutes
	if h.trialReference == "" || r == nil || physical.Model != r.backup.name || response.researchOrigin != researchIdentity(r.backup.modelID) ||
		run.Hint == "" || round != 0 || vision || in.visual() || in.ResumeOf != "" || in.ResumeHeld || in.RevisionNote != "" || len(in.Apps) != 1 ||
		in.Step != w.Count+1 || run.Offered == nil || len(run.Offered.Controls) != len(in.Controls) ||
		len(response.Choices) != 1 || response.Choices[0].Finish != "stop" {
		return
	}
	config := c.trialConfig(r, physical.plannerPrompt)
	if config == "" || w.Count > 0 && w.Route != config {
		return
	}
	switch {
	case in.Step == 1:
		if a.Type != "open_app" || a.Package != h.Package || h.RoutedAction != run.Pending.ID {
			return
		}
	default:
		if in.Package != h.Package || in.Version != h.AppVersion || !slices.Contains(in.Capabilities, "finish") || len(in.Controls) == 0 ||
			(a.Type != "back" && a.Type != "observe" && a.Type != "wait" && a.Type != "fail") {
			return
		}
		if a.Type == "fail" {
			var raw string
			var literal struct {
				Reason string `json:"reason"`
			}
			// Missing reason defaults to NO_SAFE_PATH in the wire decoder; such
			// a default, refusal, or missing capability is not a negative sample.
			if a.Reason != "NO_SAFE_PATH" || json.Unmarshal(response.Choices[0].Message.Content, &raw) != nil ||
				json.Unmarshal([]byte(raw), &literal) != nil || literal.Reason != a.Reason {
				return
			}
			w.Stop = run.Pending.ID
			w.Frame = c.planV2MAC("trainer-trial-stop-v1", w.Arm, in.FrameID)
		}
		// Re-key this live observation under the control task ID for an exact
		// comparison to its existing page-v2 history. No cross-task raw labels.
		view := *in
		view.TaskID = h.trialReference
		var scratch planV2Trace
		c.markPlanV2Progress(&view, &scratch)
		w.Pages = c.planV2MAC("trainer-trial-page-v1", w.Pages, scratch.PageMAC, a.Type)
	}
	w.Count++
	w.Route = config
	if w.Stop != "" {
		w.Seal = c.sealTrial(&run.Trace, *h, w, run.Trace.Steps)
	}
	h.Trial = w
}

// Seal the actual routed observation sequence and its issued actions, so
// subsequent reads cannot splice partial proof across tasks or policies.
func (c *controlPlane) sealTrial(t *planV2Trace, h trainerHit, w *strategyTrial, prefix []planV2TraceStep) string {
	return c.planV2MAC("trainer-trial-receipt-v1", t.TaskID, c.trainerScopeBinding(t, h.ROM, h.AndroidAPI), h.ID, h.Version,
		h.RoutedAction, w.Arm, w.Count, w.Frame, w.Route, w.Pages, w.Stop, t.PageHistory, prefix)
}

func (c *controlPlane) adverseTrial(t *planV2Trace, h trainerHit, control strategyReviewProof, arm int64, config string) bool {
	n := len(t.Steps)
	if n < 4 || n != control.Calls+1 || n != len(t.PageHistory) || n > 6 || !t.Unchanged || !validDigest(t.PageMAC) ||
		t.PageHistory[n-1] != t.PageMAC || t.PageHistory[n-2] != t.PageMAC || t.PagePeriod != 0 || t.State != stateFailed || t.FailureCode != "FAILED" ||
		t.TrainerContext == nil || !t.TrainerContext.Advised || len(t.TrainerHits) != 1 || !h.matchesTerminal(t) ||
		h.Kind != "strategies" || h.Status != "canary" || h.Route != "backup" || h.MaxSteps != 0 || t.BurstExecuted || t.BurstBroken || t.BurstRoute != nil ||
		len(t.Web) != 0 || t.TrainerLimitStop != "" || c.trainerScopeBinding(t, h.ROM, h.AndroidAPI) != control.Scope || !cleanTrialCalls(t) {
		return false
	}
	edge, stop := t.Steps[n-2], t.Steps[n-1]
	w := h.Trial
	if w == nil || w.Arm != arm || w.Count != n || w.Route != config || w.Pages != control.Control || w.Stop != stop.EvidenceID || !validDigest(w.Frame) || !hmac.Equal([]byte(w.Seal), []byte(c.sealTrial(t, h, w, t.Steps[:n-1]))) ||
		edge.EvidenceID != h.RoutedAction || edge.ActionType != "back" || edge.Result != "NO_CHANGE" || edge.ReasonSource != "device_reported" || edge.Reason != "NO_EFFECT" ||
		stop.ActionType != "fail" || stop.Result != "FAILED" || stop.ReasonSource != "device_reported" || stop.Reason != "NO_PATH" {
		return false
	}
	for i, s := range t.Steps[:n-2] {
		if s.Result != "APPLIED" || s.Reason != "" || (i == 0 && s.ActionType != "open_app") || (i > 0 && s.ActionType != "observe" && s.ActionType != "wait" && s.ActionType != "back") {
			return false
		}
	}
	return true
}

type trialDecision struct {
	Exposure bool
	Rollback string
	Baseline int
}

// Re-check independent terminal sessions, not a mutable or reported counter.
// Any incomplete evidence fails closed. Called inside the receipt savepoint.
func (c *controlPlane) decideTrial(ctx context.Context, tx *sql.Tx, t *planV2Trace, h trainerHit, at int64) trialDecision {
	var none trialDecision
	if at <= 0 || h.Trial == nil || h.Trial.Stop == "" || t.State != stateFailed || h.Status != "canary" || h.Kind != "strategies" {
		return none
	}
	current, err := readStrategyReviewAsset(ctx, tx, h.ID, h.Version, "canary")
	if err != nil || current.LastEvent != h.Trial.Arm || current.Score != 60 || current.LastOperation != "strategy_armed" {
		return none
	}
	var bound, start int64
	var signature, controlID string
	var baseline int
	err = tx.QueryRowContext(ctx, `SELECT e.recorded_at,e.related_id,e.related_version,t.created_at,r.task_id FROM control_trainer_events e
 JOIN control_tasks t ON t.id=? JOIN control_trainer_runs r ON r.asset_id=e.asset_id AND r.version=e.related_version AND r.kind='strategies'
 WHERE e.id=? AND r.tenant_id=? AND r.device_id=? AND r.signing_digest=? AND r.rom_family=? AND r.android_api=?
 AND r.hit=1 AND r.outcome='VERIFIED_DONE' ORDER BY r.rowid DESC LIMIT 1`, t.TaskID, h.Trial.Arm, h.Tenant, h.Device, h.Signer, h.ROM, h.AndroidAPI).Scan(&bound, &signature, &baseline, &start, &controlID)
	if err != nil || start <= bound || start > at || at-bound >= 86400 || at > c.now().Unix() {
		return none
	}
	base, err := readStrategyReviewAsset(ctx, tx, h.ID, baseline, "active")
	if err != nil {
		return none
	}
	before, err := c.strategyReviewProof(ctx, tx, base, controlID, "active")
	if err != nil || !validDigest(before.Control) {
		return none
	}
	route := c.currentTrialConfig()
	if route == "" || !c.adverseTrial(t, h, before, h.Trial.Arm, route) {
		return none
	}
	raw, err := readPlanV2Gateway(c.trainerTokenFile)
	defer clear(raw)
	key := bytes.TrimSuffix(raw, []byte("\n"))
	if err != nil || !trainerBearerPattern.Match(key) || !hmac.Equal([]byte(signature), []byte(trialAuthority(key, base, before, current, bound, route))) {
		return none
	}
	type sample struct {
		id, trace string
		started   int64
	}
	rows, err := tx.QueryContext(ctx, `SELECT r.task_id,CASE WHEN length(p.trace_json)<=32768 AND p.invalidated=0 AND r.outcome=p.state AND r.hit=1 AND r.regression=0 AND r.outcome='FAILED'
 AND t.device_id=r.device_id AND t.tenant_id=r.tenant_id AND r.package_name=? AND r.app_version=? THEN p.trace_json END,t.created_at
 FROM control_trainer_runs r JOIN control_plan_v2 p ON p.task_id=r.task_id JOIN control_tasks t ON t.id=r.task_id
 WHERE r.asset_id=? AND r.version=? AND r.kind='strategies' AND r.tenant_id=? AND r.device_id=? AND r.signing_digest=? AND r.rom_family=?
 AND r.android_api=? ORDER BY r.rowid DESC LIMIT 2`, h.Package, h.AppVersion, h.ID, h.Version, h.Tenant, h.Device, h.Signer, h.ROM, h.AndroidAPI)
	if err != nil {
		return none
	}
	var previous []sample
	for rows.Next() {
		var s sample
		if rows.Scan(&s.id, &s.trace, &s.started) != nil {
			rows.Close()
			return none
		}
		previous = append(previous, s)
	}
	if rows.Close() != nil || rows.Err() != nil {
		return none
	}
	if len(previous) < 2 {
		return trialDecision{Exposure: true}
	}
	seen := map[string]bool{t.TaskID: true, h.RoutedAction: true, h.Trial.Stop: true, h.Trial.Frame: true}
	var proofs []string
	for _, s := range previous {
		var older planV2Trace
		if seen[s.id] || s.started <= bound || json.Unmarshal([]byte(s.trace), &older) != nil || older.TaskID != s.id || len(older.TrainerHits) != 1 {
			return none
		}
		hit := older.TrainerHits[0]
		if hit.ID != h.ID || hit.Version != h.Version || !c.adverseTrial(&older, hit, before, h.Trial.Arm, route) || seen[hit.RoutedAction] || seen[hit.Trial.Stop] || seen[hit.Trial.Frame] ||
			!trainerLive(ctx, tx, hit) || !c.trainerConsent(ctx, tx, &older, "distill") || !c.trainerConsent(ctx, tx, &older, "private_reuse") {
			return none
		}
		terminal := trainerTerminalAt(ctx, tx, &older, "device_terminal_feedback")
		if terminal < s.started || terminal >= start {
			return none
		}
		start = s.started
		seen[s.id], seen[hit.RoutedAction], seen[hit.Trial.Stop], seen[hit.Trial.Frame] = true, true, true, true
		proofs = append(proofs, digest(s.trace))
	}
	// One conservative penalty for three independently re-proven receipts.
	return trialDecision{true, strategyReviewMAC(key, "auto-rollback-v1", signature, h.Trial.Arm, proofs, t.TaskID, h.Trial.Seal), baseline}
}

func (c *controlPlane) latestTrialControl(ctx context.Context, tx *sql.Tx, task, id string, version int) bool {
	var latest string
	err := tx.QueryRowContext(ctx, `SELECT r.task_id FROM control_trainer_runs t JOIN control_trainer_runs r ON
 r.tenant_id=t.tenant_id AND r.device_id=t.device_id AND r.signing_digest=t.signing_digest AND r.rom_family=t.rom_family AND r.android_api=t.android_api
 WHERE t.task_id=? AND t.kind='strategies' AND r.asset_id=? AND r.version=? AND r.kind=t.kind AND r.hit=1 AND r.outcome='VERIFIED_DONE'
 ORDER BY r.rowid DESC LIMIT 1`, task, id, version).Scan(&latest)
	return err == nil && latest == task
}
