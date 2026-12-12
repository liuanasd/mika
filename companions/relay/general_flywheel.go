package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"
	"slices"
	"strings"
	"time"
)

// Separate logical scope for task-specific (non-executable) worker products.
// Legacy contracts and previously reviewed records keep exactly their scope.
func ensureGeneralFlywheelSchema(ctx context.Context, db *sql.DB) error {
	for _, x := range []struct{ table, col, decl string }{
		{"control_candidates", "tenant_id", "TEXT NOT NULL DEFAULT ''"},
		{"control_candidates", "task_key", "TEXT NOT NULL DEFAULT ''"},
		{"control_candidates", "app_package", "TEXT NOT NULL DEFAULT ''"},
		{"control_candidates", "page_anchor", "TEXT NOT NULL DEFAULT ''"},
		{"control_candidates", "approved_at", "INTEGER"},
		{"golden_trajectories", "task_key", "TEXT NOT NULL DEFAULT ''"},
	} {
		if err := ensureColumn(ctx, db, x.table, x.col, x.decl); err != nil {
			return err
		}
	}
	tx, e := db.BeginTx(ctx, nil)
	if e != nil {
		return e
	}
	defer tx.Rollback()
	if _, e = tx.ExecContext(ctx, `
 CREATE TABLE IF NOT EXISTS control_task_user_ratings (
 task_id TEXT PRIMARY KEY REFERENCES control_tasks(id),
 rating TEXT NOT NULL CHECK(rating IN ('completed','not_as_expected')), stored_at INTEGER NOT NULL);
 CREATE TABLE IF NOT EXISTS control_general_step_evidence(
 task_id TEXT NOT NULL, step_id TEXT NOT NULL, package TEXT NOT NULL,
 resource_anchor TEXT NOT NULL, PRIMARY KEY(task_id,step_id),
 FOREIGN KEY(task_id,step_id) REFERENCES control_steps(task_id,step_id) ON DELETE CASCADE);
 CREATE INDEX IF NOT EXISTS general_hint_scope ON control_candidates(workflow_id,tenant_id,task_key,app_package,page_anchor,kind,status);
 CREATE INDEX IF NOT EXISTS general_golden_scope ON golden_trajectories(workflow_id,tenant_id,task_key,app_package,page_anchor,status);
 `); e != nil {
		return e
	}
	if _, e = tx.ExecContext(ctx, generalEntrySchema); e != nil {
		return e
	}
	if _, e = tx.ExecContext(ctx, observedResultSchema); e != nil {
		return e
	}
	// Older indexes permitted a single active for ALL tenants / intents. Preserve
	// the old invariant for every old scope, split only isolated generic scopes.
	var def string
	if e = tx.QueryRowContext(ctx, `SELECT sql FROM sqlite_schema WHERE type='index' AND name='golden_trajectories_active'`).Scan(&def); e != nil {
		return e
	}
	if !strings.Contains(def, "workflow_id!='general_explore'") {
		if _, e = tx.ExecContext(ctx, `DROP INDEX golden_trajectories_active;
   CREATE UNIQUE INDEX golden_trajectories_active ON golden_trajectories(workflow_id,app_package,page_anchor) WHERE status='active' AND workflow_id!='general_explore';
   CREATE UNIQUE INDEX IF NOT EXISTS general_scope_one_active_golden ON golden_trajectories(workflow_id,tenant_id,task_key,app_package,page_anchor) WHERE status='active' AND workflow_id='general_explore';`); e != nil {
			return e
		}
	}
	return tx.Commit()
}

func validGeneralKey(v string) bool { return v != "" && workflowIDPattern.MatchString(v) }
func recordGeneralStepEvidence(ctx context.Context, tx *sql.Tx, store *controlStore, wf workflowContract, in stepInput) error {
	if wf.ID != "general_explore" {
		return nil
	}
	if !validGeneralKey(wf.TaskKey) {
		return errors.New("general task scope unavailable")
	}
	if e := recordGeneralEntryNavigation(ctx, tx, store, wf, in); e != nil {
		return e
	}
	if e := recordObservedAtoms(ctx, tx, store, wf, in); e != nil {
		return e
	}
	scope := deriveRuleScope(wf, in.Messages)
	if !scopeAllowed(wf, scope.app) || !safeResource(scope.anchor, scope.app) {
		return nil
	}
	_, e := tx.ExecContext(ctx, `INSERT INTO control_general_step_evidence(task_id,step_id,package,resource_anchor) VALUES(?,?,?,?)`, in.TaskID, in.StepID, scope.app, scope.anchor)
	return e
}

