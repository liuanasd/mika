package main

import (
	"context"
	"crypto/rand"
	"database/sql"
	"encoding/json"
	"fmt"
	"net/http"
	"os"
	"regexp"
	"strconv"
	"strings"
	"time"
)

// Checkpoint sessions are opt-in on the same route. The old step_no and
// step_no_v2 constraints remain untouched. A separate binding domain fences
// legacy daemons on rollback even for a task still on its first step.
const (
	planV2SessionSteps    = 2048          // single-session step guard: triggers rollover, never terminates the user task
	planV2SessionLifetime = 8 * time.Hour // single-session lifetime guard: triggers rollover, never terminates the user task
	// A live fresh frame before the expiry leaves room for one ordinary
	// 30-minute human hold plus an outstanding action. STATUS cannot renew.
	planV2SessionLead  = 32 * time.Minute
	planV2MaxReplans   = 60
	planV2MaxRevisions = 32 // per-session revision window; cross-session user_goal_revision is monotonic
	planV2StageLength  = 12
)

const planV2SessionSchema = `
CREATE TABLE IF NOT EXISTS control_plan_v2_checkpoint (
 task_id TEXT PRIMARY KEY REFERENCES control_plan_v2(task_id) ON DELETE CASCADE,
 checkpoint_id TEXT NOT NULL UNIQUE, goal_revision_id INTEGER NOT NULL CHECK(goal_revision_id BETWEEN 1 AND 32),
 step_no INTEGER NOT NULL CHECK(step_no BETWEEN 1 AND 2048),
 page_mac TEXT NOT NULL, expires_at INTEGER NOT NULL, replans INTEGER NOT NULL,
 goal_tree BLOB NOT NULL CHECK(length(goal_tree)<=32768)
);
CREATE TABLE IF NOT EXISTS control_plan_v2_frames (
 task_id TEXT NOT NULL REFERENCES control_plan_v2_checkpoint(task_id) ON DELETE CASCADE,
 frame_mac TEXT NOT NULL, step_no INTEGER NOT NULL, goal_revision_id INTEGER NOT NULL,
 PRIMARY KEY(task_id,frame_mac)
) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS control_plan_v2_ledger (
 task_id TEXT NOT NULL REFERENCES control_plan_v2_checkpoint(task_id) ON DELETE CASCADE,
 step_no INTEGER NOT NULL, goal_revision_id INTEGER NOT NULL, action_id TEXT NOT NULL,
 receipt_json TEXT NOT NULL CHECK(json_valid(receipt_json)),
 PRIMARY KEY(task_id,step_no),
 FOREIGN KEY(task_id,action_id) REFERENCES control_steps(task_id,step_id)
);
CREATE TABLE IF NOT EXISTS control_plan_v2_guards (
 task_id TEXT NOT NULL REFERENCES control_plan_v2_checkpoint(task_id) ON DELETE CASCADE,
 step_no INTEGER NOT NULL, action_id TEXT NOT NULL, source TEXT NOT NULL,
 guard_json TEXT NOT NULL CHECK(json_valid(guard_json)),
 PRIMARY KEY(task_id,step_no),
 FOREIGN KEY(task_id,action_id) REFERENCES control_steps(task_id,step_id)
);
CREATE TABLE IF NOT EXISTS control_plan_v2_stages (
 task_id TEXT NOT NULL REFERENCES control_plan_v2_checkpoint(task_id) ON DELETE CASCADE,
 through_step INTEGER NOT NULL, goal_revision_id INTEGER NOT NULL,
 summary_json TEXT NOT NULL CHECK(json_valid(summary_json)),
 PRIMARY KEY(task_id,through_step)
) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS control_plan_v2_facts (
 task_id TEXT NOT NULL REFERENCES control_plan_v2_checkpoint(task_id) ON DELETE CASCADE,
 fact_mac TEXT NOT NULL, first_step INTEGER NOT NULL, last_step INTEGER NOT NULL, seen INTEGER NOT NULL,
 evidence BLOB NOT NULL CHECK(length(evidence)<=2048),
 PRIMARY KEY(task_id,fact_mac)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS plan_v2_recent_facts ON control_plan_v2_facts(task_id,last_step DESC, first_step);
CREATE INDEX IF NOT EXISTS plan_v2_first_facts ON control_plan_v2_facts(task_id,first_step);
`

