package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"regexp"
	"slices"
	"strconv"
	"strings"
)

// This protocol is available only to the picker-bound native operation. The
// device key authenticates a statement; it is not a substitute for the local
// owner's grant. The model never supplies goals, object handles, or credits.
const groupedFolders = "subgoals_v1"
const groupReadback = "saf_recheck_v1"

var folderGoalID = regexp.MustCompile("^sg_[0-9a-f]{32}$")

type folderGroup struct {
	ID        string `json:"id"`
	Required  int    `json:"required"`
	Cancelled bool   `json:"cancelled"`
}

// Do not canonicalize ambiguous or missing cancellation flags into consent.
func (g *folderGroup) UnmarshalJSON(raw []byte) error {
	var cancelled *bool
	if !trainerRead(raw, map[string]any{"id": &g.ID, "required": &g.Required, "cancelled": &cancelled}) || cancelled == nil {
		return errInvalidRunJSON
	}
	g.Cancelled = *cancelled
	return nil
}

// This snapshot contains only opaque handles. Owners[i] is the immutable
// attribution of Objects[i], independent of its group or revision.
type folderBatch struct {
	Goals    []folderGroup
	Owners   []string
	Terminal string `json:",omitempty"`
}

func (in *planV2Input) grouped() bool {
	return in.FolderV1 != nil && in.FolderV1.Mode == groupedFolders
}

func (in *planV2Input) validGroupRequest() bool {
	f := in.FolderV1
	if !in.grouped() || in.GoalRevision < 1 || in.GoalRevision > 8 || len(f.Goals) < 2 || len(f.Goals) > 8 ||
		len(f.Owners) != len(f.Objects) || len(f.Objects) > 8 {
		return false
	}
	seen := map[string]bool{}
	total := 0
	for _, g := range f.Goals {
		if !folderGoalID.MatchString(g.ID) || seen[g.ID] || g.Required < 1 || g.Required > 8 {
			return false
		}
		seen[g.ID] = true
		if !g.Cancelled {
			total += g.Required
		} else if in.CheckpointID == "" {
			return false
		}
	}
	if total > 8 || len(f.Objects) > total {
		return false
	}
	for _, owner := range f.Owners {
		if !seen[owner] {
			return false
		}
	}
	switch f.Operation {
	case "next":
		if f.Pending != "" {
			return false
		}
		if in.Step == 1 {
			return in.Receipt == nil && in.CheckpointID == "" && f.Required == total
		}
		r := in.Receipt
		return r != nil && planV2ActionID.MatchString(r.ActionID) && r.Result == "VERIFIED" && r.Reason == "" && r.Resource == ""
	case "revise", "settle":
		return in.Receipt == nil && in.CheckpointID != "" && planV2ActionID.MatchString(f.Pending)
	}
	return false
}

func (f *folderWitnessV1) groupBinding() string {
	parts := make([]string, 0, len(f.Goals))
	for _, g := range f.Goals {
		flag := "0"
		if g.Cancelled {
			flag = "1"
		}
		parts = append(parts, g.ID+":"+strconv.Itoa(g.Required)+":"+flag)
	}
	return strings.Join(parts, ",")
}

func (b *folderBatch) verified(id string) int {
	n := 0
	for _, owner := range b.Owners {
		if id == owner {
			n++
		}
	}
	return n
}

func (b *folderBatch) outcomes() (next, state string) {
	var items []GoalSubItem
	active := false
	for _, g := range b.Goals {
		n := b.verified(g.ID)
		if !g.Cancelled {
			active = true
			if n < g.Required && next == "" {
				next = g.ID
			}
		}
		items = append(items, GoalSubItem{ID: g.ID, RequiredCount: g.Required, VerifiedCount: n, Cancelled: g.Cancelled})
	}
	if !active {
		return "", stateCancelled
	}
	v, _ := verifyTerminalEvidence(items)
	return next, v
}

func (b *folderBatch) mayRevise(goals []folderGroup) bool {
	// Match a single owner edit: append one fresh group, reduce one
	// requirement or cancel one untouched group. Tombstones are permanent.
	n := len(b.Goals)
	if len(goals) != n {
		return len(goals) == n+1 && !goals[n].Cancelled && slices.Equal(b.Goals, goals[:n])
	}
	changed := false
	for i, g := range goals {
		old := b.Goals[i]
		if old == g {
			continue
		}
		done := b.verified(old.ID)
		if changed || old.Cancelled || old.ID != g.ID || g.Required < done || g.Required > old.Required ||
			g.Cancelled && (done != 0 || g.Required != old.Required) {
			return false
		}
		changed = true
	}
	return changed
}

