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

// One ownership ledger across all transports. The extra row cannot
// create a second dispatch source, and its claims cannot be replayed via v1.
// No response body is cached: server retries must not duplicate side effects.
const planV2Schema = `
CREATE TABLE IF NOT EXISTS control_plan_v2 (
 task_id TEXT PRIMARY KEY REFERENCES control_tasks(id),
 trace_json TEXT NOT NULL CHECK(json_valid(trace_json)),
 state TEXT NOT NULL,
 step_no INTEGER NOT NULL CHECK(step_no BETWEEN 0 AND 15),
 pending_json TEXT NOT NULL CHECK(json_valid(pending_json)),
 binding_hash TEXT NOT NULL CHECK(length(binding_hash)=64),
 invalidated INTEGER NOT NULL DEFAULT 0 CHECK(invalidated IN(0,1))
);
CREATE TABLE IF NOT EXISTS control_plan_v2_cancel (
 stop_digest TEXT PRIMARY KEY, until_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS plan_v2_cancel_time ON control_plan_v2_cancel(until_at);
CREATE TRIGGER IF NOT EXISTS control_plan_v2_rotate_device
 AFTER UPDATE OF token_hash,fingerprint_hash,revoked,user_id,tenant_id ON control_devices
 WHEN OLD.token_hash IS NOT NEW.token_hash OR OLD.fingerprint_hash IS NOT NEW.fingerprint_hash
  OR OLD.revoked IS NOT NEW.revoked OR OLD.user_id IS NOT NEW.user_id OR OLD.tenant_id IS NOT NEW.tenant_id
 BEGIN UPDATE control_plan_v2 SET invalidated=1 WHERE task_id IN
  (SELECT id FROM control_tasks WHERE device_id=OLD.id); END;
CREATE TRIGGER IF NOT EXISTS control_plan_v2_rotate_tenant
 AFTER UPDATE OF tenant_id ON control_users WHEN OLD.tenant_id IS NOT NEW.tenant_id
 BEGIN UPDATE control_plan_v2 SET invalidated=1 WHERE task_id IN
  (SELECT t.id FROM control_tasks t JOIN control_devices d ON d.id=t.device_id WHERE d.user_id=OLD.id); END;
CREATE TRIGGER IF NOT EXISTS control_plan_v2_task_fence
 AFTER UPDATE OF device_id,tenant_id,request_hash,workflow_id,workflow_version,claim_id,claimed_at ON control_tasks
 WHEN OLD.device_id IS NOT NEW.device_id OR OLD.tenant_id IS NOT NEW.tenant_id
  OR OLD.request_hash IS NOT NEW.request_hash OR OLD.workflow_id IS NOT NEW.workflow_id
  OR OLD.workflow_version IS NOT NEW.workflow_version OR OLD.claim_id IS NOT NEW.claim_id
  OR OLD.claimed_at IS NOT NEW.claimed_at
 BEGIN UPDATE control_plan_v2 SET invalidated=1 WHERE task_id=OLD.id; END;
` + planV2SessionSchema + trainerSchema + experienceSchema

// The prior screenshot/tree is not retained. A keyed digest of the app/UI
// object and value is sufficient to check the next independent device read.
type planV2Pending struct {
	FolderGoal                                             string            `json:",omitempty"`
	Checkpoint                                             *planV2Checkpoint `json:",omitempty"`
	RetiredFrames                                          []string          `json:",omitempty"`
	Checked                                                bool
	AdviceMAC                                              string
	ExternalSeedRelease                                    string `json:",omitempty"`
	AuditResource                                          string
	NavigationMAC                                          string `json:",omitempty"`
	CycleStop                                              bool   `json:",omitempty"`
	LocalOnly                                              bool   `json:",omitempty"` // pre-upgrade in-flight proposals only
	ID, Action, Resource, Role, Before, Proof, OpenPackage string
	IssuedAt                                               int64
	// Sanitized multi-turn step history kept ephemeral; only ProgressNote / TapXY persist.
	UserSummary    string `json:"-"`
	ThoughtSummary string `json:"-"`
	ActionSummary  string `json:"-"`
	ProgressNote   string `json:",omitempty"`
	TapX           int   `json:",omitempty"`
	TapY           int   `json:",omitempty"`
	HasTapXY       bool  `json:",omitempty"`
	HadImage       bool  `json:",omitempty"`
	WaitDurationMs int64 `json:",omitempty"`
}