var planV2CP = regexp.MustCompile("^cp_[a-f0-9]{32}$")

// The original grant remains immutable. The effective inventory may append
// new entries only in the same compare-and-swap as a real user addition.
type planV2Session struct {
	ID, RootScope string
	ExpiresAt     int64
	Replans       int
	Tree          planV2GoalTree
	Replacing     string
	priorRevision int
}

type planV2GoalTree struct {
	GroupCommitment string           `json:"group_commitment,omitempty"`
	Active          int              `json:"active_branch,omitempty"`
	Branches        []planV2Branch   `json:"branches,omitempty"`
	Original        string           `json:"original"`
	Revisions       []planV2Revision `json:"revisions,omitempty"`
	Scope           string           `json:"scope_mac"`
	Apps            int              `json:"app_count"`
}
type planV2Revision struct {
	ID          int    `json:"goal_revision_id"`
	Step        int    `json:"at_step"`
	Instruction string `json:"instruction"`
}

func (g *planV2GoalTree) merged() string {
	var out strings.Builder
	out.WriteString(g.Original)
	for _, rev := range g.Revisions {
		fmt.Fprintf(&out, "\n[Goal Revision v%d] %s", rev.ID, rev.Instruction)
	}
	return out.String()
}
func (t *planV2Trace) isRevisedPlanV2Step(step int) bool {
	return t.Durable && t.Revision > 1 && t.RevisionStep == step
}
func (in *planV2Input) validCheckpoint() bool {
	if in.GoalRevision == 0 {
		return in.CheckpointID == "" && in.RevisionNote == "" && !in.ResumeHeld && in.Step <= planV2MaxSteps+1
	}
	if in.GoalRevision < 1 || in.GoalRevision > 3072 || in.ResumeOf != "" {
		return false
	}
	if in.CheckpointID == "" {
		return in.Step == 1 && in.GoalRevision == 1 && in.RevisionNote == "" && !in.ResumeHeld
	}
	if !planV2CP.MatchString(in.CheckpointID) || (in.ResumeHeld && (in.Step <= 1 || in.Receipt != nil)) {
		return false
	}
	return in.RevisionNote == "" || (!in.negative() && strings.TrimSpace(in.RevisionNote) != "" && planV2Public(in.RevisionNote, 512))
}
func (run *planV2Run) checkpointID() string {
	if run.Session == nil {
		return ""
	}
	return run.Session.ID
}
func (run *planV2Run) planV2LeaseLive(now time.Time) bool {
	if run.Created <= 0 || now.Unix() < run.Created {
		return false
	}
	if run.Session != nil {
		return run.Trace.Durable && now.Unix() < run.Session.ExpiresAt
	}
	return !run.Trace.Durable && now.Unix()-run.Created < int64(planV2Deadline/time.Second)
}
func (c *controlPlane) planV2SessionBinding(r *http.Request, id controlIdentity) string {
	return c.planV2MAC("durable-binding", c.planV2Binding(r, id))
}
func (run *planV2Run) initializePlanV2Session(in *planV2Input, scope string) {
	run.Trace.Durable = true
	run.Trace.StepLimit = planV2SessionSteps
	if n, err := strconv.Atoi(os.Getenv("MIKA_PLAN_V2_MAX_STEPS")); err == nil && n > 0 && n < planV2SessionSteps {
		run.Trace.StepLimit = n
	}
	run.Session = &planV2Session{RootScope: scope, ExpiresAt: run.Created + int64(planV2SessionLifetime/time.Second),
		Tree: planV2GoalTree{Original: in.Goal, Scope: scope, Apps: len(in.Apps)}}
}
func (run *planV2Run) loadPlanV2Session(ctx context.Context, tx *sql.Tx, scope string) error {
	s := &planV2Session{RootScope: scope}
	err := tx.QueryRowContext(ctx, `SELECT checkpoint_id,expires_at,replans FROM control_plan_v2_checkpoint
 WHERE task_id=? AND goal_revision_id=? AND step_no=?`, run.Trace.TaskID, run.Trace.Revision-run.Trace.RevisionBase, run.Step-run.Trace.SessionBase).Scan(&s.ID, &s.ExpiresAt, &s.Replans)
	if err != nil || run.Trace.SessionBase < 0 || run.Trace.RevisionBase < 0 ||
		run.Step > run.Trace.stepLimit() || (run.Trace.SessionBase > 0 && run.Trace.SessionEpoch < 2) ||
		!planV2CP.MatchString(s.ID) || s.ExpiresAt < run.Created+int64(planV2SessionLifetime/time.Second) ||
		s.Replans < 0 || s.Replans > planV2MaxReplans {
		return errPlanV2Stale
	}
	s.priorRevision = run.Trace.Revision - run.Trace.RevisionBase
	run.Session = s
	return nil
}