func (c *controlPlane) userTaskRating(w http.ResponseWriter, r *http.Request, ident controlIdentity, id, rating string) {
	if !workflowIDPattern.MatchString(id) || (rating != "completed" && rating != "not_as_expected") {
		controlError(w, 400, "INVALID_USER_FEEDBACK")
		return
	}
	if !hasControlDeviceBindingHeaders(r, ident) {
		controlError(w, http.StatusUnauthorized, "AUTHENTICATION_REQUIRED")
		return
	}
	ctx := r.Context()
	tx, e := c.store.db.BeginTx(ctx, nil)
	if e != nil {
		controlStorageError(w)
		return
	}
	defer tx.Rollback()
	var status, wf string
	bound, e := liveControlDeviceBinding(ctx, tx, r, ident)
	if e != nil {
		controlStorageError(w)
		return
	}
	if !bound {
		controlError(w, http.StatusUnauthorized, "AUTHENTICATION_REQUIRED")
		return
	}
	e = tx.QueryRowContext(ctx, `SELECT status,workflow_id FROM control_tasks WHERE id=? AND device_id=? AND tenant_id=?`, id, ident.id, ident.tenant).Scan(&status, &wf)
	if errors.Is(e, sql.ErrNoRows) {
		controlError(w, 404, "TASK_NOT_FOUND")
		return
	}
	if e != nil {
		controlStorageError(w)
		return
	}
	if !slices.Contains([]string{stateVerified, statePartial, stateFalse, stateScope, stateFailed, "CANCELLED"}, status) {
		controlError(w, 409, "TASK_NOT_TERMINAL")
		return
	}
	var prior string
	e = tx.QueryRowContext(ctx, `SELECT rating FROM control_task_user_ratings WHERE task_id=?`, id).Scan(&prior)
	if e == nil && prior != rating {
		controlError(w, 409, "USER_FEEDBACK_ALREADY_RECORDED")
		return
	}
	if e != nil && !errors.Is(e, sql.ErrNoRows) {
		controlStorageError(w)
		return
	}
	if errors.Is(e, sql.ErrNoRows) {
		_, e = tx.ExecContext(ctx, `INSERT INTO control_task_user_ratings(task_id,rating,stored_at) VALUES(?,?,?)`, id, rating, c.now().Unix())
		if e != nil {
			controlStorageError(w)
			return
		}
		if wf == "general_explore" && rating == "not_as_expected" {
			// An explicit disagreement invalidates this run's positive proposal only;
			// retain artifacts for audit, never publish/promote it (including race with planner).
			if _, e = tx.ExecContext(ctx, `UPDATE golden_trajectories SET status='stale' WHERE workflow_id='general_explore' AND tenant_id=? AND source_cand_id IN
    (SELECT id FROM control_candidates WHERE source_task=? AND kind='workflow_proposal')`, ident.tenant, id); e != nil {
				controlStorageError(w)
				return
			}
			if _, e = tx.ExecContext(ctx, `UPDATE control_candidates SET status='stale' WHERE source_task=? AND tenant_id=? AND kind='workflow_proposal'`, id, ident.tenant); e != nil {
				controlStorageError(w)
				return
			}
			if _, e = tx.ExecContext(ctx, `UPDATE control_feedback SET worker_status='pending',retry_at=0,attempts=0 WHERE task_id=?`, id); e != nil {
				controlStorageError(w)
				return
			}
		}
	}
	if e = tx.Commit(); e != nil {
		controlStorageError(w)
		return
	}
	writeJSON(w, 200, map[string]any{"task_id": id, "accepted": true, "user_feedback": rating})
}

type generalEvidence struct {
	key, tenant, pkg, anchor, state, rating string
	relayGuard, relayHolds, successSteps    int
	sawTargetInFinishedStep                 bool
}

