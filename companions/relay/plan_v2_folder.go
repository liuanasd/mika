package main

import (
	"context"
	"crypto/ecdsa"
	"crypto/sha256"
	"database/sql"
	"encoding/base64"
	"errors"
	"net/http"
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
	Root      string   `json:"root"`
	Required  int      `json:"required"`
	Objects   []string `json:"objects"`
	Signature string   `json:"signature"`
}

// Opaque, task-randomized HMACs only. Serialized atomically with the step
// ledger and pending action. Never store a document URI/name or display label.
type folderProgressV1 struct {
	Root     string
	Required int
	Objects  []string
}

func (in *planV2Input) validFolder() bool {
	f := in.FolderV1
	if f.Required < 1 || f.Required > 8 || in.Goal != "在我选的目录中新建"+strconv.Itoa(f.Required)+"个空文件夹" ||
		in.GoalRevision != 1 || !in.validCheckpoint() || in.RevisionNote != "" || in.ResumeHeld || in.ResumeOf != "" ||
		!planV2TaskID.MatchString(in.TaskID) || !planV2Frame.MatchString(in.FrameID) ||
		!planV2Dashboard(in.Package) || !safeVersion(in.Version) || len(in.Version) > 32 ||
		in.Step < 1 || in.Step > f.Required+1 || f.Objects == nil || len(f.Objects) != in.Step-1 ||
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
	return []byte(strings.Join([]string{"mika/saf-mkdir/v1", in.TaskID, in.Package, in.Version, in.Goal,
		strconv.Itoa(in.GoalRevision), in.CheckpointID, strconv.Itoa(in.Step), in.FrameID, action,
		f.Root, strconv.Itoa(f.Required), strings.Join(f.Objects, ",")}, "\n"))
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
		if in.Step != 1 {
			return errPlanV2Stale
		}
	} else {
		t := &run.Trace
		prev := t.FolderV1
		if prev == nil || run.Step < 1 || run.Session == nil || t.Revision != 1 || prev.Root != f.Root || prev.Required != f.Required ||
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
		return run.checkFolderLedger(ctx, tx)
	}
	return nil
}

func (run *planV2Run) checkFolderLedger(ctx context.Context, tx *sql.Tx) error {
	t := &run.Trace
	f := t.FolderV1
	if len(t.Steps) != len(f.Objects) {
		return errPlanV2Stale
	}
	// Compare each durable row to the signed prefix AND the original spent
	// ticket, not just count(*). A damaged partial state cannot unlock a new write.
	rows, err := tx.QueryContext(ctx, `SELECT step_no,goal_revision_id,action_id,
      json_extract(receipt_json,'$.EvidenceID'), json_extract(receipt_json,'$.FolderObject'),
      json_extract(receipt_json,'$.ActionType'), json_extract(receipt_json,'$.Result')
      FROM control_plan_v2_ledger WHERE task_id=? ORDER BY step_no LIMIT 9`, t.TaskID)
	if err != nil {
		return err
	}
	defer rows.Close()
	seen := map[string]bool{run.Pending.ID: true}
	n := 0
	for rows.Next() {
		var no, rev int
		var id, evidence, obj, kind, result string
		if err = rows.Scan(&no, &rev, &id, &evidence, &obj, &kind, &result); err != nil {
			return err
		}
		if n >= len(t.Steps) || no != n+1 || rev != 1 || id != evidence || seen[id] || !planV2ActionID.MatchString(id) ||
			obj != f.Objects[n] || kind != folderAction || result != "VERIFIED" {
			return errPlanV2Stale
		}
		s := t.Steps[n]
		if s.Number != no || s.ActionType != kind || s.Result != result || s.EvidenceID != id || s.FolderObject != obj {
			return errPlanV2Stale
		}
		seen[id] = true
		n++
	}
	if err = rows.Err(); err != nil {
		return err
	}
	if n != len(t.Steps) {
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
	if len(f.Objects) < f.Required {
		return stateRunning, nil
	}
	// Existing durable gates remain mandatory.
	v, err := terminalEvidenceVerdict(ctx, tx, t.TaskID)
	if err != nil {
		return "", err
	}
	if v != stateVerified {
		return "", planV2Error{http.StatusConflict, "TERMINAL_EVIDENCE_INCOMPLETE"}
	}
	v, _ = verifyTerminalEvidence([]GoalSubItem{{ID: folderAction, RequiredCount: f.Required, VerifiedCount: len(f.Objects)}})
	t.Confirmed = v == stateVerified
	return v, nil
}