// The sealed checkpoint commits to the device-bound authorization, current
// ticket, ordered object identities and per-action evidence across revisions.
// This is checked before preflight as well as before accepting an outcome.
func (c *controlPlane) batchCommitment(run *planV2Run) string {
	t := &run.Trace
	p := run.Pending
	if t.FolderV1.Batch.Terminal != "" {
		p = planV2Pending{}
	}
	return c.planV2MAC("saf-groups-checkpoint/v1", t.TenantID, t.DeviceID, t.TaskID, t.sessionName(), run.Session.RootScope, run.Session.ID, t.Revision,
		run.Step, p.ID, p.Action, p.FolderGoal, p.Checked, p.IssuedAt, t.FolderV1, t.Steps)
}

func (c *controlPlane) verifyBatchSnapshot(ctx context.Context, tx *sql.Tx, run *planV2Run) error {
	if run.Session == nil || run.Trace.FolderV1 == nil || run.Trace.FolderV1.Batch == nil {
		return errPlanV2Stale
	}
	s := run.Session
	var tree []byte
	if err := tx.QueryRowContext(ctx, `SELECT goal_tree FROM control_plan_v2_checkpoint WHERE task_id=? AND checkpoint_id=?`,
		run.Trace.TaskID, s.ID).Scan(&tree); err != nil {
		return err
	}
	if c.openPlanV2Memory(run.Trace, "tree", s.ID, tree, &s.Tree) != nil || s.Tree.GroupCommitment != c.batchCommitment(run) {
		return errPlanV2Stale
	}
	if run.Trace.State == stateVerified && run.Trace.FolderV1.Batch.Terminal == "" {
		return errPlanV2Stale
	}
	if b := run.Trace.FolderV1.Batch; b.Terminal != "" {
		_, want := b.outcomes()
		if run.Trace.State != want || run.Trace.Confirmed != (want == stateVerified) || run.Trace.Guarded || run.Trace.Unresolved != 0 {
			return errPlanV2Stale
		}
	}
	return run.checkFolderLedger(ctx, tx)
}

// The status endpoint is also available to a read-only owner. It must not
// return verified just because the number of ledger rows looks plausible.
func (c *controlPlane) verifiedBatchProjection(ctx context.Context, tx *sql.Tx, task string, step int) bool {
	run := planV2Run{Step: step}
	var raw, scope string
	err := tx.QueryRowContext(ctx, `SELECT p.trace_json,t.request_hash,t.created_at
 FROM control_plan_v2 p JOIN control_tasks t ON t.id=p.task_id
 WHERE p.task_id=? AND p.state='VERIFIED_DONE' AND p.invalidated=0
 AND t.device_id=json_extract(p.trace_json,'$.DeviceID') AND t.tenant_id=json_extract(p.trace_json,'$.TenantID')`, task).Scan(&raw, &scope, &run.Created)
	return err == nil && json.Unmarshal([]byte(raw), &run.Trace) == nil && run.Trace.TaskID == task &&
		run.Trace.State == stateVerified && run.loadPlanV2Session(ctx, tx, scope) == nil && c.verifyBatchSnapshot(ctx, tx, &run) == nil
}

// A legacy status reader did not negotiate the typed terminal vocabulary.
// The authenticated, signed step acknowledgement retains the exact verdict.
func legacyGroupState(state string) string {
	if state == statePartial || state == stateFalse {
		return stateFailed
	}
	return state
}

