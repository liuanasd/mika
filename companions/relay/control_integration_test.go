package main

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestControlPlaneLifecycle(t *testing.T) {
	t.Parallel()
	const owner = "test-owner-secret-long-enough-for-a-fixture"
	const host = "relay.example.test"
	const fingerprint = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
	const resource = "com.android.settings:id/details"
	const marker = "fixture prompt confined to this workflow"
	var modelCalls int
	inference := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer fixture-model-token" {
			t.Error("loopback inference token was not applied")
		}
		var req modelRequest
		if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
			t.Error(err)
		}
		modelCalls++
		answer := "Step ready"
		if strings.Contains(string(req.Messages[0].Content), "Distill one candidate") {
			answer = `{"hint":"Recognize the details page from its stable resource ID.","anchor_ids":["details"]}`
		} else if req.Model != defaults3A.Planner || !strings.Contains(string(req.Messages[0].Content), marker) {
			t.Error("workflow role/prompt did not reach the private model gateway")
		}
		writeJSON(w, 200, map[string]any{"choices": []any{map[string]any{"message": map[string]string{"role": "assistant", "content": answer}, "finish_reason": "stop"}},
			"usage": map[string]int{"prompt_tokens": 20, "completion_tokens": 5, "total_tokens": 25}})
	}))
	defer inference.Close()
	dir := t.TempDir()
	db, err := openControlStore(context.Background(), filepath.Join(dir, "control.db"), owner)
	if err != nil {
		t.Fatal(err)
	}
	defer db.db.Close()
	g := newGateway("https://"+host, owner, nil)
	g.legacyBase = "https://previous.example.test"
	g.control = newControlPlane(db, owner, g.base, dir, &stepUpstream{url: inference.URL, key: "fixture-model-token", client: inference.Client()})
	call := func(method, path, bearer, proof string, body any, want int) map[string]any {
		t.Helper()
		var wire []byte
		if body != nil {
			wire, _ = json.Marshal(body)
		}
		r := httptest.NewRequest(method, "https://"+host+path, bytes.NewReader(wire))
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set("X-Mika-Version-Code", "80")
		if bearer != "" {
			r.Header.Set("Authorization", "Bearer "+bearer)
		}
		if proof != "" {
			r.Header.Set("X-Mika-Device-Fingerprint", proof)
		}
		rec := httptest.NewRecorder()
		g.ServeHTTP(rec, r)
		if rec.Code != want {
			t.Fatalf("%s %s: want %d, got %d: %s", method, path, want, rec.Code, rec.Body.String())
		}
		out := map[string]any{}
		if rec.Body.Len() != 0 && json.Unmarshal(rec.Body.Bytes(), &out) != nil {
			t.Fatal("non-JSON receipt")
		}
		return out
	}
	post := http.MethodPost
	get := http.MethodGet
	workflow := map[string]any{"workflow_id": "settings_info", "version": 1, "min_client_version": 80, "system_prompt": marker,
		"scope_boundary": map[string]any{"allowed_packages": []string{"com.android.settings"}, "max_steps": 5, "max_duration_sec": 60, "quota_per_run": 5},
		"pre_conditions": map[string]any{"target_package": "com.android.settings"},
		"completion_boundary": map[string]any{"required_checkpoints": []checkpoint{{"details", resource}},
			"post_conditions": map[string]any{"package_name": "com.android.settings", "required_resource_ids": []string{resource}},
			"evidence_schema": map[string]any{"required": []string{"details"}}},
		"error_boundary": map[string]string{"on_false_done": "retry_once"},
	}
	call(post, "/api/v1/admin/workflows", owner, "", workflow, 201)
	var journal string
	if err := db.db.QueryRow("PRAGMA journal_mode").Scan(&journal); err != nil || journal != "wal" {
		t.Fatalf("journal mode %q: %v", journal, err)
	}
	var packed []byte
	if err := db.db.QueryRow("SELECT contract FROM control_workflows").Scan(&packed); err != nil || bytes.Contains(packed, []byte(marker)) {
		t.Fatal("plaintext prompt was stored")
	}
	// v4.4 (C02-1): invite redemption is retired and registration is closed.
	// Devices are provisioned out-of-band by the owner; assert both closures and
	// seed the fixture device directly instead of redeeming an invite code.
	call(post, "/api/v1/admin/invites", owner, "", map[string]int{"daily_quota": 1}, 404)
	call(post, "/api/v1/auth/register", "", "", map[string]string{"device_fingerprint": fingerprint}, 403)
	token := strings.Repeat("k", 43)
	if _, err := db.db.Exec(`INSERT INTO control_users(id,tier,daily_quota) VALUES('u-life','free',1)`); err != nil {
		t.Fatal(err)
	}
	if _, err := db.db.Exec(`INSERT INTO control_devices(id,user_id,fingerprint_hash,token_hash) VALUES('dev-life','u-life',?,?)`,
		digest(fingerprint), digest(token)); err != nil {
		t.Fatal(err)
	}
	call(get, "/api/v1/auth/device", token, strings.Repeat("b", 64), nil, 401)
	call(get, "/v1/models", token, fingerprint, nil, 404)
	dispatch := map[string]string{"workflow_id": "settings_info", "request_id": "task-start"}
	queued := call(post, "/api/v1/tasks/dispatch", token, fingerprint, dispatch, 201)
	id := queued["task_id"].(string)
	if call(post, "/api/v1/tasks/dispatch", token, fingerprint, dispatch, 200)["task_id"] != id {
		t.Fatal("dispatch failed to deduplicate")
	}
	claim := call(post, "/api/v1/tasks/claim", token, fingerprint, map[string]string{"request_id": "claim-start"}, 200)
	if claim["status"] != stateRunning {
		t.Fatal("assignment was not claimed")
	}
	call(post, "/api/v1/tasks/state", token, fingerprint, map[string]string{"task_id": id, "status": stateHuman}, 200)
	dispatch["request_id"] = "next-task"
	busy := call(post, "/api/v1/tasks/dispatch", token, fingerprint, dispatch, 409)
	if busy["error"].(map[string]any)["code"] != "DEVICE_BUSY" {
		t.Fatal("missing DEVICE_BUSY")
	}
	step := map[string]any{"task_id": id, "role": "planner", "step_id": "step-1", "target_app_version": "1.2.3", "messages": []modelMessage{stringMessage("user", "Inspect current page")}}
	call(post, "/api/v1/agent/step", token, fingerprint, step, 409)
	call(post, "/api/v1/tasks/state", token, fingerprint, map[string]string{"task_id": id, "status": stateRunning}, 200)
	step["model"] = "unapproved"
	call(post, "/api/v1/agent/step", token, fingerprint, step, 400)
	delete(step, "model")
	call(post, "/api/v1/agent/step", token, fingerprint, step, 200)
	call(post, "/api/v1/agent/step", token, fingerprint, step, 200)
	if modelCalls != 1 {
		t.Fatal("duplicate step repeated inference")
	}
	report := map[string]any{"task_id": id, "status": stateVerified, "package_name": "com.android.settings", "target_app_version": "1.2.3"}
	call(post, "/api/v1/telemetry/feedback", token, fingerprint, report, 422)
	report["checkpoints"] = []string{"details"}
	report["nodes"] = []map[string]string{{"resource_id": resource, "class_name": "TextView", "label": "untrusted private free text"}}
	call(post, "/api/v1/telemetry/feedback", token, fingerprint, report, 202)
	var stored string
	if err := db.db.QueryRow("SELECT report FROM control_feedback").Scan(&stored); err != nil || strings.Contains(stored, "private free text") {
		t.Fatal("unexpected literal in feedback store")
	}
	if err := g.control.optimizeNext(context.Background()); err != nil {
		t.Fatal(err)
	}
	var kind string
	if err := db.db.QueryRow("SELECT kind FROM control_candidates").Scan(&kind); err != nil || kind != "trajectory_fragment" {
		t.Fatalf("candidate=%q %v", kind, err)
	}
	call(post, "/api/v1/tasks/dispatch", token, fingerprint, dispatch, 429)
	apk := []byte("OTA fixture")
	if err := os.WriteFile(filepath.Join(dir, "Mika-v0.6.0.apk"), apk, 0600); err != nil {
		t.Fatal(err)
	}
	meta, _ := json.Marshal(apkMetadata{Version: 80, MinVersion: 80, VersionName: "0.6.0", Filename: "Mika-v0.6.0.apk", SHA256: strings.Repeat("a", 64), Size: int64(len(apk))})
	if err := os.WriteFile(filepath.Join(dir, "latest.json"), meta, 0600); err != nil {
		t.Fatal(err)
	}
	if call(get, "/api/v1/app/latest", "", "", nil, 200)["versionCode"] != float64(80) {
		t.Fatal("bad latest version")
	}
}