// Status never carries an executable proposal. A consumed preflight may
// ONLY be followed by the authenticated receipt, even on a different screen.
func (run *planV2Run) checkpointMode(now time.Time) string {
	if run.Trace.State != stateRunning && run.Trace.State != stateHuman {
		return "TERMINAL"
	}
	if !run.planV2LeaseLive(now) || run.Trace.Unresolved != 0 {
		return "BLOCKED"
	}
	if run.Trace.State == stateHuman {
		if run.Trace.CanLeaveHold && (run.Session != nil || run.Step < run.Trace.stepLimit()) {
			return "HELD"
		}
		return "BLOCKED"
	}
	if run.Pending.Checked {
		return "RECEIPT"
	}
	if !run.planV2Live(now) || run.Pending.LocalOnly || run.Session.Replans >= planV2MaxReplans {
		return "BLOCKED"
	}
	return "REPLAN"
}
func (run *planV2Run) addPlanV2Checkpoint(status map[string]any, now time.Time) {
	if run.Session == nil {
		return
	}
	status["checkpoint_id"] = run.Session.ID
	status["goal_revision_id"] = run.Trace.Revision
	mode := run.checkpointMode(now)
	status["checkpoint_mode"] = mode
	if mode == "REPLAN" {
		wait := int64(0)
		if cp := run.Pending.Checkpoint; cp != nil {
			wait = max(int64(0), cp.ReadyAt-now.UnixMilli())
		}
		status["next_observation_in_ms"] = wait
	}
}
func (run *planV2Run) matchesReceipt(in *planV2Input) bool {
	p, r := run.Pending, in.Receipt
	if in.Step != run.Step+1 || r == nil || p.Action == "" || r.ActionID != p.ID {
		return false
	}
	switch r.Result {
	case "NO_CHANGE":
		return p.acceptsNoChange(r) || (run.Session != nil && p.Checked && p.requiresPreflight() &&
			(r.Reason == "NOT_ISSUED" || (p.Action == "input_text" && r.Reason == "NO_EFFECT")))
	case "APPLIED":
		return !p.requiresPreflight() || p.Checked
	}
	return true
}

// Use the existing store's AEAD with domain-separated task/device/version
// binding. Neither private revisions nor selected screen text are included in
// trace_json, learning, status, model logs or transfer to unrelated tasks.
func (c *controlPlane) sealPlanV2Memory(t planV2Trace, kind, key string, v any) ([]byte, error) {
	b, err := json.Marshal(v)
	if err != nil {
		return nil, err
	}
	a := c.store.aead
	nonce := make([]byte, a.NonceSize())
	if _, err = rand.Read(nonce); err != nil {
		return nil, err
	}
	aad := c.planV2MAC("private-memory-v1", t.TenantID, t.DeviceID, t.TaskID, kind, key)
	return a.Seal(nonce, nonce, b, []byte(aad)), nil
}
func (c *controlPlane) openPlanV2Memory(t planV2Trace, kind, key string, b []byte, v any) error {
	a := c.store.aead
	if len(b) < a.NonceSize()+a.Overhead() {
		return errPlanV2Stale
	}
	aad := c.planV2MAC("private-memory-v1", t.TenantID, t.DeviceID, t.TaskID, kind, key)
	raw, err := a.Open(nil, b[:a.NonceSize()], b[a.NonceSize():], []byte(aad))
	if err != nil || json.Unmarshal(raw, v) != nil {
		return errPlanV2Stale
	}
	return nil
}

