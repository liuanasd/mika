package main

import (
	"context"
	"crypto/ecdsa"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"slices"
	"strings"
	"testing"
	"time"
)

// Authenticated production handlers and disposable SQLite. These tests prove
// protocol invariants, not the physical SAF grant or an Android device.
type groupWire struct {
	cancelWireFixture
	key *ecdsa.PrivateKey
	now time.Time
	seq int
}

func newGroupWire(t *testing.T, first int) (*groupWire, planV2Input) {
	t.Helper()
	g := installGateway(t)
	device := newTestInstallation(t)
	token, id := device.register(t, g, device.fp, 200)
	h := &groupWire{cancelWireFixture: cancelWireFixture{t, g, token, id, device.fp, "89"}, key: device.key, now: time.Now()}
	g.control.now = func() time.Time { return h.now }
	in := planV2Input{TaskID: "task_" + strings.Repeat("d", 32), Step: 1, FrameID: h.frame(),
		Package: "com.wangzan101.mika.dev", Version: "89", GoalRevision: 1,
		Goal: "在我选的目录中新建3个空文件夹", FolderV1: &folderWitnessV1{
			Mode: groupedFolders, Operation: "next", Root: digest("opaque-root"), Required: 3, Objects: []string{},
			Goals: []folderGroup{{ID: "sg_" + strings.Repeat("a", 32), Required: first}, {ID: "sg_" + strings.Repeat("b", 32), Required: 3 - first}}}}
	return h, in
}

func (h *groupWire) frame() string {
	h.seq++
	return fmt.Sprintf("%032x", h.seq)
}

func (h *groupWire) sign(in *planV2Input, key *ecdsa.PrivateKey) {
	h.t.Helper()
	sum := sha256.Sum256(in.folderChallenge())
	sig, e := ecdsa.SignASN1(rand.Reader, key, sum[:])
	if e != nil {
		h.t.Fatal(e)
	}
	in.FolderV1.Signature = base64.StdEncoding.EncodeToString(sig)
}

func (h *groupWire) send(in planV2Input, status int) string {
	h.t.Helper()
	h.now = h.now.Add(550 * time.Millisecond)
	h.sign(&in, h.key)
	return h.post("agent/step", "v2", false, &in, status)
}

func (h *groupWire) status(in planV2Input, id string, status int) string {
	h.t.Helper()
	h.now = h.now.Add(550 * time.Millisecond)
	return h.post("tasks/state", "v2", false, map[string]string{"task_id": in.TaskID, "action_id": id, "state": "STATUS"}, status)
}

func (h *groupWire) ticket(in planV2Input, index, revision int) planV2Output {
	h.t.Helper()
	var out planV2Output
	if json.Unmarshal([]byte(h.send(in, 200)), &out) != nil || out.Type != folderAction || out.OutcomeMode != groupedFolders ||
		out.SubgoalID != in.FolderV1.Goals[index].ID || out.Step != in.Step || out.FrameID != in.FrameID ||
		out.GoalRevision != revision || !planV2CP.MatchString(out.CheckpointID) || out.CheckpointID == in.CheckpointID ||
		!planV2ActionID.MatchString(out.ActionID) || out.ActionID == in.FolderV1.Pending || out.FolderRoot != in.FolderV1.Root {
		h.t.Fatal("ticket does not bind the expected group, checkpoint and revision")
	}
	return out
}

func (h *groupWire) follow(in planV2Input, out planV2Output, op string) planV2Input {
	f := *in.FolderV1
	f.Goals = slices.Clone(f.Goals)
	f.Objects = slices.Clone(f.Objects)
	f.Owners = slices.Clone(f.Owners)
	in.FolderV1 = &f
	in.FrameID = h.frame()
	in.CheckpointID, in.GoalRevision = out.CheckpointID, out.GoalRevision
	f.Operation, f.Pending = op, out.ActionID
	in.Receipt = nil
	if op == "next" {
		in.Step++
		f.Pending = ""
		f.Objects = append(f.Objects, digest(fmt.Sprintf("object-%d", out.Step)))
		f.Owners = append(f.Owners, out.SubgoalID)
		in.Receipt = &planV2Receipt{ActionID: out.ActionID, Result: "VERIFIED"}
	}
	return in
}