func (c *controlPlane) checkBatch(ctx context.Context, tx *sql.Tx, in *planV2Input, run *planV2Run) error {
	if e := c.verifyBatchSnapshot(ctx, tx, run); e != nil {
		return e
	}
	t, p := &run.Trace, &run.Pending
	prior, f := t.FolderV1, in.FolderV1
	b := prior.Batch
	if t.State != stateRunning {
		// Exact signed terminal retransmission only. No old ticket can be
		// resurrected and a semantically different frame must not re-credit.
		if b.Terminal == "" || b.Terminal != digest(string(in.folderChallenge())) {
			return errPlanV2Stale
		}
		return nil
	}
	if t.Guarded || t.Unresolved != 0 || b.Terminal != "" || run.Step < 1 || len(prior.Objects) != run.Step-1 ||
		len(b.Owners) != len(prior.Objects) || in.GoalRevision != t.Revision || in.CheckpointID != run.Session.ID ||
		t.AppPackage != in.Package || t.AppVersion != in.Version || prior.Root != f.Root || prior.Required != f.Required ||
		p.Action != folderAction || p.LocalOnly || p.IssuedAt <= 0 {
		return errPlanV2Stale
	}
	next, _ := b.outcomes()
	if next == "" || p.FolderGoal != next {
		return errPlanV2Stale
	}
	if f.Operation == "next" {
		if !p.Checked || in.Step != run.Step+1 || in.Receipt == nil || in.Receipt.ActionID != p.ID ||
			!slices.Equal(b.Goals, f.Goals) || !slices.Equal(prior.Objects, f.Objects[:run.Step-1]) ||
			!slices.Equal(b.Owners, f.Owners[:run.Step-1]) || f.Owners[run.Step-1] != next {
			return errPlanV2Stale
		}
		return nil
	}
	now := c.now()
	if p.Checked || !run.planV2Live(now) || now.UnixMilli() < p.IssuedAt || now.UnixMilli()-p.IssuedAt > planV2TTL.Milliseconds() ||
		in.Step != run.Step || f.Pending != p.ID || !slices.Equal(b.Owners, f.Owners) || !slices.Equal(prior.Objects, f.Objects) ||
		f.Operation == "settle" && !slices.Equal(b.Goals, f.Goals) ||
		f.Operation == "revise" && (t.Revision >= 8 || !b.mayRevise(f.Goals)) {
		return errPlanV2Stale
	}
	return nil
}

// Called inside the same transaction as checkpoint/step replacement.
// A consumed ticket cannot reach this branch, even when its receipt is lost.
func (c *controlPlane) editBatch(ctx context.Context, tx *sql.Tx, in *planV2Input, run *planV2Run) error {
	t, s, f := &run.Trace, run.Session, in.FolderV1
	b := t.FolderV1.Batch
	if f.Operation == "revise" {
		t.Revision++
		t.RevisionStep = in.Step
		s.Tree.Revisions = append(s.Tree.Revisions, planV2Revision{t.Revision, in.Step, "saf_subgoals_v1"})
		b.Goals = slices.Clone(f.Goals)
	}
	next, verdict := b.outcomes()
	if next != "" && f.Operation == "revise" {
		return nil // normal same-step replan rotates the unspent ticket
	}
	if e := checkBatchGate(ctx, tx, t.TaskID); e != nil {
		return e
	}
	code := ""
	if verdict == statePartial || verdict == stateFalse {
		code = "TERMINAL_EVIDENCE_INCOMPLETE"
	}
	if verdict == stateCancelled {
		code = "CANCELLED"
	}
	t.Confirmed = verdict == stateVerified
	b.Terminal = digest(string(in.folderChallenge()))
	// Observe the signed set, not an invented write for the retired ticket.
	t.Steps = append(t.Steps, planV2TraceStep{Number: run.Step, ActionType: groupReadback, AppPackage: t.AppPackage,
		Result: "VERIFIED", EvidenceID: run.Pending.ID, FolderRevision: t.Revision, FolderProof: b.Terminal})
	if err := run.recordPlanV2Receipt(ctx, tx); err != nil {
		return err
	}
	if err := c.sealBatchResult(ctx, tx, run); err != nil {
		return err
	}
	return c.finishPlanV2(ctx, tx, run, verdict, code, "device_terminal_feedback", nil)
}

func checkBatchGate(ctx context.Context, tx *sql.Tx, task string) error {
	verdict, err := terminalEvidenceVerdict(ctx, tx, task)
	if err != nil {
		return err
	}
	if verdict != stateVerified {
		return planV2Error{409, "TERMINAL_EVIDENCE_INCOMPLETE"}
	}
	return nil
}

func (c *controlPlane) sealBatchResult(ctx context.Context, tx *sql.Tx, run *planV2Run) error {
	s, t := run.Session, &run.Trace
	s.Tree.GroupCommitment = c.batchCommitment(run)
	blob, err := c.sealPlanV2Memory(*t, "tree", s.ID, s.Tree)
	if err != nil {
		return err
	}
	return requireHoldUpdate(tx.ExecContext(ctx, `UPDATE control_plan_v2_checkpoint SET goal_tree=?,goal_revision_id=?
 WHERE task_id=? AND checkpoint_id=? AND goal_revision_id=? AND step_no=?`, blob, t.Revision-t.RevisionBase,
		t.TaskID, s.ID, s.priorRevision, run.Step-t.SessionBase))
}