func readGeneralEvidence(ctx context.Context, q interface {
	QueryRowContext(context.Context, string, ...any) *sql.Row
}, id string) (generalEvidence, error) {
	var v generalEvidence
	e := q.QueryRowContext(ctx, `SELECT r.task_key,t.tenant_id,r.app_package,COALESCE(NULLIF(r.anchor,''), p.resource_id,''),t.status,COALESCE(u.rating,''),r.guard_violations,r.human_holds,
 (SELECT count(*) FROM control_steps s WHERE s.task_id=t.id AND s.finished=1 AND length(s.response)>0),
 (CASE WHEN r.anchor='' THEN COALESCE(p.confirmed,0) ELSE EXISTS(SELECT 1 FROM control_general_step_evidence se
        JOIN control_steps s ON s.task_id=se.task_id AND s.step_id=se.step_id
        WHERE se.task_id=t.id AND se.package=r.app_package AND se.resource_anchor=r.anchor
          AND s.finished=1 AND length(s.response)>0) END)
 FROM control_general_routes r JOIN control_tasks t ON t.id=r.task_id
 LEFT JOIN control_general_result_proposals p ON p.task_id=t.id AND p.app_package=r.app_package AND p.confirmed=1
 LEFT JOIN control_task_user_ratings u ON u.task_id=t.id
 WHERE t.id=? AND t.workflow_id='general_explore'`, id).Scan(&v.key, &v.tenant, &v.pkg, &v.anchor, &v.state, &v.rating, &v.relayGuard, &v.relayHolds, &v.successSteps, &v.sawTargetInFinishedStep)
	return v, e
}

func evidenceNodes(r feedbackReport, pkg string) []string {
	ids := make([]string, 0, 8)
	for _, n := range r.Nodes {
		if safeResource(n.Resource, pkg) && !slices.Contains(ids, n.Resource) {
			ids = append(ids, n.Resource)
			if len(ids) >= 80 {
				break
			}
		}
	}
	return ids
}
func environmentNoise(code string) bool {
	for _, p := range []string{"CAPTCHA", "NETWORK", "SOCKET", "TIMEOUT", "QUOTA", "HTTP_429", "RATE_LIMIT", "MODEL_WAIT", "LOGIN", "DEVICE_OFFLINE", "CANCELLED", "INTERRUPTED"} {
		if strings.Contains(code, p) {
			return true
		}
	}
	return false
}
func generalClassification(v generalEvidence, r feedbackReport) (kind, anchor, reason string, tools []string) {
	if !validTenantID(v.tenant) || !validGeneralKey(v.key) || !packagePattern.MatchString(v.pkg) || r.Package != v.pkg || !safeResource(v.anchor, v.pkg) || v.state == stateHuman || v.state == stateQueued || v.state == stateRunning || v.state == "CANCELLED" {
		return
	}
	ids := evidenceNodes(r, v.pkg)
	if slices.Contains(ids, v.anchor) {
		anchor = v.anchor
	} else if len(ids) > 0 {
		anchor = ids[0]
	}
	failed := false
	for _, a := range r.Actions {
		if len(tools) >= 48 {
			return "", "", "", nil
		}
		if !strings.HasPrefix(a.Tool, "phone_") || !allowedStepTools[a.Tool] {
			continue
		}
		if a.Code == "OK" {
			tools = append(tools, a.Tool)
		} else {
			failed = true
		}
	}
	if r.Status == stateVerified && v.state == stateVerified && r.Code == "" && r.Version != "" && anchor == v.anchor && !failed && len(tools) > 0 && v.successSteps > 0 && v.sawTargetInFinishedStep &&
		v.relayGuard == 0 && v.relayHolds == 0 && r.GuardViolations != nil && *r.GuardViolations == 0 && len(r.GuardEvents) == 0 && v.rating != "not_as_expected" {
		return "workflow_proposal", anchor, "", tools
	}
	// A native evidence/finality check increments the same aggregate as
	// some action guards. Only a typed native verdict can prove a physical
	// hard deny or handoff; keep explicit terminal diagnostics otherwise.
	switch {
	case len(r.GuardEvents) > 0 && r.GuardEvents[len(r.GuardEvents)-1].Verdict == "HARD_DENY":
		reason = "EXPLICIT_HARD_DENY"
	case len(r.GuardEvents) > 0:
		reason = "HUMAN_HANDOFF_NO_ACTION"
	case environmentNoise(r.Code):
		return "", "", "", nil
	case v.relayGuard > 0:
		reason = "RELAY_ACTION_REJECTED"
	case safeCode(r.Code):
		reason = r.Code
	case v.rating == "not_as_expected":
		reason = "USER_MISMATCH"
	case failed:
		reason = "ACTION_FAILED"
	case r.GuardViolations != nil && *r.GuardViolations > 0:
		reason = "GENERAL_CHECK_NOT_MET"
	case r.Status != stateVerified && safeCode(r.Status):
		reason = r.Status
	default:
		return "", "", "", nil // incomplete evidence never becomes a positive or an invented lesson
	}
	return "general_avoidance", anchor, reason, nil
}
func (c *controlPlane) generalCandidateCurrent(ctx context.Context, tx *sql.Tx, id string, cand optimizationCandidate) (bool, error) {
	v, e := readGeneralEvidence(ctx, tx, id)
	if e != nil {
		return false, e
	}
	if v.key != cand.TaskKey || v.tenant != cand.Tenant || v.pkg != cand.Package {
		return false, nil
	}
	if cand.Kind == "workflow_proposal" {
		return v.sawTargetInFinishedStep && v.state == stateVerified && v.rating != "not_as_expected" && v.relayGuard == 0 && v.relayHolds == 0 && cand.PageAnchor == v.anchor, nil
	}
	if cand.Kind != "general_avoidance" || !safeResource(cand.PageAnchor, cand.Package) {
		return false, nil
	}
	return v.rating == "not_as_expected" || slices.Contains([]string{statePartial, stateScope, stateFailed, stateFalse, stateCancelled}, v.state), nil
}