func (h *groupWire) terminal(in planV2Input, verdict string, rev, objects int) {
	h.t.Helper()
	var result map[string]any
	raw := h.send(in, 200)
	if json.Unmarshal([]byte(raw), &result) != nil || len(result) != 7 || result["state"] != verdict ||
		result["goal_revision_id"] != float64(rev) || result["checkpoint_id"] != in.CheckpointID ||
		result["outcome_mode"] != groupedFolders || result["checkpoint_mode"] != "TERMINAL" ||
		result["step"] != float64(in.Step) || result["task_id"] != in.TaskID || h.send(in, 200) != raw {
		h.t.Fatalf("wrong or non-idempotent terminal: %s", raw)
	}
	expectedActions := objects
	if in.FolderV1.Operation != "next" {
		expectedActions++ // one signed recheck, not a directory creation
	}
	var status string
	var count, actions, reports int
	var confirmed bool
	err := h.g.control.store.db.QueryRow(`SELECT t.status,json_extract(p.trace_json,'$.Confirmed'),
 count(DISTINCT json_extract(l.receipt_json,'$.FolderObject')),count(DISTINCT l.action_id),
 (SELECT COUNT(*) FROM control_feedback WHERE task_id=t.id)
 FROM control_tasks t JOIN control_plan_v2 p ON p.task_id=t.id JOIN control_plan_v2_ledger l ON t.id=l.task_id
 WHERE t.id=? GROUP BY t.id`, in.TaskID).Scan(&status, &confirmed, &count, &actions, &reports)
	if err != nil || status != verdict || confirmed != (verdict == stateVerified) || count != objects || reports != 1 ||
		actions != expectedActions {
		h.t.Fatalf("state=%s count=%d actions=%d reports=%d confirmed=%t err=%v", status, count, actions, reports, confirmed, err)
	}
	in.FrameID = h.frame()
	h.send(in, 409) // a different frame is not a terminal retransmission
	projection := h.lookup("tasks/status?task_id="+in.TaskID, false, 200)
	if projection["status"] != legacyGroupState(verdict) || projection["outcome_mode"] != nil {
		h.t.Fatalf("wrong diagnostic projection: %v", projection["status"])
	}
	legacy := h.status(in, "", 200)
	if strings.Contains(legacy, "outcome_mode") || strings.Contains(legacy, statePartial) || strings.Contains(legacy, stateFalse) ||
		(verdict == statePartial || verdict == stateFalse) && !strings.Contains(legacy, `"state":"FAILED"`) {
		h.t.Fatalf("unnegotiated status: %s", legacy)
	}
}