func (p planV2Pending) requiresPreflight() bool {
	switch p.Action {
	case "open_app", "tap", "double_tap", "input_text", "scroll", "back", "home", "long_press", "swipe", "drag", "multi_touch", folderAction:
		return true
	}
	return false
}

type planV2Run struct {
	ordinaryRoutes *planV2Routes // request-local, only when a trainer strategy reordered routes
	Session        *planV2Session
	Trace          planV2Trace
	Pending        planV2Pending
	Step           int
	Created        int64
	Hint           string
	Offered        *planV2Input // transient model projection; never stored or reused
}

var errPlanV2Stale = planV2Error{http.StatusConflict, "PLAN_CHANGED_OR_EXPIRED"}
var errPlanV2Auth = planV2Error{http.StatusUnauthorized, "AUTHENTICATION_REQUIRED"}

func (c *controlPlane) planV2Binding(r *http.Request, id controlIdentity) string {
	return c.planV2MAC("binding", id.id, id.tenant, id.version, digest(bearer(r)), digest(r.Header.Get("X-Mika-Device-Fingerprint")))
}

// A legacy daemon must not preflight an issued step 16+ as step 15 after
// a rollback. Change the task's binding domain in the same transaction
// that reserves step 16. Both hashes are bound to the same live device.
func (c *controlPlane) planV2StepBinding(r *http.Request, id controlIdentity, step int) string {
	h := c.planV2Binding(r, id)
	if step > 15 {
		return c.planV2MAC("extended-binding", h)
	}
	return h
}

func (c *controlPlane) planV2Scope(in *planV2Input) string {
	if f := in.FolderV1; f != nil {
		if in.grouped() {
			return c.planV2MAC("saf-scope-subgoals-v1", in.TaskID, in.Goal, in.Package, in.Version, f.Root, f.Required)
		}
		return c.planV2MAC("saf-scope-v1", in.TaskID, in.Goal, in.Package, in.Version, f.Root, f.Required)
	}
	return c.planV2MAC("scope", in.TaskID, in.Goal, in.Apps)
}

func (c *controlPlane) planV2Bound(ctx context.Context, tx *sql.Tx, r *http.Request, id controlIdentity) error {
	ok, e := liveControlDeviceBinding(ctx, tx, r, id)
	if e != nil {
		return e
	}
	if !ok || len(c.redeemKey) == 0 {
		return errPlanV2Auth
	}
	return nil
}