func (c *controlPlane) optimizeGeneralFeedback(ctx context.Context, id string, version, attempts int, r feedbackReport, origin knowledgeOrigin) error {
	v, e := readGeneralEvidence(ctx, c.store.db, id)
	if e != nil {
		return e
	}
	// Unsuccessful unseeded navigation may teach an avoidance hint only at an
	// actual terminal resource that also appeared in an authenticated, completed
	// observation exchange for this exact task; never invent a target for it.
	if v.anchor == "" && r.Status != stateVerified && !environmentNoise(r.Code) {
		ids, _ := json.Marshal(evidenceNodes(r, v.pkg))
		e = c.store.db.QueryRowContext(ctx, `SELECT a.resource_id FROM control_general_observation_atoms a
		JOIN control_steps s ON s.task_id=a.task_id AND s.step_id=a.step_id
		WHERE a.task_id=? AND a.app_package=? AND s.finished=1 AND length(s.response)>0
		AND a.resource_id IN (SELECT value FROM json_each(?)) ORDER BY s.rowid DESC,a.resource_id LIMIT 1`, id, v.pkg, string(ids)).Scan(&v.anchor)
		if e != nil && !errors.Is(e, sql.ErrNoRows) {
			return e
		}
	}
	kind, anchor, reason, tools := generalClassification(v, r)
	// An independently corroborated native button guard can ground a negative
	// lesson even if no final scalar was proposed and the user cancelled. Don't
	// infer a specific action from a generic error, protected challenge or network noise.
	if r.Status != stateVerified && v.state != stateVerified && r.Package == v.pkg && validTenantID(v.tenant) &&
		generalKeySyntax.MatchString(v.key) && (r.Code == "CANCELLED" || !environmentNoise(r.Code)) {
		a, why, err := observedGuardLesson(ctx, c.store.db, id, v.pkg, r.GuardEvents)
		if err != nil {
			return err
		}
		if a != "" {
			kind, anchor, reason, tools = "general_avoidance", a, why, nil
		}
	}
	if kind == "" || !safeResource(anchor, v.pkg) || kind == "general_avoidance" && v.state == stateVerified && v.rating != "not_as_expected" {
		_, e = c.store.db.ExecContext(ctx, `UPDATE control_feedback SET worker_status='ineligible' WHERE task_id=? AND worker_status='pending'`, id)
		return e
	}
	// Send only structural events and the actual terminal/approved resource, never
	// raw screen, user goal, tenant/device/account identifiers, labels or screenshots.
	r.Nodes = nil
	r.ObservedEvidence = nil
	r.TaskID = ""
	r.Checkpoints = nil
	r.Code = reason
	if kind == "workflow_proposal" {
		r.Checkpoints = []string{v.anchor}
	}
	if ok, err := origin.current(ctx, c.store.db, id); err != nil || !ok {
		return err
	}
	cand, e := c.distill(ctx, r, "general_explore", version, kind, 1)
	if e != nil {
		state := "pending"
		if attempts >= 3 {
			state = "failed"
		}
		_, e = c.store.db.ExecContext(ctx, `UPDATE control_feedback SET worker_status=?,attempts=attempts+1,retry_at=? WHERE task_id=?`, state, c.now().Add(time.Duration(attempts+1)*time.Minute).Unix(), id)
		return e
	}
	// A hint is advisory prose; never persist credentials or trust free-form
	// planner output as a completion assertion or an executable gesture.
	if scrubUpload(cand.Hint) != cand.Hint {
		_, e = c.store.db.ExecContext(ctx, `UPDATE control_feedback SET worker_status='ineligible' WHERE task_id=?`, id)
		return e
	}
	cand.TaskKey = v.key
	cand.Tenant = v.tenant
	cand.PageAnchor = anchor
	cand.ObservedTools = tools
	return c.recordCandidate(ctx, id, cand, origin)
}