func TestSignedGroupBindingAndRevisionHTTP(t *testing.T) {
	h, in := newGroupWire(t, 1)
	h.version, in.Version = "88", "88"
	h.send(in, 409)
	h.version, in.Version = "89", "89"
	h.sign(&in, newTestInstallation(t).key)
	h.post("agent/step", "v2", false, &in, 401)
	in.FolderV1.Mode = ""
	h.send(in, 400)
	in.FolderV1.Mode = groupedFolders
	a := h.ticket(in, 0, 1)
	pending := h.follow(in, a, "next")
	h.send(pending, 409) // no write without one-shot preflight
	if !strings.Contains(h.status(in, a.ActionID, 200), `"checkpoint_mode":"RECEIPT"`) {
		t.Fatal("missing consumed-ticket fence")
	}
	h.status(in, a.ActionID, 409)
	_, state, _, effect, err := deviceLockSnapshot(context.Background(), h.g.control.store.db, controlIdentity{id: h.device, tenant: "default"})
	if err != nil || state != stateRunning || effect != "UNKNOWN" {
		t.Fatalf("lost ack: %s %s %v", state, effect, err)
	}
	h.send(h.follow(in, a, "settle"), 409)
	edit := h.follow(in, a, "revise")
	edit.FolderV1.Goals[1].Required = 1
	h.send(edit, 409)
	bad := h.follow(in, a, "next")
	h.sign(&bad, h.key)
	bad.FolderV1.Owners[0] = bad.FolderV1.Goals[1].ID
	h.post("agent/step", "v2", false, &bad, 401)
	h.send(bad, 409)
	bad = h.follow(in, a, "next")
	bad.FolderV1.Root = digest("replaced")
	h.send(bad, 409)
	bad = h.follow(in, a, "next")
	bad.FolderV1.Mode, bad.FolderV1.Operation, bad.FolderV1.Owners, bad.FolderV1.Goals = "", "", nil, nil
	h.send(bad, 409)
	bad = h.follow(in, a, "next")
	bad.Receipt.Result = "APPLIED"
	h.send(bad, 400)
	in = pending
	b := h.ticket(in, 1, 1)
	h.send(in, 409) // intermediate replay must not issue another permit
	bad = h.follow(in, b, "revise")
	bad.FolderV1.Goals[0].Cancelled = true
	h.send(bad, 409)
	bad = h.follow(in, b, "revise")
	bad.FolderV1.Goals[0], bad.FolderV1.Goals[1] = bad.FolderV1.Goals[1], bad.FolderV1.Goals[0]
	h.send(bad, 409)
	bad = h.follow(in, b, "revise")
	bad.FolderV1.Goals[1].Required = 1
	bad.FolderV1.Goals = append(bad.FolderV1.Goals, folderGroup{ID: "sg_" + strings.Repeat("c", 32), Required: 1})
	h.send(bad, 409) // no batch of multiple edits in one owner revision
	bad = h.follow(in, b, "revise")
	bad.FolderV1.Owners[0] = b.SubgoalID
	bad.FolderV1.Goals[1].Required = 1
	h.send(bad, 409)
	in = h.follow(in, b, "revise")
	in.FolderV1.Goals[1].Required = 1
	b2 := h.ticket(in, 1, 2)
	h.status(in, b.ActionID, 409)
	h.send(in, 409)
	in = h.follow(in, b2, "revise")
	in.FolderV1.Goals = append(in.FolderV1.Goals, folderGroup{ID: "sg_" + strings.Repeat("c", 32), Required: 1})
	b3 := h.ticket(in, 1, 3)
	in = h.follow(in, b3, "revise")
	in.FolderV1.Goals[2].Cancelled = true
	b4 := h.ticket(in, 1, 4)
	bad = h.follow(in, b4, "revise")
	bad.FolderV1.Goals[2].Cancelled = false
	h.send(bad, 409)
	bad = h.follow(in, b4, "revise")
	bad.FolderV1.Goals = append(bad.FolderV1.Goals, bad.FolderV1.Goals[2])
	h.send(bad, 400)
	h.status(in, b4.ActionID, 200)
	bad = h.follow(in, b4, "next")
	bad.FolderV1.Objects[1] = bad.FolderV1.Objects[0]
	h.send(bad, 400) // same object in another group
	bad = h.follow(in, b4, "next")
	bad.FolderV1.Objects[0] = digest("replacement")
	h.send(bad, 409)
	bad = h.follow(in, b4, "next")
	bad.Receipt.ActionID = b.ActionID
	h.send(bad, 409)
	bad = h.follow(in, b4, "next")
	bad.GoalRevision = 3
	h.send(bad, 409)
	in = h.follow(in, b4, "next")
	h.terminal(in, stateVerified, 4, 2)
	var revisions string
	if e := h.g.control.store.db.QueryRow(`SELECT group_concat(goal_revision_id, ',') FROM
 (SELECT goal_revision_id FROM control_plan_v2_ledger WHERE task_id=? ORDER BY step_no)`, in.TaskID).Scan(&revisions); e != nil || revisions != "1,4" {
		t.Fatalf("previous evidence was changed or counted twice: %v %q", e, revisions)
	}
	if _, e := h.g.control.store.db.Exec(`UPDATE control_plan_v2_ledger SET receipt_json=json_set(receipt_json,'$.FolderGoal',?) WHERE task_id=? AND step_no=1`, b.SubgoalID, in.TaskID); e != nil {
		t.Fatal(e)
	}
	h.send(in, 409)
	h.status(in, "", 409)
	h.lookup("tasks/status?task_id="+in.TaskID, false, 503)
}

func TestSignedGroupTerminalHTTP(t *testing.T) {
	for _, tc := range []struct {
		first   int
		verdict string
	}{{1, statePartial}, {2, stateFalse}, {1, stateVerified}, {1, stateCancelled}} {
		t.Run(tc.verdict, func(t *testing.T) {
			h, in := newGroupWire(t, tc.first)
			a := h.ticket(in, 0, 1)
			if tc.verdict == stateCancelled {
				in = h.follow(in, a, "revise")
				in.FolderV1.Goals[0].Cancelled = true
				a = h.ticket(in, 1, 2)
				in = h.follow(in, a, "revise")
				in.FolderV1.Goals[1].Cancelled = true
				h.terminal(in, tc.verdict, 3, 0)
				return
			}
			h.status(in, a.ActionID, 200)
			in = h.follow(in, a, "next")
			b := h.ticket(in, 2-tc.first, 1)
			if tc.verdict == stateVerified {
				in = h.follow(in, b, "revise")
				in.FolderV1.Goals[1].Cancelled = true
				h.terminal(in, tc.verdict, 2, 1)
			} else {
				h.terminal(h.follow(in, b, "settle"), tc.verdict, 1, 1)
			}
			h.status(in, b.ActionID, 409)
		})
	}
}

