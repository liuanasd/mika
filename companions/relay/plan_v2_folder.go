package main

import (
	"context"
	"crypto/ecdsa"
	"crypto/sha256"
	"database/sql"
	"encoding/base64"
	"encoding/json"
	"errors"
	"slices"
	"strconv"
	"strings"
)

// Closed native primitive: a user-picked, local tree, N new empty directories,
// fixed ordinal names. It cannot address a path, another goal or an app. The
// device signs its own independent provider readbacks, NOT a model assertion.
// As with any native witness, this trusts an uncompromised enrolled app/OS.
const folderAction = "saf_mkdir_v1"

type folderWitnessV1 struct {
	Mode      string        `json:"mode,omitempty"`
	Operation string        `json:"operation,omitempty"`
	Pending   string        `json:"pending,omitempty"`
	Goals     []folderGroup `json:"goals,omitempty"`
	Owners    []string      `json:"owners,omitempty"`
	Root      string        `json:"root"`
	Required  int           `json:"required"`
	Objects   []string      `json:"objects"`
	Signature string        `json:"signature"`
}

// Opaque, task-randomized HMACs only. Serialized atomically with the step
// ledger and pending action. Never store a document URI/name or display label.
type folderProgressV1 struct {
	Batch    *folderBatch `json:",omitempty"`
	Root     string
	Required int
	Objects  []string
}

func (in *planV2Input) validFolder() bool {
	f := in.FolderV1
	if f.Required < 1 || f.Required > 8 || in.Goal != "在我选的目录中新建"+strconv.Itoa(f.Required)+"个空文件夹" ||
		!in.validCheckpoint() || in.RevisionNote != "" || in.ResumeHeld || in.ResumeOf != "" ||
		!planV2TaskID.MatchString(in.TaskID) || !planV2Frame.MatchString(in.FrameID) ||
		!planV2Dashboard(in.Package) || !safeVersion(in.Version) || len(in.Version) > 32 ||
		in.Step < 1 || in.Step > 9 || f.Objects == nil || len(f.Objects) != in.Step-1 ||
		!validDigest(f.Root) || len(f.Signature) > 128 || f.Signature == "" ||
		len(in.Apps) != 0 || in.Foreground != nil || len(in.Controls) != 0 || len(in.Capabilities) != 0 ||
		in.Level != "" || len(in.Image) != 0 || in.Burst != nil || in.Learn || in.Reuse || in.Epoch != 0 ||
		in.RevisionExpiry != 0 || in.RevisionDistill != "" || in.RevisionReuse != "" || in.ROMFamily != "" || in.AndroidAPI != 0 {
		return false
	}
	for i, tag := range f.Objects {
		if !validDigest(tag) || tag == f.Root || slices.Contains(f.Objects[:i], tag) {
			return false
		}
	}
	if in.grouped() {
		return in.validGroupRequest()
	}
	if in.GoalRevision != 1 || in.Step > f.Required+1 || f.Mode != "" || f.Operation != "" || f.Pending != "" || f.Goals != nil || f.Owners != nil {
		return false
	}
	r := in.Receipt
	if in.Step == 1 {
		return r == nil && in.CheckpointID == ""
	}
	return r != nil && planV2ActionID.MatchString(r.ActionID) && r.Result == "VERIFIED" && r.Reason == "" && r.Resource == ""
}

// Unambiguous fixed grammar. The signing device is obtained from the currently
// authenticated tenant/device transaction, not a key or id from this message.
func (in *planV2Input) folderChallenge() []byte {
	f := in.FolderV1
	action := ""
	if in.Receipt != nil {
		action = in.Receipt.ActionID
	}
	lines := []string{"mika/saf-mkdir/v1", in.TaskID, in.Package, in.Version, in.Goal,
		strconv.Itoa(in.GoalRevision), in.CheckpointID, strconv.Itoa(in.Step), in.FrameID, action,
		f.Root, strconv.Itoa(f.Required), strings.Join(f.Objects, ",")}
	if in.grouped() {
		lines[0] = "mika/saf-mkdir/subgoals/v1"
		lines = append(lines, f.Operation, f.Pending, f.groupBinding(), strings.Join(f.Owners, ","))
	}
	return []byte(strings.Join(lines, "\n"))
}