func (c *controlPlane) startPlanV2(ctx context.Context, tx *sql.Tx, r *http.Request, id controlIdentity, in *planV2Input, run *planV2Run) error {
	now := c.now()
	if dispatchPaused(ctx, tx) {
		return planV2Error{503, "DISPATCH_PAUSED"}
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM control_plan_v2_cancel WHERE until_at<?`, now.Unix()); err != nil {
		return err
	}
	var stopped bool
	if err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM control_plan_v2_cancel WHERE stop_digest=?)`,
		c.planV2MAC("stop", id.tenant, id.id, in.TaskID)).Scan(&stopped); err != nil {
		return err
	}
	if stopped {
		return errPlanV2Stale
	}
	// Never reuse an active task as the next one, and never guess a successful
	// result when a device went away between issue and native acknowledgment.
	if _, err := tx.ExecContext(ctx, `UPDATE control_tasks SET status=CASE WHEN EXISTS(
  SELECT 1 FROM control_plan_v2 p WHERE p.task_id=control_tasks.id AND json_extract(p.pending_json,'$.Action') IN ('tap','double_tap','input_text','long_press','drag','multi_touch','saf_mkdir_v1') AND json_extract(p.pending_json,'$.Checked')=1)
  THEN 'UNKNOWN' ELSE 'FAILED' END,terminal_source='relay_claim_expiry',terminal_at=?
  WHERE device_id=? AND tenant_id=? AND status='RUNNING'
  AND EXISTS(SELECT 1 FROM control_plan_v2 p LEFT JOIN control_plan_v2_checkpoint d ON d.task_id=p.task_id
   WHERE p.task_id=control_tasks.id AND COALESCE(d.expires_at,claimed_at+?)<=?)`, now.Unix(), id.id, id.tenant, int64(planV2Deadline/time.Second), now.Unix()); err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx, expireQueuedSQL+" AND tenant_id=?", now.Unix(), id.id, now.Add(-15*time.Minute).Unix(), now.Add(-32*time.Minute).Unix(), id.tenant); err != nil {
		return err
	}
	var busy bool
	if err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM control_tasks WHERE device_id=? AND status IN('QUEUED','RUNNING','PAUSED_FOR_HUMAN'))`, id.id).Scan(&busy); err != nil {
		return err
	}
	if busy {
		return planV2Error{409, "DEVICE_BUSY"}
	}
	if err := ensureGeneralBase(ctx, tx, c.store, now.Unix()); err != nil {
		return err
	}
	// The inactive template satisfies the existing relational FK only. It is
	// never loaded, executed, used to choose an app or advertised to the handset.
	_, err := tx.ExecContext(ctx, `INSERT INTO control_tasks(id,device_id,tenant_id,request_id,request_hash,workflow_id,workflow_version,input,status,created_at,claimed_at,claim_id,quota_day)
  VALUES (?,?,?,?,?,?,2,'','RUNNING',?,?,?,?)`, in.TaskID, id.id, id.tenant, in.TaskID, c.planV2Scope(in), generalID, now.Unix(), now.Unix(), in.TaskID, "")
	if err != nil {
		return err
	}
	t := &run.Trace
	run.Created = now.Unix()
	t.TaskID = in.TaskID
	t.TenantID = id.tenant
	t.DeviceID = id.id
	t.Revision = 1
	t.StepLimit = planV2ConfiguredSteps()
	binding := c.planV2Binding(r, id)
	if in.GoalRevision == 1 {
		run.initializePlanV2Session(in, c.planV2Scope(in))
		binding = c.planV2SessionBinding(r, id)
	}
	t.Metrics = &planV2Metrics{Version: 1}
	t.State = stateRunning
	c.startExperience(ctx, tx, r, t)
	// Keep private consent and external aggregate evaluation disjoint even
	// if enrollment fails or a device withdraws part way through the run.
	t.ExternalSeedEligible = seedPublicDir != "" && !t.ExperienceV1 && !in.Learn && !in.Reuse
	if f := in.FolderV1; f != nil {
		t.disableAnonymousExperience()
		t.ExternalSeedEligible = false
		t.FolderV1 = &folderProgressV1{Root: f.Root, Required: f.Required}
		if in.grouped() {
			t.FolderV1.Batch = &folderBatch{Goals: slices.Clone(f.Goals)}
		}
	}
	t.TaskKey = "ge_" + c.planV2MAC("intent", id.tenant, normalizeAlias(in.Goal))[:24]
	t.AppPackage = in.Package
	t.AppVersion = in.Version
	t.PageAnchor = in.anchor()
	if a, ok := in.foregroundApp(); ok {
		t.SigningDigest = a.Signer
	}
	if len(in.Apps) == 1 {
		app := in.Apps[0]
		t.EntryPackage = app.Package
		t.EntrySigningDigest = app.Signer
		t.EntryVersion = app.Version
		t.EntryAnchor = app.Package
	}
	_, denials := explicitGeneralDenials(normalizeAlias(in.Goal))
	forbidJSON, _ := json.Marshal(denials)
	if _, err = tx.ExecContext(ctx, `INSERT INTO control_general_routes(task_id,task_key,app_package,anchor,action,forbid_json)
  VALUES(?,?,?,'','native_plan_v2',?)`, t.TaskID, t.TaskKey, t.EntryPackage, string(forbidJSON)); err != nil {
		return err
	}
	traceJSON, _ := json.Marshal(t)
	if _, err = tx.ExecContext(ctx, `INSERT INTO control_plan_v2(task_id,trace_json,state,step_no,pending_json,binding_hash)
  VALUES(?,?,'RUNNING',0,'{}',?)`, t.TaskID, string(traceJSON), binding); err != nil {
		return err
	}
	// Failure of the optional signed learning enrollment never manufactures
	// consent, and never prevents the cold route from planning a fresh task.
	if !t.ExperienceV1 && len(in.Apps) == 1 && (in.Learn || in.Reuse) {
		if _, err = tx.ExecContext(ctx, "SAVEPOINT v2_consent"); err != nil {
			return err
		}
		t.LearningAllowed = in.Learn
		t.LearningEpoch = in.Epoch
		t.ReuseAllowed = in.Reuse
		if e := planV2Consent(ctx, tx, c, r, id, t, digest(strings.TrimSpace(in.Goal))); e != nil {
			if _, err = tx.ExecContext(ctx, "ROLLBACK TO v2_consent"); err != nil {
				return err
			}
			t.LearningAllowed = false
			t.ReuseAllowed = false
		}
		if _, err = tx.ExecContext(ctx, "RELEASE v2_consent"); err != nil {
			return err
		}
		if !t.LearningAllowed && !t.ReuseAllowed {
			t.LearningEpoch = 0
		}
	}
	return nil
}

// Keep the v1/v2 columns and their rollback constraints intact. Only the
// checkpoint counter resets; projections and ledger proofs are global.
const planV2LogicalStep = `COALESCE(d.step_no+COALESCE(json_extract(p.trace_json,'$.SessionBase'),0),p.step_no_v2,p.step_no)`

func (c *controlPlane) readPlanV2(ctx context.Context, tx *sql.Tx, r *http.Request, id controlIdentity, task string, run *planV2Run) (string, error) {
	var trace, pending, state, scope string
	err := tx.QueryRowContext(ctx, `SELECT p.trace_json,p.pending_json,t.status,`+planV2LogicalStep+`,t.created_at,t.request_hash
  FROM control_plan_v2 p JOIN control_tasks t ON t.id=p.task_id
  LEFT JOIN control_plan_v2_checkpoint d ON d.task_id=p.task_id
  WHERE t.id=? AND t.device_id=? AND t.tenant_id=? AND p.binding_hash=CASE WHEN d.task_id IS NOT NULL THEN ? WHEN p.step_no_v2 IS NULL THEN ? ELSE ? END AND p.invalidated=0
  AND t.workflow_id=? AND t.workflow_version=2 AND t.claim_id=t.id`, task, id.id, id.tenant, c.planV2SessionBinding(r, id), c.planV2Binding(r, id), c.planV2StepBinding(r, id, 16), generalID).
		Scan(&trace, &pending, &state, &run.Step, &run.Created, &scope)
	if err != nil {
		return "", err
	}
	if json.Unmarshal([]byte(trace), &run.Trace) != nil || json.Unmarshal([]byte(pending), &run.Pending) != nil ||
		run.Trace.TaskID != task || run.Trace.TenantID != id.tenant || run.Trace.DeviceID != id.id {
		return "", errPlanV2Stale
	}
	if run.Trace.State != state {
		// Expiry, credential changes and legacy STOP outrank an outstanding plan.
		if state == stateRunning {
			return "", errPlanV2Stale
		}
		run.Trace.State = state
	}
	c.refreshExperience(ctx, tx, r, &run.Trace)
	if run.Trace.Durable {
		if err = run.loadPlanV2Session(ctx, tx, scope); err != nil {
			return "", err
		}
	}
	return scope, nil
}

// Keep v1's CHECK constraint and its 0..15 values readable. New readers
// use the nullable extension only for longer v2 tasks.
func planV2ExtendedStep(step int) any {
	if step > 15 {
		return min(step, planV2MaxSteps)
	}
	return nil
}

func savePlanV2(ctx context.Context, tx *sql.Tx, run *planV2Run) error {
	if t := &run.Trace; t.SessionEpoch > 1 {
		if err := requireHoldUpdate(tx.ExecContext(ctx, `UPDATE control_user_tasks
 SET status=CASE WHEN ?='RUNNING' THEN 'ACTIVE' ELSE ? END,user_goal_revision=?
 WHERE user_task_id=? AND device_id=? AND tenant_id=? AND session_epoch=? AND active_session_id=?
 AND status IN ('ACTIVE','PAUSED_FOR_HUMAN')`, t.State, t.State, t.Revision, t.TaskID, t.DeviceID, t.TenantID, t.SessionEpoch, t.sessionName())); err != nil {
			return err
		}
	}
	trace, _ := json.Marshal(run.Trace)
	pending, _ := json.Marshal(run.Pending)
	return requireHoldUpdate(tx.ExecContext(ctx, `UPDATE control_plan_v2 SET trace_json=?,pending_json=?,state=?,step_no=?,step_no_v2=?
 WHERE task_id=? AND invalidated=0 AND EXISTS(SELECT 1 FROM control_tasks WHERE id=? AND status=?)`,
		string(trace), string(pending), run.Trace.State, min(run.Step, 15), planV2ExtendedStep(run.Step), run.Trace.TaskID, run.Trace.TaskID, run.Trace.State))
}

// A ticket may be spent during a successful preflight but never handed
// to Android if the live window changed. It can only be retired; any next
// proposal needs a fresh frame, a new decision, a new ID and its own preflight.
// An applied, rejected, or uncertain edit is never retried by this path.
func (p planV2Pending) acceptsNoChange(r *planV2Receipt) bool {
	if !p.Checked {
		return false
	}
	switch r.Reason {
	case "NOT_ISSUED":
		return slices.Contains([]string{"tap", "double_tap", "input_text", "long_press", "swipe", "drag", "multi_touch", "scroll", "back", "home"}, p.Action)
	case "LAUNCH_DENIED", "LAUNCH_TIMEOUT":
		return p.Action == "open_app"
	case "NO_EFFECT", "PAGE_CHANGED":
		return slices.Contains([]string{"open_app", "tap", "double_tap", "scroll", "back", "home", "long_press", "swipe", "drag", "multi_touch"}, p.Action)
	default:
		return false
	}
}

func (c *controlPlane) reservePlanV2(ctx context.Context, r *http.Request, id controlIdentity, in *planV2Input) (planV2Run, error) {
	var run planV2Run
	tx, err := c.store.db.BeginTx(ctx, nil)
	if err != nil {
		return run, err
	}
	defer tx.Rollback()
	if err = c.planV2Bound(ctx, tx, r, id); err != nil {
		return run, err
	}
	scope, err := c.readPlanV2(ctx, tx, r, id, in.TaskID, &run)
	if err == nil || errors.Is(err, sql.ErrNoRows) {
		if e := c.checkFolder(ctx, tx, id, in, &run, errors.Is(err, sql.ErrNoRows)); e != nil {
			return run, e
		}
	}
	if err == nil && in.grouped() && run.Trace.State != stateRunning {
		// Only an authenticated, identical terminal statement gets here.
		return run, nil
	}
	if err == nil && in.visual() {
		t := &run.Trace
		// Keep ExperienceOn + TrainerContext + TrainerExpIntent intact on L2 visual runs
		// so the private in-process desensitized auto-trainer collects structural trajectories
		// (zero screenshots or sensitive fields ever enter SQLite/training). Only disable
		// L1-only burst acceleration and legacy L1 signed grants.
		t.LearningAllowed, t.ReuseAllowed, t.ExternalSeedEligible, t.LearningEpoch = false, false, false, 0
		t.BurstSample = nil
	}
	if err == nil && run.Trace.Durable != (in.GoalRevision > 0) {
		return run, errPlanV2Stale
	}
	if in.ResumeOf != "" {
		if errors.Is(err, sql.ErrNoRows) {
			return run, errPlanV2Stale
		}
		if err != nil {
			return run, err
		}
		// A planning retry cannot create another task, re-consume the last
		// native receipt, repeat consent, or jump a STOP/lease fence.
		if err = c.resumePlanV2(ctx, tx, r, id, in, &run, scope); err != nil {
			return run, err
		}
		return run, tx.Commit()
	}
	switch {
	case errors.Is(err, sql.ErrNoRows):
		if in.Step != 1 || !planV2Dashboard(in.Package) || in.CheckpointID != "" {
			return run, errPlanV2Stale
		}
		if err = c.startPlanV2(ctx, tx, r, id, in, &run); err != nil {
			return run, err
		}
	case err != nil:
		return run, err
	case run.Session != nil:
		if err = c.matchPlanV2Session(ctx, tx, r, in, &run); err != nil {
			return run, err
		}
		if run.Trace.State != stateRunning {
			return run, nil
		}
	case run.Trace.State != stateRunning:
		// A lost terminal acknowledgment may be queried again. Never replay
		// an action envelope or restart an old task.
		if in.Receipt == nil || len(run.Trace.Steps) == 0 || in.Receipt.ActionID != run.Trace.Steps[len(run.Trace.Steps)-1].EvidenceID ||
			in.Step != run.Step+1 || in.Receipt.Result != run.Trace.Steps[len(run.Trace.Steps)-1].Result {
			return run, errPlanV2Stale
		}
		return run, nil
	default:
		if !run.matchesReceipt(in) || (!in.negative() && c.planV2Scope(in) != scope) {
			return run, errPlanV2Stale
		}
	}
	if run.Step > 0 {
		if !in.Learn || in.Epoch != run.Trace.LearningEpoch {
			run.Trace.LearningAllowed = false
		}
		if in.Learn || in.Reuse {
			run.Trace.ExternalSeedEligible = false
		}
		if !in.Reuse || in.Epoch != run.Trace.LearningEpoch {
			run.Trace.ReuseAllowed = false
		}
		if !run.Trace.LearningAllowed && !run.Trace.ReuseAllowed {
			run.Trace.LearningEpoch = 0
		}
	}
	var duplicate bool
	frameSQL := `SELECT EXISTS(SELECT 1 FROM control_steps WHERE task_id=? AND request_hash=?)`
	if run.Session != nil {
		frameSQL = `SELECT EXISTS(SELECT 1 FROM control_plan_v2_frames WHERE task_id=? AND frame_mac=?)`
	}
	if err = tx.QueryRowContext(ctx, frameSQL, in.TaskID, c.planV2MAC("frame", in.TaskID, in.FrameID)).Scan(&duplicate); err != nil {
		return run, err
	}
	if (duplicate || slices.Contains(run.Pending.RetiredFrames, c.planV2MAC("frame", in.TaskID, in.FrameID))) && !in.negative() {
		return run, planV2Error{409, "FRAME_REPLAYED"}
	}
	if in.grouped() && in.FolderV1.Operation != "next" {
		if dispatchPaused(ctx, tx) {
			return run, planV2Error{503, "DISPATCH_PAUSED"}
		}
		if err = c.editBatch(ctx, tx, in, &run); err != nil {
			return run, err
		}
		if run.Trace.State != stateRunning {
			return run, tx.Commit()
		}
	}
	if !in.negative() {
		trainerCheckProfile(in, &run.Trace)
	}
	if in.Receipt != nil {
		if err = c.receivePlanV2(ctx, tx, in, &run); err != nil {
			return run, err
		}
		if run.Trace.State != stateRunning {
			return run, tx.Commit()
		}
	}
	if dispatchPaused(ctx, tx) {
		return run, planV2Error{503, "DISPATCH_PAUSED"}
	}
	if in.Step == 16 && run.Session == nil {
		if err = requireHoldUpdate(tx.ExecContext(ctx, `UPDATE control_plan_v2 SET binding_hash=?
		WHERE task_id=? AND step_no=15 AND step_no_v2 IS NULL AND binding_hash=? AND invalidated=0`,
			c.planV2StepBinding(r, id, in.Step), in.TaskID, c.planV2Binding(r, id))); err != nil {
			return run, err
		}
	}
	if run.Session != nil {
		if err = c.advancePlanV2Session(ctx, tx, in, &run); err != nil {
			return run, err
		}
	}
	run.Step = in.Step
	c.beginPlanV2Observation(in, &run)
	if run.Session != nil {
		if err = c.persistPlanV2Session(ctx, tx, in, &run); err != nil {
			return run, err
		}
		if run.Session.Replans > 0 {
			if err = savePlanV2(ctx, tx, &run); err != nil {
				return run, err
			}
			return run, tx.Commit()
		}
	}
	if err = requireHoldUpdate(tx.ExecContext(ctx, `UPDATE control_tasks SET step_count=? WHERE id=? AND status='RUNNING' AND step_count=?`, in.Step, in.TaskID, in.Step-1)); err != nil {
		return run, err
	}
	if _, err = tx.ExecContext(ctx, `INSERT INTO control_steps(task_id,step_id,request_hash,started_at) VALUES(?,?,?,?)`,
		in.TaskID, run.Pending.ID, c.planV2MAC("frame", in.TaskID, in.FrameID), c.now().Unix()); err != nil {
		return run, err
	}
	if err = savePlanV2(ctx, tx, &run); err != nil {
		return run, err
	}
	return run, tx.Commit()
}

func (c *controlPlane) currentPlanV2(ctx context.Context, tx *sql.Tx, r *http.Request, id controlIdentity, in *planV2Input, run *planV2Run) bool {
	if c.planV2Bound(ctx, tx, r, id) != nil || dispatchPaused(ctx, tx) {
		return false
	}
	if !run.planV2Live(c.now()) {
		return false
	}
	var live bool
	scope, binding := c.planV2Scope(in), c.planV2StepBinding(r, id, in.Step)
	if run.Session != nil {
		scope, binding = run.Session.RootScope, c.planV2SessionBinding(r, id)
	}
	err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM control_plan_v2 p JOIN control_tasks t ON t.id=p.task_id
  LEFT JOIN control_plan_v2_checkpoint d ON d.task_id=p.task_id
  JOIN control_steps s ON s.task_id=p.task_id WHERE p.task_id=? AND t.device_id=? AND t.tenant_id=?
  AND t.claim_id=t.id AND t.claimed_at=t.created_at AND t.request_hash=? AND p.binding_hash=? AND p.invalidated=0
  AND t.status='RUNNING' AND p.state='RUNNING' AND `+planV2LogicalStep+`=? AND t.step_count=? AND s.step_id=? AND s.finished=0
  AND COALESCE(d.checkpoint_id,'')=? AND COALESCE(d.goal_revision_id,1)=?)`,
		in.TaskID, id.id, id.tenant, scope, binding, in.Step, in.Step, run.Pending.ID, run.checkpointID(), run.Trace.Revision-run.Trace.RevisionBase).Scan(&live)
	return err == nil && live
}
