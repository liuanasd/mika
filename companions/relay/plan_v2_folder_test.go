package main

import (
	"context"
	"crypto/ecdsa"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// Existing public handlers and temporary SQLite, no Android, upstream or user files.
func TestSignedFolderWitnessHTTP(t *testing.T) {
	g := installGateway(t)
	// Advance the fixture clock, not the production per-device 4/s limit.
	now := time.Now()
	g.control.now = func() time.Time { now = now.Add(300 * time.Millisecond); return now }
	install := newTestInstallation(t)
	token, id := install.register(t, g, install.fp, 200)
	f := cancelWireFixture{t, g, token, id, install.fp, "89"}
	root := t.TempDir()
	in := planV2Input{TaskID: "task_" + strings.Repeat("b", 32), Step: 1, FrameID: fmt.Sprintf("%032x", 1),
		Package: "com.wangzan101.mika.dev", Version: "89", GoalRevision: 1,
		Goal: "在我选的目录中新建2个空文件夹", FolderV1: &folderWitnessV1{Root: digest("opaque-root"), Required: 2, Objects: []string{}}}
	sign := func(i *planV2Input, key *ecdsa.PrivateKey) {
		sum := sha256.Sum256(i.folderChallenge())
		b, err := ecdsa.SignASN1(rand.Reader, key, sum[:])
		if err != nil {
			t.Fatal(err)
		}
		i.FolderV1.Signature = base64.StdEncoding.EncodeToString(b)
	}
	post := func(want int) string { sign(&in, install.key); return f.post("agent/step", "v2", false, &in, want) }
	state := func(act string, want int) string {
		return f.post("tasks/state", "v2", false, map[string]string{"task_id": in.TaskID, "action_id": act, "state": "STATUS"}, want)
	}
	f.version, in.Version = "88", "88"
	post(409) // even a correctly signed extension requires the new protocol
	f.version, in.Version = "89", "89"
	sign(&in, newTestInstallation(t).key)
	f.post("agent/step", "v2", false, &in, 401)
	oldGoal := in.Goal
	in.Goal = "提交2份申请"
	post(400)
	in.Goal = oldGoal
	in.GoalRevision = 2
	post(400)
	in.GoalRevision = 1
	in.Capabilities = []string{"tap"}
	post(400)
	in.Capabilities = nil
	var names []string
	for step := 1; step <= 2; step++ {
		var out planV2Output
		rsp := post(200)
		if json.Unmarshal([]byte(rsp), &out) != nil || out.Type != folderAction || out.Step != step || out.FolderRoot != in.FolderV1.Root ||
			out.FrameID != in.FrameID || out.GoalRevision != 1 || !planV2CP.MatchString(out.CheckpointID) || !planV2ActionID.MatchString(out.ActionID) {
			t.Fatalf("bad ticket at step %d", step)
		}
		if step == 2 {
			_, status, _, effect, err := deviceLockSnapshot(context.Background(), g.control.store.db, controlIdentity{id: id, tenant: "default"})
			if err != nil || status != stateRunning || effect != "UNKNOWN" {
				t.Fatal("partial completion is not a fresh task")
			}
		}
		in.Step++
		in.FrameID = fmt.Sprintf("%032x", in.Step)
		in.CheckpointID = out.CheckpointID
		in.Receipt = &planV2Receipt{ActionID: out.ActionID, Result: "VERIFIED"}
		tag := digest(fmt.Sprintf("opaque-object-%d", step))
		in.FolderV1.Objects = append(in.FolderV1.Objects, tag)
		post(409) // no admission before single-use preflight
		if !strings.Contains(state(out.ActionID, 200), `"checkpoint_mode":"RECEIPT"`) {
			t.Fatal("missing receipt mode")
		}
		state(out.ActionID, 409)
		_, _, _, effect, err := deviceLockSnapshot(context.Background(), g.control.store.db, controlIdentity{id: id, tenant: "default"})
		if err != nil || effect != "UNKNOWN" {
			t.Fatalf("lost ACK not fenced: %s %v", effect, err)
		}
		name := fmt.Sprintf("local-only-%d", step)
		path := filepath.Join(root, name)
		if err = os.Mkdir(path, 0700); err != nil {
			t.Fatal(err)
		}
		names = append(names, path)
		for _, dir := range names {
			entries, err := os.ReadDir(dir)
			if err != nil || len(entries) != 0 {
				t.Fatal("missing or nonempty test object")
			}
		}
		in.Receipt.Result = "APPLIED"
		post(400)
		in.Receipt.Result = "VERIFIED"
		in.CheckpointID = "cp_" + strings.Repeat("a", 32)
		post(409)
		in.CheckpointID = out.CheckpointID
		in.RevisionNote = "改成只读标题"
		post(400)
		in.RevisionNote = ""
		in.FolderV1.Root = digest("other-root")
		post(409)
		in.FolderV1.Root = out.FolderRoot
		in.Receipt.ActionID = "act_" + strings.Repeat("e", 32)
		post(409)
		in.Receipt.ActionID = out.ActionID
		if step == 2 {
			in.FolderV1.Objects[1] = in.FolderV1.Objects[0]
			post(400)
			in.FolderV1.Objects[1] = tag
			prev := in.FolderV1.Objects[0]
			in.FolderV1.Objects[0] = digest("changed")
			post(409)
			in.FolderV1.Objects[0] = prev
		}
		sign(&in, install.key)
		in.FolderV1.Objects[step-1] = digest("tampered")
		f.post("agent/step", "v2", false, &in, 401)
		in.FolderV1.Objects[step-1] = tag
	}
	// A valid signature cannot make an existing but unrelated SQL row count.
	update := func(tag string) {
		res, err := g.control.store.db.Exec(`UPDATE control_plan_v2_ledger SET receipt_json=json_set(receipt_json,'$.FolderObject',?) WHERE task_id=? AND step_no=1`, tag, in.TaskID)
		if err != nil {
			t.Fatal(err)
		}
		if n, err := res.RowsAffected(); err != nil || n != 1 {
			t.Fatal("missing first receipt")
		}
	}
	update(digest("wrong-row"))
	post(409)
	update(in.FolderV1.Objects[0])
	for i := 0; i < 2; i++ {
		if !strings.Contains(post(200), `"state":"VERIFIED_DONE"`) {
			t.Fatal("not verified")
		}
	}
	update(digest("wrong-terminal-row"))
	post(409)
	update(in.FolderV1.Objects[0])
	var status, trace string
	var cnt, objects, reports int
	err := g.control.store.db.QueryRow(`SELECT t.status,p.trace_json,count(DISTINCT l.action_id),
  count(DISTINCT json_extract(l.receipt_json,'$.FolderObject')),
  (SELECT count(*) FROM control_feedback WHERE task_id=t.id)
  FROM control_tasks t JOIN control_plan_v2 p ON t.id=p.task_id JOIN control_plan_v2_ledger l ON t.id=l.task_id WHERE t.id=? GROUP BY t.id`, in.TaskID).
		Scan(&status, &trace, &cnt, &objects, &reports)
	if err != nil || status != stateVerified || cnt != 2 || objects != 2 || reports != 1 ||
		strings.Contains(trace, "local-only-") || strings.Contains(trace, in.FolderV1.Signature) || strings.Contains(trace, in.Goal) {
		t.Fatalf("status=%s actions=%d objects=%d reports=%d err=%v", status, cnt, objects, reports, err)
	}
	t.Logf("status=%s actions=%d distinct_objects=%d reports=%d model=none", status, cnt, objects, reports)
}
