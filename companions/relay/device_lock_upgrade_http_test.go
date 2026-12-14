package main

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

// Use a real P-256 installation, SQLite and gateway handlers; the one model
// proposal is local. No credential or checkpoint is handed to another device.
func (f cancelWireFixture) lookup(path string, lock bool, want int) map[string]any {
	f.t.Helper()
	req := httptest.NewRequest(http.MethodGet, f.g.base+"/api/v1/"+path, nil)
	req.Header.Set("X-Mika-Version-Code", f.version)
	req.Header.Set("Authorization", "Bearer "+f.token)
	req.Header.Set("X-Mika-Device-Fingerprint", f.fp)
	if lock {
		req.Header.Set("X-Mika-Lock", "v1")
	}
	w := httptest.NewRecorder()
	f.g.ServeHTTP(w, req)
	var result map[string]any
	if w.Code != want || json.Unmarshal(w.Body.Bytes(), &result) != nil {
		f.t.Fatalf("GET %s: HTTP %d, expected %d, body=%s", path, w.Code, want, w.Body.String())
	}
	return result
}

func upgradeCancel(task string, epoch int) map[string]any {
	return map[string]any{"task_id": task, "state": stateCancelled, "expected_lock_epoch": epoch, "cancel_idempotency_key": "upgrade-stop"}
}

func (f cancelWireFixture) assertNoTombstone() {
	f.t.Helper()
	var n int
	if err := f.g.control.store.db.QueryRow("SELECT count(*) FROM control_plan_v2_cancel").Scan(&n); err != nil || n != 0 {
		f.t.Fatalf("unexpected startup tombstone(s): %d, err=%v", n, err)
	}
}

func (f cancelWireFixture) startDurable() planV2Input {
	f.t.Helper()
	f.g.control.upstream.client.Transport = v33ReplyTransport(func(r *http.Request) (*http.Response, error) {
		return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(
			`{"choices":[{"message":{"content":"{\"action_type\":\"open_app\",\"package_name\":\"org.example.demo\"}"},"finish_reason":"stop"}]}`))}, nil
	})
	in := fixtureV36Image(f.t)
	in.Apps = []planV2App{{Package: in.Package, Version: "1", Label: "Demo", Signer: digest("fixture")}}
	in.TaskID, in.FrameID, in.Step, in.GoalRevision = "task_"+strings.Repeat("d", 32), strings.Repeat("d", 32), 1, 1
	in.Package, in.Version = "com.wangzan101.mika.dev", "1"
	in.Level, in.Image, in.Controls = "", "", nil
	in.Capabilities = []string{"open_app", "observe", "fail"}
	raw := f.post("agent/step", "v2", false, &in, 200)
	if !strings.Contains(raw, `"action_type":"open_app"`) || !strings.Contains(raw, `"checkpoint_id"`) {
		f.t.Fatalf("durable launch missing: %s", raw)
	}
	f.check(in.TaskID, stateRunning, 1, 0)
	return in
}