func (c *controlPlane) matchPlanV2Session(ctx context.Context, tx *sql.Tx, r *http.Request, in *planV2Input, run *planV2Run) error {
	t, s := &run.Trace, run.Session
	now := c.now()
	if s.ID != in.CheckpointID || in.GoalRevision != t.Revision {
		return errPlanV2Stale
	}
	if !in.ResumeHeld && t.State != stateRunning {
		n := len(t.Steps)
		if in.RevisionNote != "" || in.Receipt == nil || n == 0 || in.Receipt.ActionID != t.Steps[n-1].EvidenceID ||
			in.Step != run.Step+1 || in.Receipt.Result != t.Steps[n-1].Result {
			return errPlanV2Stale
		}
		return nil
	}
	if in.Receipt != nil {
		if !run.matchesReceipt(in) {
			return errPlanV2Stale
		}
		if in.negative() {
			return nil
		}
		if in.RevisionNote != "" && (in.Receipt.Result == "VERIFIED" || run.Pending.Action == "finish" || run.Pending.Action == "fail") {
			return errPlanV2Stale
		}
	} else if in.ResumeHeld {
		if in.Step != run.Step+1 || run.checkpointMode(now) != "HELD" {
			return errPlanV2Stale
		}
		if err := requireHoldUpdate(tx.ExecContext(ctx, `UPDATE control_tasks SET status='RUNNING' WHERE id=? AND status='PAUSED_FOR_HUMAN'`, t.TaskID)); err != nil {
			return err
		}
		if err := resolveHumanHoldTx(ctx, tx, t.TaskID, now); err != nil {
			return errPlanV2Stale
		}
		// The fresh scrubbed frame in this transaction is the required observation.
		if err := requireHoldUpdate(tx.ExecContext(ctx, `UPDATE control_human_holds SET resume_observe_pending=0
   WHERE task_id=? AND circuit_broken=0 AND resolved_at=? AND resume_observe_pending=1`, t.TaskID, now.Unix())); err != nil {
			return errPlanV2Stale
		}
		t.State, t.FailureCode, t.CanLeaveHold, t.Guarded = stateRunning, "", false, false
	} else {
		if in.Step != run.Step || run.checkpointMode(now) != "REPLAN" || !planV2ActionID.MatchString(run.Pending.ID) {
			return errPlanV2Stale
		}
		if cp := run.Pending.Checkpoint; cp != nil && now.UnixMilli() < cp.ReadyAt && (in.RevisionNote == "" || cp.Cause != "") {
			return errPlanV2Stale
		}
		s.Replacing = run.Pending.ID
	}
	if r.Header.Get("X-Mika-V2-Distill") != "" || r.Header.Get("X-Mika-V2-Reuse") != "" {
		return errPlanV2Stale
	}
	var tree []byte
	if err := tx.QueryRowContext(ctx, `SELECT goal_tree FROM control_plan_v2_checkpoint WHERE task_id=? AND checkpoint_id=?`, in.TaskID, s.ID).Scan(&tree); err != nil {
		return err
	}
	if c.openPlanV2Memory(*t, "tree", s.ID, tree, &s.Tree) != nil || s.Tree.Original != in.Goal || len(s.Tree.Revisions)+1 != t.Revision ||
		(s.Tree.Apps < 1 && in.FolderV1 == nil) || s.Tree.Apps > len(in.Apps) {
		return errPlanV2Stale
	}
	original := *in
	original.Apps = in.Apps[:s.Tree.Apps]
	if c.planV2Scope(&original) != s.Tree.Scope {
		return errPlanV2Stale
	}
	return nil
}