func (c *controlPlane) checkFolder(ctx context.Context, tx *sql.Tx, id controlIdentity, in *planV2Input, run *planV2Run, fresh bool) error {
	if in.FolderV1 == nil {
		if run.Trace.FolderV1 != nil {
			return errPlanV2Stale
		}
		return nil
	}
	if id.version < 89 || in.Version != strconv.Itoa(id.version) || id.owner || id.cutoverOnly || !in.validFolder() {
		return errPlanV2Stale
	}
	f := in.FolderV1
	if fresh {
		if in.Step != 1 || in.CheckpointID != "" || in.grouped() && f.Operation != "next" {
			return errPlanV2Stale
		}
	} else if !in.grouped() {
		t := &run.Trace
		prev := t.FolderV1
		if prev == nil || prev.Batch != nil || run.Step < 1 || run.Session == nil || t.Revision != 1 || prev.Root != f.Root || prev.Required != f.Required ||
			t.AppPackage != in.Package || t.AppVersion != in.Version || run.Step+1 != in.Step || t.Guarded || t.Unresolved != 0 {
			return errPlanV2Stale
		}
		if t.State == stateRunning {
			if !run.Pending.Checked || run.Pending.Action != folderAction || len(prev.Objects) != run.Step-1 ||
				!slices.Equal(prev.Objects, f.Objects[:run.Step-1]) {
				return errPlanV2Stale
			}
		} else if t.State != stateVerified || !t.Confirmed || run.Step != f.Required || !slices.Equal(prev.Objects, f.Objects) {
			return errPlanV2Stale
		}
	}
	var der []byte
	err := tx.QueryRowContext(ctx, `SELECT i.public_key FROM control_device_identities i JOIN control_devices d ON d.id=i.device_id WHERE i.device_id=? AND d.tenant_id=? AND d.revoked=0`, id.id, id.tenant).Scan(&der)
	if errors.Is(err, sql.ErrNoRows) {
		return errPlanV2Auth
	}
	if err != nil {
		return err
	}
	key, _, _, ok := parseDeviceKey(base64.StdEncoding.EncodeToString(der))
	signature, err := base64.StdEncoding.Strict().DecodeString(f.Signature)
	digest := sha256.Sum256(in.folderChallenge())
	if !ok || err != nil || !ecdsa.VerifyASN1(key, digest[:], signature) {
		return errPlanV2Auth
	}
	if !fresh {
		if in.grouped() {
			return c.checkBatch(ctx, tx, in, run)
		}
		return run.checkFolderLedger(ctx, tx)
	}
	return nil
}

func (run *planV2Run) checkFolderLedger(ctx context.Context, tx *sql.Tx) error {
	t := &run.Trace
	f := t.FolderV1
	n := len(f.Objects)
	if f.Batch != nil {
		if len(f.Batch.Owners) != n {
			return errPlanV2Stale
		}
		if f.Batch.Terminal != "" && len(t.Steps) == n+1 && t.Steps[n].ActionType == groupReadback {
			n++
		}
	}
	if len(t.Steps) != n {
		return errPlanV2Stale
	}
	// An action must appear exactly once, in order, in both the durable
	// transaction ledger and the immutable prefix signed by the device.
	rows, err := tx.QueryContext(ctx, `SELECT step_no,goal_revision_id,action_id,receipt_json
 FROM control_plan_v2_ledger WHERE task_id=? ORDER BY step_no LIMIT 10`, t.TaskID)
	if err != nil {
		return err
	}
	defer rows.Close()
	seen := map[string]bool{run.Pending.ID: true}
	i := 0
	for rows.Next() {
		var no, rev int
		var id, raw string
		if err = rows.Scan(&no, &rev, &id, &raw); err != nil {
			return err
		}
		if i >= n || no != i+1 || seen[id] || !planV2ActionID.MatchString(id) {
			return errPlanV2Stale
		}
		step := t.Steps[i]
		var row planV2TraceStep
		if json.Unmarshal([]byte(raw), &row) != nil || step != row || step.Number != no || step.EvidenceID != id || step.Result != "VERIFIED" {
			return errPlanV2Stale
		}
		if f.Batch == nil {
			if rev != 1 {
				return errPlanV2Stale
			}
		} else {
			want, err := json.Marshal(step)
			if err != nil || string(want) != raw || rev != step.FolderRevision || rev < 1 || rev > t.Revision || !validDigest(step.FolderProof) {
				return errPlanV2Stale
			}
		}
		if i < len(f.Objects) {
			if step.ActionType != folderAction || step.FolderObject != f.Objects[i] || f.Batch != nil && step.FolderGoal != f.Batch.Owners[i] {
				return errPlanV2Stale
			}
		} else if step.FolderObject != "" || step.FolderProof != f.Batch.Terminal {
			return errPlanV2Stale
		}
		seen[id] = true
		i++
	}
	if err = rows.Err(); err != nil {
		return err
	}
	if i != n {
		return errPlanV2Stale
	}
	return nil
}

// Receipt admission has already verified the exact signed prefix, checkpoint,
// spent ticket, new object, live lease and device. A prior verified action by
// itself is never the final result: every response re-reads the entire set.
func (run *planV2Run) acceptFolder(ctx context.Context, tx *sql.Tx, in *planV2Input) (string, error) {
	t := &run.Trace
	f := t.FolderV1
	if f == nil || run.Step < 1 || len(f.Objects) != run.Step-1 || len(in.FolderV1.Objects) != run.Step ||
		run.Pending.Action != folderAction || !run.Pending.Checked || len(t.Steps) != run.Step-1 {
		return "", errPlanV2Stale
	}
	f.Objects = slices.Clone(in.FolderV1.Objects)
	if b := f.Batch; b != nil {
		b.Owners = slices.Clone(in.FolderV1.Owners)
		next, state := b.outcomes()
		if next != "" {
			return stateRunning, nil
		}
		if state != stateVerified {
			return "", errPlanV2Stale
		}
		b.Terminal = digest(string(in.folderChallenge()))
	} else {
		if len(f.Objects) < f.Required {
			return stateRunning, nil
		}
		verdict, _ := verifyTerminalEvidence([]GoalSubItem{{ID: folderAction, RequiredCount: f.Required, VerifiedCount: len(f.Objects)}})
		if verdict != stateVerified || len(f.Objects) != f.Required {
			return "", errPlanV2Stale
		}
	}
	if err := checkBatchGate(ctx, tx, t.TaskID); err != nil {
		return "", err
	}
	t.Confirmed = true
	return stateVerified, nil
}