func TestSignedGroupAtomicFailureHTTP(t *testing.T) {
	h, in := newGroupWire(t, 1)
	db := h.g.control.store.db
	exec := func(q string, args ...any) {
		t.Helper()
		if _, e := db.Exec(q, args...); e != nil {
			t.Fatal(e)
		}
	}
	a := h.ticket(in, 0, 1)
	edit := h.follow(in, a, "revise")
	edit.FolderV1.Goals[1].Required = 1
	exec(`CREATE TEMP TRIGGER test_abort_revision BEFORE UPDATE OF goal_revision_id ON control_plan_v2_checkpoint
 WHEN NEW.goal_revision_id=2 BEGIN SELECT RAISE(ABORT,'fixture'); END`)
	h.send(edit, 503)
	exec("DROP TRIGGER test_abort_revision")
	// The transaction rolled back: no changed revision and original ticket still bound.
	h.status(in, a.ActionID, 200)
	exec(`UPDATE control_plan_v2 SET pending_json=json_set(pending_json,'$.Checked',json('false')) WHERE task_id=?`, in.TaskID)
	h.status(in, a.ActionID, 409) // isolated corruption cannot re-arm
	exec(`UPDATE control_plan_v2 SET pending_json=json_set(pending_json,'$.Checked',json('true')) WHERE task_id=?`, in.TaskID)
	in = h.follow(in, a, "next")
	b := h.ticket(in, 1, 1)
	exec(`UPDATE control_plan_v2_ledger SET receipt_json=json_set(receipt_json,'$.FolderGoal',?) WHERE task_id=?`, b.SubgoalID, in.TaskID)
	h.status(in, b.ActionID, 409)
	h.send(h.follow(in, b, "settle"), 409)
	exec(`UPDATE control_plan_v2_ledger SET receipt_json=json_set(receipt_json,'$.FolderGoal',?) WHERE task_id=?`, a.SubgoalID, in.TaskID)
	exec(`UPDATE control_plan_v2 SET trace_json=json_set(trace_json,'$.FolderV1.Batch.Goals[1].required',1) WHERE task_id=?`, in.TaskID)
	h.status(in, b.ActionID, 409)
}

func TestSignedGroupLateReceiptHTTP(t *testing.T) {
	h, in := newGroupWire(t, 1)
	a := h.ticket(in, 0, 1)
	h.status(in, a.ActionID, 200)
	h.now = h.now.Add(planV2TTL + 16*time.Second)
	proof := h.follow(in, a, "next")
	if !strings.Contains(h.send(proof, 200), `"state":"UNKNOWN"`) {
		t.Fatal("late receipt asserted completion")
	}
	h.status(in, a.ActionID, 409)
	h.send(proof, 409)
	var result string
	var count int
	if e := h.g.control.store.db.QueryRow(`SELECT json_extract(receipt_json,'$.Result'),count(json_extract(receipt_json,'$.FolderObject')) FROM control_plan_v2_ledger WHERE task_id=?`, in.TaskID).Scan(&result, &count); e != nil || count != 0 || result != "UNKNOWN" {
		t.Fatalf("late evidence became credit: status=%q n=%d %v", result, count, e)
	}
}