func (c *controlPlane) advancePlanV2Session(ctx context.Context, tx *sql.Tx, in *planV2Input, run *planV2Run) error {
	s, t := run.Session, &run.Trace
	now := c.now()
	if !run.planV2Live(now) || t.ArchivedSteps+len(t.Steps) != in.Step-1 {
		return errPlanV2Stale
	}
	if err := c.rolloverExhaustedSession(ctx, tx, run, in, now); err != nil {
		return err
	}
	if len(in.Apps) > s.Tree.Apps && in.RevisionNote == "" {
		// Allow safe dynamic app append from installed_apps without failing PLAN_CHANGED_OR_EXPIRED,
		// while preserving original prefix scope and verifying any linked-app signature pins.
		for _, a := range in.Apps {
			if pin, ok := t.LinkedPins[a.Package]; ok && pin != c.planV2MAC("linked", in.TaskID, a.Package, a.Signer, a.Version) {
				return errPlanV2Stale
			}
		}
		s.Tree.Apps, s.Tree.Scope = len(in.Apps), c.planV2Scope(in)
	}
	if in.RevisionNote != "" {
		t.Revision++
		t.RevisionStep = in.Step
		// Reset stall / wait / oscillation counters cleanly on steering so new direction
		// never inherits old-goal consecutive wait or loop limits.
		t.ConsecutiveWaits = 0
		t.ConsecutiveNoEffect = 0
		t.ConsecutiveReflections = 0
		t.Unchanged = false
		t.PagePeriod = 0
		t.PageCycleSince = 0
		s.Tree.Revisions = append(s.Tree.Revisions, planV2Revision{t.Revision, in.Step, in.RevisionNote})
		var notes strings.Builder
		notes.WriteString(s.Tree.Original)
		for _, v := range s.Tree.Revisions {
			notes.WriteString(v.Instruction)
		}
		if !boundedText(notes.String(), 3072) {
			return planV2Error{409, "GOAL_REVISION_LIMIT"}
		}
		s.Tree.Apps, s.Tree.Scope = len(in.Apps), c.planV2Scope(in)
		for _, a := range in.Apps {
			if pin, ok := t.LinkedPins[a.Package]; ok && pin != c.planV2MAC("linked", in.TaskID, a.Package, a.Signer, a.Version) {
				return errPlanV2Stale
			}
		}
		_, denials := explicitGeneralDenials(normalizeAlias(s.Tree.merged()))
		b, _ := json.Marshal(denials)
		if err := requireHoldUpdate(tx.ExecContext(ctx, `UPDATE control_general_routes SET forbid_json=? WHERE task_id=?`, string(b), in.TaskID)); err != nil {
			return err
		}
	}
	if in.RevisionNote != "" {
		t.LearningAllowed = t.LearningAllowed && c.renewPlanConsent(ctx, tx, in, run, "distill", in.RevisionDistill)
		t.ReuseAllowed = t.ReuseAllowed && c.renewPlanConsent(ctx, tx, in, run, "private_reuse", in.RevisionReuse)
		// Never credit a prior goal's advice or replay its burst after steering.
		t.TrainerHits = nil
		t.TrainerContext = nil
		t.ExternalSeedEligible = false
		if !t.LearningAllowed && !t.ReuseAllowed {
			t.LearningEpoch = 0
		}
	}
	if t.HadHold || in.Step > planV2MaxSteps {
		// A renewed grant never overrides a protected hold or extends the legacy
		// 30-step (planV2MaxSteps) signed evidence window. Durable long-running sessions
		// (>planV2MaxSteps) keep ExperienceOn enabled unless HadHold occurred, so
		// private_auto_trainer can sanitize and learn from real 30-min / 8-hour trajectories.
		t.LearningAllowed, t.ReuseAllowed, t.ExternalSeedEligible, t.LearningEpoch = false, false, false, 0
		if t.HadHold {
			t.disableAnonymousExperience()
		}
	}
	if in.ResumeHeld {
		// Resuming after human hint or 1-2 step demonstration resets stall counters
		// and attaches sanitized demonstration steps into L1 context & L2 pipeline.
		t.ConsecutiveNoEffect = 0
		t.ConsecutiveReflections = 0
		t.ConsecutiveWaits = 0
		if t.Explore != nil && t.Explore.Active {
			t.Explore.Used = 0
		}
		if clean := sanitizeUserDemoSteps(in.UserDemoSteps); len(clean) > 0 {
			t.UserDemos = clean
		}
	}
	if in.Receipt == nil && run.Step > 0 {
		if err := c.observePlanV2Foreground(in, t); err != nil {
			return err
		}
	}
	if s.Replacing != "" {
		s.Replans++
		if m := t.Metrics; m != nil {
			m.Resumes++
			if run.Pending.Action == "" && run.Pending.Checkpoint != nil && run.Pending.Checkpoint.Cause == "" {
				m.Incomplete = true
			}
		}
	} else {
		s.Replans = 0
	}
	return nil
}