func TestVC88ResidualUpgradeHTTP(t *testing.T) {
	for _, kind := range []string{"step", "durable"} {
		t.Run(kind, func(t *testing.T) {
			f := newCancelWireFixture(t)
			f.version = "88"
			var task string
			if kind == "durable" {
				task = f.startDurable().TaskID
			} else {
				task = f.start("v2", "d")
			}
			path := "tasks/status?task_id=" + task
			f.lookup(path, false, 200)
			f.version = "89"
			busy := f.lookup("auth/device", true, 200)
			active, _ := busy["active_task"].(map[string]any)
			if busy["lock_state"] != "BUSY" || busy["lock_epoch"] != float64(1) || active["task_id"] != task {
				t.Fatal("wrong initial holder")
			}
			f.lookup(path, false, 404)
			live := f.lookup(path, true, 200)
			if len(live) != 5 || live["task_id"] != task || live["status"] != "CONTROL_ONLY" || live["relay_status"] != stateRunning || live["control_only"] != true || live["step"] != float64(1) {
				t.Fatal("not a closed live projection")
			}
			stale := f.post("tasks/state", "v2", true, upgradeCancel(task, 2), 409)
			for _, expected := range []string{`"error":"LOCK_EPOCH_MISMATCH"`, `"lock_state":"BUSY"`, `"lock_epoch":1`, task} {
				if !strings.Contains(stale, expected) {
					t.Fatal("stale generation hid the live holder")
				}
			}
			f.check(task, stateRunning, 1, 0)
			post := f.post("tasks/state", "v2", true, upgradeCancel(task, 1), 200)
			var status map[string]any
			if json.Unmarshal([]byte(post), &status) != nil || len(status) != 3 || status["state"] != stateCancelled || status["task_id"] != task || status["step"] != live["step"] {
				t.Fatal("unexpected version-bridge receipt")
			}
			ended := f.lookup(path, true, 200)
			if len(ended) != 4 || ended["task_id"] != task || ended["status"] != stateCancelled || ended["control_only"] != true || ended["step"] != live["step"] {
				t.Fatal("terminal projection mismatch")
			}
			free := f.lookup("auth/device", true, 200)
			if v, present := free["active_task"]; free["lock_state"] != "FREE" || free["lock_epoch"] != float64(2) || !present || v != nil {
				t.Fatal("not genuinely FREE at next generation")
			}
			if replay := f.post("tasks/state", "v2", true, upgradeCancel(task, 1), 200); replay != post {
				t.Fatal("upgrade replay changed")
			}
			f.check(task, stateCancelled, 2, 1)
			f.assertNoTombstone()
			// Even an authenticated replacement credential cannot obtain cached success.
			f.token = strings.Repeat("n", 43)
			if _, err := f.g.control.store.db.Exec("UPDATE control_devices SET token_hash=? WHERE id=?", digest(f.token), f.device); err != nil {
				t.Fatal(err)
			}
			f.post("tasks/state", "v2", true, upgradeCancel(task, 1), 404)
			f.check(task, stateCancelled, 2, 1)
		})
	}
}

func TestVC88ResidualRejectsMismatchedBindingHTTP(t *testing.T) {
	for _, kind := range []string{"token", "fingerprint", "tenant", "device", "invalidated", "newer", "older", "task"} {
		t.Run(kind, func(t *testing.T) {
			f := newCancelWireFixture(t)
			f.version = "88"
			if kind == "older" {
				f.version = "87"
			}
			task := f.start("v2", "d")
			requested := task
			f.version = "89"
			db := f.g.control.store.db
			var err error
			switch kind {
			case "token":
				f.token = strings.Repeat("t", 43)
				_, err = db.Exec("UPDATE control_devices SET token_hash=? WHERE id=?", digest(f.token), f.device)
			case "fingerprint":
				f.fp = newTestInstallation(t).fp
				_, err = db.Exec("UPDATE control_devices SET fingerprint_hash=? WHERE id=?", digest(f.fp), f.device)
			case "tenant":
				_, err = db.Exec("UPDATE control_tasks SET tenant_id='different' WHERE id=?", task)
			case "device":
				other := newTestInstallation(t)
				f.token, _ = other.register(t, f.g, other.fp, 200)
				f.fp = other.fp
			case "invalidated":
				_, err = db.Exec("UPDATE control_plan_v2 SET invalidated=1 WHERE task_id=?", task)
			case "newer":
				f.version = "90"
			case "task":
				requested = "task_" + strings.Repeat("c", 32)
			}
			if err != nil {
				t.Fatal(err)
			}
			f.lookup("auth/device", true, 200)
			f.lookup("tasks/status?task_id="+requested, true, 404)
			f.post("tasks/state", "v2", true, upgradeCancel(requested, 1), 404)
			f.check(task, stateRunning, 1, 0)
			f.assertNoTombstone()
		})
	}
}