func TestSignedGroupTaskDeviceAndSessionHTTP(t *testing.T) {
	t.Setenv("MIKA_PLAN_V2_MAX_STEPS", "1")
	h, in := newGroupWire(t, 1)
	other := newTestInstallation(t)
	token, id := other.register(t, h.g, other.fp, 200)
	second := cancelWireFixture{t, h.g, token, id, other.fp, "89"}
	a := h.ticket(in, 0, 1)
	// Another enrolled device does not own this task or its one-shot ticket.
	second.post("tasks/state", "v2", false, map[string]string{"task_id": in.TaskID, "action_id": a.ActionID, "state": "STATUS"}, 404)
	pending := h.follow(in, a, "next")
	h.sign(&pending, other.key)
	second.post("agent/step", "v2", false, &pending, 409)
	h.status(in, a.ActionID, 200)
	h.sign(&pending, h.key)
	pending.FrameID = h.frame()
	h.post("agent/step", "v2", false, &pending, 401)
	pending.TaskID = "task_" + strings.Repeat("e", 32)
	h.send(pending, 409) // cannot begin a new task in the middle of an earlier one
	in = h.follow(in, a, "next")
	b := h.ticket(in, 1, 1)
	bad := h.follow(in, b, "settle")
	bad.CheckpointID = a.CheckpointID
	h.send(bad, 409)
	h.status(in, b.ActionID, 200)
	in = h.follow(in, b, "next")
	b = h.ticket(in, 1, 1)
	h.status(in, b.ActionID, 200)
	in = h.follow(in, b, "next")
	h.terminal(in, stateVerified, 1, 3)
	var epoch int
	var status string
	if e := h.g.control.store.db.QueryRow(`SELECT session_epoch,status FROM control_user_tasks WHERE user_task_id=?`, in.TaskID).Scan(&epoch, &status); e != nil || epoch != 3 || status != stateVerified {
		t.Fatalf("expected three one-ticket sessions with one true completion, got epoch=%d state=%q err=%v", epoch, status, e)
	}
}

func TestSignedGroupFullRevisionLimitAndNoReassignmentHTTP(t *testing.T) {
	h, in := newGroupWire(t, 2)
	a := h.ticket(in, 0, 1)
	h.status(in, a.ActionID, 200)
	in = h.follow(in, a, "next")
	a = h.ticket(in, 0, 1)
	h.status(in, a.ActionID, 200)
	in = h.follow(in, a, "next")
	b := h.ticket(in, 1, 1)
	bad := h.follow(in, b, "revise")
	bad.FolderV1.Goals[0].Required = 1
	h.send(bad, 409)
	bad = h.follow(in, b, "revise")
	bad.FolderV1.Goals[1].Required = 2
	h.send(bad, 409) // increasing an existing group is not an owner command
	for rev := 2; rev <= 8; rev++ {
		in = h.follow(in, b, "revise")
		if rev%2 == 0 {
			in.FolderV1.Goals = append(in.FolderV1.Goals, folderGroup{ID: fmt.Sprintf("sg_%032x", rev), Required: 1})
		} else {
			in.FolderV1.Goals[len(in.FolderV1.Goals)-1].Cancelled = true
		}
		b = h.ticket(in, 1, rev)
	}
	bad = h.follow(in, b, "revise")
	bad.FolderV1.Goals[1].Cancelled = true
	h.send(bad, 409)
	h.terminal(h.follow(in, b, "settle"), statePartial, 8, 2)
}

func TestSignedGroupConsumedStopCannotRestartHTTP(t *testing.T) {
	h, in := newGroupWire(t, 1)
	a := h.ticket(in, 0, 1)
	h.status(in, a.ActionID, 200)
	h.post("tasks/state", "v2", false, map[string]string{"task_id": in.TaskID, "state": stateCancelled}, 200)
	h.send(h.follow(in, a, "next"), 409)
	h.send(h.follow(in, a, "settle"), 409)
	h.status(in, a.ActionID, 409)
	h.send(in, 409)
	var unknown, credits int
	err := h.g.control.store.db.QueryRow(`SELECT json_extract(trace_json,'$.Unresolved'),
 (SELECT count(*) FROM control_plan_v2_ledger WHERE task_id=p.task_id)
 FROM control_plan_v2 p WHERE task_id=? AND state='CANCELLED'`, in.TaskID).Scan(&unknown, &credits)
	if err != nil || unknown != 1 || credits != 0 {
		t.Fatalf("cancel erased uncertainty or invented credit: %d/%d %v", unknown, credits, err)
	}
}

func TestSignedGroupRejectsAmbiguousGoal(t *testing.T) {
	for _, fields := range []string{`"required":1`, `"required":1,"cancelled":null`, `"required":1,"cancelled":false,"cancelled":true`, `"required":1,"Cancelled":true`, `"required":1,"cancelled":false,"verified_count":1`} {
		var g folderGroup
		if json.Unmarshal([]byte(`{"id":"sg_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",`+fields+`}`), &g) == nil {
			t.Fatal("ambiguous, missing or untrusted group field")
		}
	}
}