// A new checkpoint rotates even for a same-step replan. The prior action id
// and frame remain spent forever. A stale inference that finishes later cannot
// pass currentPlanV2 or consume a preflight against the replacement.
func (c *controlPlane) persistPlanV2Session(ctx context.Context, tx *sql.Tx, in *planV2Input, run *planV2Run) error {
	s, t := run.Session, &run.Trace
	prior := s.ID
	s.ID = "cp_" + digest(secret())[:32]
	tree, err := c.sealPlanV2Memory(*t, "tree", s.ID, s.Tree)
	if err != nil {
		return err
	}
	if prior == "" {
		_, err = tx.ExecContext(ctx, `INSERT INTO control_plan_v2_checkpoint(task_id,checkpoint_id,goal_revision_id,step_no,page_mac,expires_at,replans,goal_tree)
   VALUES(?,?,?,?,?,?,?,?)`, in.TaskID, s.ID, t.Revision, in.Step, t.PageMAC, s.ExpiresAt, s.Replans, tree)
	} else {
		err = requireHoldUpdate(tx.ExecContext(ctx, `UPDATE control_plan_v2_checkpoint SET checkpoint_id=?,goal_revision_id=?,step_no=?,page_mac=?,replans=?,goal_tree=?,expires_at=?
    WHERE task_id=? AND checkpoint_id=? AND goal_revision_id=?`, s.ID, t.Revision-t.RevisionBase, in.Step-t.SessionBase, t.PageMAC, s.Replans, tree, s.ExpiresAt, in.TaskID, prior, s.priorRevision))
	}
	if err != nil {
		return err
	}
	frame := c.planV2MAC("frame", in.TaskID, in.FrameID)
	res, err := tx.ExecContext(ctx, `INSERT INTO control_plan_v2_frames(task_id,frame_mac,step_no,goal_revision_id)
 VALUES(?,?,?,?) ON CONFLICT(task_id,frame_mac) DO NOTHING`, in.TaskID, frame, in.Step, t.Revision)
	if err != nil {
		return err
	}
	if n, err := res.RowsAffected(); err != nil || n != 1 {
		return planV2Error{409, "FRAME_REPLAYED"}
	}
	if s.Replacing != "" {
		if err = requireHoldUpdate(tx.ExecContext(ctx, `UPDATE control_steps SET step_id=?,request_hash=?,started_at=?,finished=0
   WHERE task_id=? AND step_id=? AND response IS NULL`, run.Pending.ID, frame, c.now().Unix(), in.TaskID, s.Replacing)); err != nil {
			return err
		}
	}
	return c.planV2WorkingContext(ctx, tx, in, run)
}

// v4.4 C05-1 (M03): a single inference session reaching its step/lifetime guard
// rolls over to a fresh session while the user task stays ACTIVE.
type rolloverResult struct {
	UserTaskID       string
	PreviousSession  string
	NextSessionID    string
	SessionEpoch     int
	UserGoalRevision int
}

func (t *planV2Trace) sessionName() string {
	return t.TaskID + "-s" + strconv.Itoa(max(1, t.SessionEpoch))
}

