package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	osexec "os/exec"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// Only local test credentials cross this subprocess's stdin. No SQL seeding,
// Checked edits, Android calls or external services. A child deliberately
// exits without db.Close after the real one-shot STATUS admission commits.
type lostWriteFixture struct {
	Dir, Owner, Token, Device, Fingerprint, Task, Checkpoint, Action string
}

func (w lostWriteFixture) open(t *testing.T) cancelWireFixture {
	t.Helper()
	db, err := openControlStore(context.Background(), filepath.Join(w.Dir, "control.db"), w.Owner)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.db.Close() })
	g := newGateway("https://"+installHost, w.Owner, nil)
	up := newStepUpstream("offline-crash-recovery")
	up.client.Transport = v33ReplyTransport(func(_ *http.Request) (*http.Response, error) {
		t.Error("unexpected inference after issued write")
		return nil, fmt.Errorf("offline")
	})
	g.control = newControlPlane(db, w.Owner, g.base, w.Dir, up)
	return cancelWireFixture{t, g, w.Token, w.Device, w.Fingerprint, "89"}
}

func (w lostWriteFixture) status(withAction bool) map[string]string {
	b := map[string]string{"task_id": w.Task, "state": "STATUS"}
	if withAction {
		b["action_id"] = w.Action
	}
	return b
}

func (w lostWriteFixture) checkProjection(t *testing.T, f cancelWireFixture, side string) {
	t.Helper()
	d := f.lookup("auth/device", true, 200)
	h, _ := d["active_task"].(map[string]any)
	if d["device_id"] != w.Device || d["lock_state"] != "BUSY" || d["lock_epoch"] != float64(1) || h["task_id"] != w.Task || h["status"] != stateRunning || h["side_effect_state"] != side {
		t.Fatalf("wrong active projection, wanted BUSY/%s", side)
	}
}

func (w lostWriteFixture) checkReceiptOnly(t *testing.T, f cancelWireFixture, withAction bool) {
	t.Helper()
	raw := f.post("tasks/state", "v2", true, w.status(withAction), 200)
	var s map[string]any
	if json.Unmarshal([]byte(raw), &s) != nil || s["task_id"] != w.Task || s["state"] != stateRunning || s["step"] != float64(2) || s["checkpoint_id"] != w.Checkpoint || s["goal_revision_id"] != float64(1) || s["checkpoint_mode"] != "RECEIPT" || len(s) != 6 {
		t.Fatalf("not a receipt-only projection: %s", raw)
	}
}

