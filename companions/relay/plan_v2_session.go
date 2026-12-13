package main

import (
	"context"
	"crypto/rand"
	"errors"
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
	planV2MaxReplans      = 8
	planV2MaxRevisions    = 32 // per-session revision window; cross-session user_goal_revision is monotonic
	planV2StageLength     = 12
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
}

type planV2GoalTree struct {
	Active    int              `json:"active_branch,omitempty"`
	Branches  []planV2Branch   `json:"branches,omitempty"`
	Original  string           `json:"original"`
	Revisions []planV2Revision `json:"revisions,omitempty"`
	Scope     string           `json:"scope_mac"`
	Apps      int              `json:"app_count"`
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
	if in.GoalRevision < 1 || in.GoalRevision > planV2MaxRevisions || in.ResumeOf != "" {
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
 WHERE task_id=? AND goal_revision_id=? AND step_no=?`, run.Trace.TaskID, run.Trace.Revision, run.Step).Scan(&s.ID, &s.ExpiresAt, &s.Replans)
	if err != nil || !planV2CP.MatchString(s.ID) || s.ExpiresAt < run.Created+int64(planV2SessionLifetime/time.Second) ||
		s.Replans < 0 || s.Replans > planV2MaxReplans {
		return errPlanV2Stale
	}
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
		if run.Trace.CanLeaveHold && run.Step < run.Trace.stepLimit() {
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
		s.Tree.Apps < 1 || s.Tree.Apps > len(in.Apps) || (s.Tree.Apps != len(in.Apps) && in.RevisionNote == "") {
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
	if !run.planV2Live(c.now()) || in.Step > t.stepLimit() || t.ArchivedSteps+len(t.Steps) != in.Step-1 {
		return errPlanV2Stale
	}
	if in.RevisionNote != "" {
		if t.Revision >= planV2MaxRevisions {
			return planV2Error{409, "GOAL_REVISION_LIMIT"}
		}
		t.Revision++
		t.RevisionStep = in.Step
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
		// A renewed grant never overrides a protected hold or extends the evidence window.
		t.LearningAllowed, t.ReuseAllowed, t.ExternalSeedEligible, t.LearningEpoch = false, false, false, 0
		t.disableAnonymousExperience()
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
		err = requireHoldUpdate(tx.ExecContext(ctx, `UPDATE control_plan_v2_checkpoint SET checkpoint_id=?,goal_revision_id=?,step_no=?,page_mac=?,replans=?,goal_tree=?
    WHERE task_id=? AND checkpoint_id=? AND goal_revision_id=?`, s.ID, t.Revision, in.Step, t.PageMAC, s.Replans, tree, in.TaskID, prior, in.GoalRevision))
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

func rolloverInferenceSession(ctx context.Context, db *sql.DB, userTaskID, oldSessionID string, goalTree []byte) (rolloverResult, error) {
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		return rolloverResult{}, err
	}
	defer tx.Rollback()
	var epoch, rev int
	var status string
	err = tx.QueryRowContext(ctx, `SELECT session_epoch, user_goal_revision, status FROM control_user_tasks WHERE user_task_id=?`, userTaskID).Scan(&epoch, &rev, &status)
	if err != nil {
		return rolloverResult{}, err
	}
	if status != "ACTIVE" && status != "PAUSED_FOR_HUMAN" {
		return rolloverResult{}, errors.New("USER_TASK_ALREADY_TERMINAL")
	}
	nextEpoch := epoch + 1
	nextSess := userTaskID + "-s" + strconv.Itoa(nextEpoch)
	_, err = tx.ExecContext(ctx, `UPDATE control_user_tasks SET active_session_id=?, session_epoch=?, goal_tree_json=?, updated_at=? WHERE user_task_id=?`,
		nextSess, nextEpoch, goalTree, time.Now().Unix(), userTaskID)
	if err != nil {
		return rolloverResult{}, err
	}
	if err := tx.Commit(); err != nil {
		return rolloverResult{}, err
	}
	return rolloverResult{
		UserTaskID:       userTaskID,
		PreviousSession:  oldSessionID,
		NextSessionID:    nextSess,
		SessionEpoch:     nextEpoch,
		UserGoalRevision: rev,
	}, nil
}

// rolloverExhaustedSession is the live wiring for R5: when the current inference
// session hits its step or lifetime guard, roll over (1:1 user_task_id=task_id for
// old clients) and extend the checkpoint so the still-active user task is never
// terminated merely because one model session expired. Returns true if rolled.
func (c *controlPlane) rolloverExhaustedSession(ctx context.Context, run *planV2Run) bool {
	if run.Session == nil || run.Trace.State != stateRunning {
		return false
	}
	now := c.now()
	if now.Unix() < run.Session.ExpiresAt && run.Step < run.Trace.StepLimit {
		return false
	}
	taskID := run.Trace.TaskID
	tree, err := json.Marshal(run.Session.Tree)
	if err != nil || len(tree) > 32768 {
		tree = []byte("{}")
	}
	db := c.store.db
	// Old clients without a user_task_id map 1:1 onto the control task.
	_, _ = db.ExecContext(ctx, `INSERT OR IGNORE INTO control_user_tasks
 (user_task_id,device_id,tenant_id,active_session_id,session_epoch,user_goal_revision,status,goal_tree_json,evidence_json,created_at,updated_at)
 SELECT ?,t.device_id,t.tenant_id,?,1,?,'ACTIVE',?,'[]',?,? FROM control_tasks t WHERE t.id=?`,
		taskID, run.Session.ID, run.Trace.Revision, string(tree), now.Unix(), now.Unix(), taskID)
	res, err := rolloverInferenceSession(ctx, db, taskID, run.Session.ID, tree)
	if err != nil {
		return false // terminal user task or retryable storage error: leave normal flow
	}
	newExpiry := now.Unix() + int64(planV2SessionLifetime/time.Second)
	_, _ = db.ExecContext(ctx, `UPDATE control_plan_v2_checkpoint SET expires_at=? WHERE task_id=?`, newExpiry, taskID)
	_, _ = db.ExecContext(ctx, `INSERT OR IGNORE INTO control_plan_v2_handoff
 (task_id,session_seq,last_checkpoint_id,goal_tree_json,verified_facts_json,created_at)
 VALUES(?,?,?,?,?,?)`, taskID, res.SessionEpoch, res.PreviousSession, string(tree), "[]", now.Unix())
	run.Session.ID = res.NextSessionID
	run.Session.ExpiresAt = newExpiry
	return true
}
