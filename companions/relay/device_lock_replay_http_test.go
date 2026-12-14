package main

import (
	"bytes"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

// Authenticated state requests through the real gateway and a fresh SQLite
// store. Only the model reply is local. No phone, external model or live DB.
type cancelWireFixture struct {
	t                          *testing.T
	g                          *gateway
	token, device, fp, version string
}

func newCancelWireFixture(t *testing.T) cancelWireFixture {
	t.Helper()
	g := installGateway(t)
	device := newTestInstallation(t)
	token, id := device.register(t, g, device.fp, 200)
	up := newStepUpstream("offline-lock-cancel-fixture")
	up.client.Transport = v33ReplyTransport(func(r *http.Request) (*http.Response, error) {
		return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(
			`{"choices":[{"message":{"content":"{\"action_type\":\"observe\"}"},"finish_reason":"stop"}]}`))}, nil
	})
	g.control.upstream = up
	return cancelWireFixture{t, g, token, id, device.fp, "89"}
}

func (f cancelWireFixture) post(path, protocol string, lock bool, body any, want int) string {
	f.t.Helper()
	raw, err := json.Marshal(body)
	if err != nil {
		f.t.Fatal(err)
	}
	r := httptest.NewRequest(http.MethodPost, f.g.base+"/api/v1/"+path, bytes.NewReader(raw))
	r.Header.Set("Content-Type", "application/json")
	r.Header.Set("X-Mika-Version-Code", f.version)
	r.Header.Set("Authorization", "Bearer "+f.token)
	r.Header.Set("X-Mika-Device-Fingerprint", f.fp)
	if protocol == "v2" {
		r.Header.Set("X-Mika-Plan", "v2")
	}
	if lock {
		r.Header.Set("X-Mika-Lock", "v1")
	}
	w := httptest.NewRecorder()
	f.g.ServeHTTP(w, r)
	if w.Code != want || !json.Valid(w.Body.Bytes()) {
		f.t.Fatalf("%s %s lock=%v: HTTP %d, want %d, got %s", protocol, path, lock, w.Code, want, w.Body.String())
	}
	return strings.TrimSpace(w.Body.String())
}

func (f cancelWireFixture) start(protocol, tag string) string {
	f.t.Helper()
	return f.startAt(protocol, tag, 1)
}

func (f cancelWireFixture) startAt(protocol, tag string, epoch int64) string {
	f.t.Helper()
	task := "task_" + strings.Repeat(tag, 32)
	if protocol == "v1" {
		seedRunningTask(f.t, f.g.control.store, task, f.device)
	} else {
		in := fixtureV36Image(f.t)
		in.Apps = []planV2App{{Package: in.Package, Version: "1", Label: "Demo", Signer: digest("fixture")}}
		in.TaskID, in.FrameID, in.Step = task, strings.Repeat(tag, 32), 1
		in.Package, in.Version = "com.wangzan101.mika.dev", "1"
		in.Level, in.Image, in.Controls = "", "", nil
		in.Capabilities = []string{"tap", "observe", "fail"}
		if got := f.post("agent/step", protocol, true, &in, 200); !strings.Contains(got, `"action_type":"observe"`) {
			f.t.Fatal("missing V2 observation")
		}
	}
	f.check(task, stateRunning, epoch, 0)
	return task
}

func (f cancelWireFixture) check(task, status string, epoch int64, records int) {
	f.t.Helper()
	var got string
	var gen int64
	var count int
	err := f.g.control.store.db.QueryRow(`SELECT status,lock_epoch,
     (SELECT count(*) FROM control_task_cancel_idempotency WHERE task_id=t.id AND device_id=t.device_id AND tenant_id=t.tenant_id)
     FROM control_tasks t WHERE t.id=? AND t.device_id=?`, task, f.device).Scan(&got, &gen, &count)
	if err != nil || status != got || gen != epoch || count != records {
		f.t.Fatalf("unexpected task state: status=%s epoch=%d records=%d err=%v", got, gen, count, err)
	}
}

func cancelWireBody(task, protocol string) map[string]any {
	field := "status"
	if protocol == "v2" {
		field = "state"
	}
	return map[string]any{"task_id": task, field: stateCancelled}
}

func TestCancelNegotiatedFieldsHTTP(t *testing.T) {
	for _, protocol := range []string{"v1", "v2"} {
		t.Run(protocol, func(t *testing.T) {
			f := newCancelWireFixture(t)
			f.version = "88"
			task := f.start(protocol, "c")
			for _, fields := range []map[string]any{
				{}, {"cancel_idempotency_key": "key-1"}, {"expected_lock_epoch": 1},
				{"expected_lock_epoch": 0, "cancel_idempotency_key": "key-1"},
				{"expected_lock_epoch": -1, "cancel_idempotency_key": "key-1"},
				{"expected_lock_epoch": 1, "cancel_idempotency_key": ""},
				{"expected_lock_epoch": 1, "cancel_idempotency_key": " "},
				{"expected_lock_epoch": 1, "cancel_idempotency_key": strings.Repeat("a", 81)},
			} {
				body := cancelWireBody(task, protocol)
				for k, v := range fields {
					body[k] = v
				}
				if got := f.post("tasks/state", protocol, true, body, 400); !strings.Contains(got, `"code":"LOCK_FIELDS_REQUIRED"`) {
					t.Fatalf("missing closed error code: %s", got)
				}
				f.check(task, stateRunning, 1, 0)
			}
			// A pre-negotiation client is still allowed to stop its own task.
			f.post("tasks/state", protocol, false, cancelWireBody(task, protocol), 200)
			f.check(task, stateCancelled, 1, 0)
		})
	}
}

func TestCancelKeyCannotReplayAcrossTasksHTTP(t *testing.T) {
	for _, first := range []string{"v1", "v2"} {
		for _, second := range []string{"v1", "v2"} {
			t.Run(first+"-then-"+second, func(t *testing.T) {
				f := newCancelWireFixture(t)
				cancel := func(task, protocol, key string, epoch int64, want int) string {
					t.Helper()
					body := cancelWireBody(task, protocol)
					body["expected_lock_epoch"] = epoch
					body["cancel_idempotency_key"] = key
					return f.post("tasks/state", protocol, true, body, want)
				}
				const key = "8e91f094-e0a9-4fb2-aec0-a2fd94ebca21"
				a := f.start(first, "a")
				original := cancel(a, first, key, 1, 200)
				if !strings.Contains(original, a) || !strings.Contains(original, stateCancelled) {
					t.Fatalf("wrong cancellation receipt: %s", original)
				}
				f.check(a, stateCancelled, 2, 1)
				b := f.startAt(second, "b", 3)
				conflict := cancel(b, second, key, 3, 409)
				if !strings.Contains(conflict, `"code":"CANCEL_IDEMPOTENCY_CONFLICT"`) || strings.Contains(conflict, a) {
					t.Fatalf("wrong conflict receipt: %s", conflict)
				}
				f.check(b, stateRunning, 3, 0)
				if replay := cancel(a, first, key, 1, 200); replay != original {
					t.Fatal("conflicting request overwrote original receipt")
				}
				f.check(a, stateCancelled, 2, 1)
				f.check(b, stateRunning, 3, 0)
				cancel(b, second, strings.Repeat("b", 80), 3, 200)
				f.check(b, stateCancelled, 4, 1)
			})
		}
	}
}