func TestPlanV2ConsumedWriteRestartHTTP(t *testing.T) {
	const crashMarker = "MIKA_RELAY_TEST_LOST_PREFLIGHT"
	const crashExit = 86
	if os.Getenv(crashMarker) == "child" {
		var w lostWriteFixture
		if err := json.NewDecoder(os.Stdin).Decode(&w); err != nil {
			t.Fatal(err)
		}
		f := w.open(t)
		w.checkProjection(t, f, "NOT_ISSUED")
		w.checkReceiptOnly(t, f, true)
		// Simulate exactly one low-risk local effect, then lose the receipt.
		// This marker never enters the Relay or substitutes for a native receipt.
		file, err := os.OpenFile(filepath.Join(w.Dir, "simulated-effect"), os.O_APPEND|os.O_WRONLY|os.O_CREATE, 0600)
		if err != nil {
			t.Fatal(err)
		}
		if _, err = file.WriteString("one"); err != nil {
			t.Fatal(err)
		}
		if err = file.Close(); err != nil {
			t.Fatal(err)
		}
		if t.Failed() {
			t.FailNow()
		}
		os.Exit(crashExit)
	}
	for _, kind := range []string{"tap", "input_text"} {
		t.Run(kind, func(t *testing.T) {
			t.Setenv("MIKA_PLAN_V2_MAX_STEPS", "2") // next reservation would roll over
			f := newCancelWireFixture(t)
			var calls atomic.Int32
			f.g.control.upstream.client.Transport = v33ReplyTransport(func(req *http.Request) (*http.Response, error) {
				if req.URL.String() != localModelEndpoint {
					return nil, fmt.Errorf("unexpected model destination")
				}
				a := planV2Action{Type: "open_app", Package: "org.example.demo"}
				if calls.Add(1) == 2 {
					a = planV2Action{Type: kind, Ref: "e1"}
					if kind == "input_text" {
						a.Text = "local draft"
					}
				}
				action, _ := json.Marshal(a)
				body, _ := json.Marshal(map[string]any{"choices": []any{map[string]any{"message": map[string]any{"content": string(action)}, "finish_reason": "stop"}}})
				return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(bytes.NewReader(body))}, nil
			})
			in := planV2Input{TaskID: "task_" + strings.Repeat("a", 32), Step: 1, GoalRevision: 1, Goal: "在 Demo 中编辑本地草稿", Package: "com.wangzan101.mika.dev", Version: "89", FrameID: fmt.Sprintf("%032x", 1),
				Apps:         []planV2App{{Package: "org.example.demo", Label: "Demo", Version: "1", Signer: digest("fixture")}},
				Capabilities: []string{"open_app", "observe", "fail"}}
			step := func(action string) planV2Output {
				t.Helper()
				raw := f.post("agent/step", "v2", true, &in, 200)
				var out planV2Output
				if json.Unmarshal([]byte(raw), &out) != nil || out.Type != action || out.FrameID != in.FrameID || out.TaskID != in.TaskID || out.Step != in.Step || !planV2ActionID.MatchString(out.ActionID) || !planV2CP.MatchString(out.CheckpointID) || out.GoalRevision != 1 {
					t.Fatalf("step %d: %s", in.Step, raw)
				}
				return out
			}
			open := step("open_app")
			f.post("tasks/state", "v2", true, map[string]string{"state": "STATUS", "task_id": in.TaskID, "action_id": open.ActionID}, 200)
			in.CheckpointID, in.Step, in.FrameID, in.Package, in.Version = open.CheckpointID, 2, fmt.Sprintf("%032x", 2), open.Package, "1"
			in.Capabilities = []string{kind, "observe", "fail"}
			in.Controls = []planV2Node{{Ref: "e1", Resource: open.Package + ":id/draft", Role: "Button", Text: "Edit local draft", Clickable: true}}
			if kind == "input_text" {
				in.Controls[0].Role = "EditText"
				in.Controls[0].Text = ""
				in.Controls[0].Editable = true
			}
			in.Receipt = &planV2Receipt{ActionID: open.ActionID, Result: "APPLIED"}
			issued := step(kind)
			if issued.Ref != "e1" || issued.ActionID == open.ActionID || issued.CheckpointID == open.CheckpointID || calls.Load() != 2 {
				t.Fatal("expected a new actionable write")
			}
			w := lostWriteFixture{f.g.control.otaDir, string(f.g.control.redeemKey), f.token, f.device, f.fp, in.TaskID, issued.CheckpointID, issued.ActionID}
			w.checkProjection(t, f, "NOT_ISSUED")
			if err := f.g.control.store.db.Close(); err != nil {
				t.Fatal(err)
			}
			exe, err := os.Executable()
			if err != nil {
				t.Fatal(err)
			}
			payload, _ := json.Marshal(w)
			ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
			defer cancel()
			child := osexec.CommandContext(ctx, exe, "-test.run=^TestPlanV2ConsumedWriteRestartHTTP$")
			child.Env = append(os.Environ(), crashMarker+"=child")
			child.Stdin = bytes.NewReader(payload)
			output, err := child.CombinedOutput()
			if e, ok := err.(*osexec.ExitError); !ok || e.ExitCode() != crashExit {
				t.Fatalf("failed to reach lost receipt: %v %s", err, output)
			}
			marker, err := os.ReadFile(filepath.Join(w.Dir, "simulated-effect"))
			if err != nil || string(marker) != "one" {
				t.Fatal("missing local effect marker")
			}
			info, err := os.Stat(filepath.Join(w.Dir, "control.db-wal"))
			if err != nil || info.Size() == 0 {
				t.Fatal("expected a real SQLite WAL after abrupt process exit")
			}
			f = w.open(t)
			if n, err := reapDeviceLocksWithAudit(context.Background(), f.g.control.store.db, f.g.control.now()); err != nil || n != 0 {
				t.Fatalf("unexpected reaper effect on restart: %d %v", n, err)
			}
			w.checkProjection(t, f, "UNKNOWN")
			w.checkReceiptOnly(t, f, false)
			p := f.lookup("tasks/status?task_id="+w.Task, true, 200)
			if len(p) != 5 || p["task_id"] != w.Task || p["status"] != "CONTROL_ONLY" || p["relay_status"] != stateRunning || p["control_only"] != true || p["step"] != float64(2) {
				t.Fatal("unexpected task projection")
			}
			deny := func(path string, body any) {
				t.Helper()
				raw := f.post(path, "v2", true, body, 409)
				if !strings.Contains(raw, "PLAN_CHANGED_OR_EXPIRED") || strings.Contains(raw, "action_type") {
					t.Fatalf("not a closed rejection: %s", raw)
				}
			}
			deny("tasks/state", w.status(true)) // tried to spend the same ticket twice
			deny("agent/step", &in)             // retransmitted step 2 with previous checkpoint
			in.Receipt = nil
			in.CheckpointID = w.Checkpoint
			for i, step := range []int{2, 3} {
				in.Step, in.FrameID = step, fmt.Sprintf("%032x", 3+i)
				deny("agent/step", &in) // same-step replan and next-step without receipt
			}
			in.FrameID, in.RevisionNote = fmt.Sprintf("%032x", 5), "只看本地草稿"
			deny("agent/step", &in) // no rollover or steering past a consumed permit
			w.checkReceiptOnly(t, f, false)
			w.checkProjection(t, f, "UNKNOWN")
			f.check(w.Task, stateRunning, 1, 0)
			var pending, action, cp, quick, priorID, priorAction, priorResult string
			var checked, confirmed bool
			var steps, ledger, feedback, handoff int
			db := f.g.control.store.db
			err = db.QueryRow(`SELECT json_extract(p.pending_json,'$.ID'),json_extract(p.pending_json,'$.Action'),
    json_extract(p.pending_json,'$.Checked'),json_extract(p.trace_json,'$.Confirmed'),d.checkpoint_id,
    (SELECT count(*) FROM control_steps WHERE task_id=p.task_id),
    (SELECT count(*) FROM control_plan_v2_ledger WHERE task_id=p.task_id),
    (SELECT count(*) FROM control_feedback WHERE task_id=p.task_id),
    (SELECT count(*) FROM control_plan_v2_handoff WHERE task_id=p.task_id)
    FROM control_plan_v2 p JOIN control_plan_v2_checkpoint d ON d.task_id=p.task_id
    WHERE p.task_id=? AND d.step_no=2 AND p.invalidated=0`, w.Task).Scan(&pending, &action, &checked, &confirmed, &cp, &steps, &ledger, &feedback, &handoff)
			if err != nil || pending != w.Action || action != kind || !checked || confirmed || cp != w.Checkpoint || steps != 2 || ledger != 1 || feedback != 0 || handoff != 0 {
				t.Fatalf("write state changed: checked=%v confirmed=%v steps=%d ledger=%d feedback=%d handoff=%d err=%v", checked, confirmed, steps, ledger, feedback, handoff, err)
			}
			err = db.QueryRow(`SELECT action_id,json_extract(receipt_json,'$.ActionType'),json_extract(receipt_json,'$.Result')
                 FROM control_plan_v2_ledger WHERE task_id=? AND step_no=1`, w.Task).Scan(&priorID, &priorAction, &priorResult)
			if err != nil || priorID != open.ActionID || priorAction != "open_app" || priorResult != "APPLIED" {
				t.Fatalf("expected only launch receipt: %s %s %v", priorAction, priorResult, err)
			}
			if err = db.QueryRow("PRAGMA quick_check").Scan(&quick); err != nil || quick != "ok" {
				t.Fatalf("reopened DB quick_check=%q err=%v", quick, err)
			}
			t.Logf("%s preflight=200 local_simulation=1 child_exit=%d wal_bytes=%d reopened=BUSY/UNKNOWN STATUS=RECEIPT old_permit=409 old_step=409 replan=409 missing_receipt=409 revision=409 steps=%d ledger=%d(open_app:APPLIED) feedback=%d handoff=%d confirmed=%v quick_check=%s", kind, crashExit, info.Size(), steps, ledger, feedback, handoff, confirmed, quick)
		})
	}
}