// Use the calling reservation's transaction. Opening another connection
// while holding the only one blocks the final issue of every full session.
func rolloverInferenceSession(ctx context.Context, tx *sql.Tx, t *planV2Trace, now int64) (rolloverResult, error) {
	epoch := max(1, t.SessionEpoch)
	next := t.TaskID + "-s" + strconv.Itoa(epoch+1)
	res, err := tx.ExecContext(ctx, `UPDATE control_user_tasks SET active_session_id=?,session_epoch=?,updated_at=?
 WHERE user_task_id=? AND device_id=? AND tenant_id=? AND active_session_id=? AND session_epoch=?
 AND user_goal_revision=? AND status='ACTIVE'`, next, epoch+1, now, t.TaskID, t.DeviceID, t.TenantID, t.sessionName(), epoch, t.Revision)
	if err != nil {
		return rolloverResult{}, err
	}
	if n, err := res.RowsAffected(); err != nil || n != 1 {
		return rolloverResult{}, errPlanV2Stale
	}
	return rolloverResult{t.TaskID, t.sessionName(), next, epoch + 1, t.Revision}, nil
}

// Once the old receipt is accounted for (or an unchecked proposal was
// retired), a new authenticated frame can renew an active session. No
// extension for STATUS, stale device binding, stop, unknown write, expired
// lease or outstanding checked action. The ordinary checkpoint rotation
// re-seals the same tree in this transaction and invalidates the old grant.
func (c *controlPlane) rolloverExhaustedSession(ctx context.Context, tx *sql.Tx, run *planV2Run, in *planV2Input, now time.Time) error {
	t, s := &run.Trace, run.Session
	wrapRevision := in.RevisionNote != "" && t.Revision-t.RevisionBase >= planV2MaxRevisions
	if run.Step == 0 || (in.Step <= t.stepLimit() && !wrapRevision && s.ExpiresAt-now.Unix() > int64(planV2SessionLead/time.Second)) {
		return nil
	}
	if !run.planV2Live(now) || !planV2CP.MatchString(s.ID) || (run.Pending.Checked && in.Receipt == nil && !in.ResumeHeld) {
		return errPlanV2Stale
	}
	if t.SessionEpoch == 0 {
		if _, err := tx.ExecContext(ctx, `INSERT INTO control_user_tasks
 (user_task_id,device_id,tenant_id,active_session_id,session_epoch,user_goal_revision,status,created_at,updated_at)
 SELECT id,device_id,tenant_id,?,1,?,'ACTIVE',created_at,? FROM control_tasks
 WHERE id=? AND device_id=? AND tenant_id=? AND status='RUNNING' ON CONFLICT(user_task_id) DO NOTHING`,
			t.sessionName(), t.Revision, now.Unix(), t.TaskID, t.DeviceID, t.TenantID); err != nil {
			return err
		}
	}
	if in.ResumeHeld && t.SessionEpoch > 1 {
		// matchPlanV2Session already resolved the exact unexpired hold here.
		if err := requireHoldUpdate(tx.ExecContext(ctx, `UPDATE control_user_tasks SET status='ACTIVE'
 WHERE user_task_id=? AND status='PAUSED_FOR_HUMAN' AND active_session_id=?`, t.TaskID, t.sessionName())); err != nil {
			return err
		}
	}
	result, err := rolloverInferenceSession(ctx, tx, t, now.Unix())
	if err != nil {
		return err
	}
	// Never copy plaintext goals, selected text, screenshots or grants into
	// M03. The task-keyed encrypted tree/facts and append-only ledger stay
	// authoritative. This handoff is a non-sensitive cursor into that state.
	if _, err = tx.ExecContext(ctx, `INSERT INTO control_plan_v2_handoff
 (task_id,session_seq,last_checkpoint_id,goal_tree_json,verified_facts_json,created_at)
 VALUES(?,?,?,json_object('revision',?,'through_step',?),
 json_object('count',(SELECT count(*) FROM control_plan_v2_facts WHERE task_id=?)),?)`,
		t.TaskID, result.SessionEpoch, s.ID, t.Revision, in.Step-1, t.TaskID, now.Unix()); err != nil {
		return err
	}
	t.SessionEpoch, t.SessionBase = result.SessionEpoch, in.Step-1
	if wrapRevision {
		t.RevisionBase = t.Revision
	}
	s.Replans = 0
	s.ExpiresAt = now.Unix() + int64(planV2SessionLifetime/time.Second)
	return nil
}