func TestVC88ResidualNeverResumesOrPreflightsHTTP(t *testing.T) {
	f := newCancelWireFixture(t)
	f.version = "88"
	in := f.startDurable()
	task := in.TaskID
	var action string
	if err := f.g.control.store.db.QueryRow(`SELECT json_extract(p.pending_json,'$.ID'),d.checkpoint_id
    FROM control_plan_v2 p JOIN control_plan_v2_checkpoint d ON d.task_id=p.task_id WHERE p.task_id=?`, task).Scan(&action, &in.CheckpointID); err != nil {
		t.Fatal(err)
	}
	f.version = "89"
	f.lookup("tasks/status?task_id="+task+"&legacy_version=88", true, 404)
	f.lookup("tasks/status?task_id="+task, true, 200)
	f.post("tasks/state", "v2", true, map[string]any{"task_id": task, "state": "STATUS"}, 404)
	preflight := map[string]any{"task_id": task, "state": "STATUS", "action_id": action}
	f.post("tasks/state", "v2", true, preflight, 404)
	in.FrameID, in.Step, in.ResumeHeld = strings.Repeat("e", 32), 2, true
	if got := f.post("agent/step", "v2", true, &in, 409); !strings.Contains(got, "PLAN_CHANGED_OR_EXPIRED") {
		t.Fatal("expected a strict resume fence")
	}
	dropped := cancelWireBody(task, "v1")
	dropped["expected_lock_epoch"], dropped["cancel_idempotency_key"] = 1, "drop-plan"
	f.post("tasks/state", "v1", true, dropped, 404)
	f.check(task, stateRunning, 1, 0)
	f.assertNoTombstone()
	// The same action is genuinely eligible under the original binding only.
	f.version = "88"
	f.post("tasks/state", "v2", false, preflight, 200)
}

// This is a genuinely resumable checkpoint, not just a status label on
// a running task. A residual lookup must never extend that right to VC89.
func TestVC88ResidualHeldCancelOnlyHTTP(t *testing.T) {
	f := newCancelWireFixture(t)
	f.version = "88"
	in := f.startDurable()
	task := in.TaskID
	var action string
	if err := f.g.control.store.db.QueryRow(`SELECT json_extract(p.pending_json,'$.ID'),d.checkpoint_id
    FROM control_plan_v2 p JOIN control_plan_v2_checkpoint d ON d.task_id=p.task_id WHERE p.task_id=?`, task).Scan(&action, &in.CheckpointID); err != nil {
		t.Fatal(err)
	}
	in.FrameID, in.Step, in.Receipt = strings.Repeat("e", 32), 2, &planV2Receipt{ActionID: action, Result: "HELD", Reason: "NATIVE_HOLD"}
	held := f.post("agent/step", "v2", false, &in, 200)
	var receipt map[string]any
	if json.Unmarshal([]byte(held), &receipt) != nil || receipt["state"] != stateHuman || receipt["checkpoint_mode"] != "HELD" {
		t.Fatalf("expected a genuinely resumable hold: %s", held)
	}
	f.check(task, stateHuman, 1, 0)
	f.version = "89"
	live := f.lookup("tasks/status?task_id="+task, true, 200)
	if len(live) != 5 || live["relay_status"] != stateHuman || live["control_only"] != true {
		t.Fatal("hold leaked a checkpoint or lost its state")
	}
	in.FrameID, in.Step, in.Receipt, in.ResumeHeld = strings.Repeat("f", 32), 3, nil, true
	in.CheckpointID = receipt["checkpoint_id"].(string)
	if got := f.post("agent/step", "v2", true, &in, 409); !strings.Contains(got, "PLAN_CHANGED_OR_EXPIRED") {
		t.Fatal("held checkpoint escaped its original binding")
	}
	f.check(task, stateHuman, 1, 0)
	f.post("tasks/state", "v2", true, upgradeCancel(task, 1), 200)
	f.check(task, stateCancelled, 2, 1)
	var n int
	if err := f.g.control.store.db.QueryRow("SELECT count(*) FROM control_human_holds WHERE task_id=? AND resolved_at IS NOT NULL", task).Scan(&n); err != nil || n != 1 {
		t.Fatal("cancel did not resolve the hold atomically")
	}
	f.assertNoTombstone()
}
