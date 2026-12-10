package main

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestClientFacingContractStripsSecrets(t *testing.T) {
	c := workflowContract{
		ID: "wf", Version: 1, MinClient: 80,
		Prompt: "SECRET_BUSINESS_PROMPT_DO_NOT_LEAK",
		Models: defaults3A,
		L2Rules: []l2Rule{{Package: "org.example.settings", Version: "1", Code: "X", Hint: "secret hint"}},
	}
	out := clientFacingContract(c)
	if out.Prompt != cloudManagedPrompt || len(out.L2Rules) != 0 {
		t.Fatalf("not sanitized: %+v", out)
	}
	if out.Models.Fast != cloudManagedPrompt || out.Models.Planner != cloudManagedPrompt || out.Models.Vision != cloudManagedPrompt {
		t.Fatalf("model roles leaked: %+v", out.Models)
	}
	if c.Prompt != "SECRET_BUSINESS_PROMPT_DO_NOT_LEAK" {
		t.Fatal("original mutated")
	}
}

func TestSelectCloudModelRouting(t *testing.T) {
	c := workflowContract{Models: defaults3A}
	scopeKnown := fwScope{app: "org.example.settings", anchor: "details", onTarget: true}
	m, _ := selectCloudModel(c, stepInput{Role: "fast"}, scopeKnown, 5, "")
	if m != defaults3A.Fast {
		t.Fatalf("known page should use fast, got %s", m)
	}
	m, _ = selectCloudModel(c, stepInput{Role: "fast"}, fwScope{}, 1, "")
	if m != defaults3A.Planner {
		t.Fatalf("first/unknown should use planner, got %s", m)
	}
	m, _ = selectCloudModel(c, stepInput{Role: "vision"}, scopeKnown, 5, "")
	if m != defaults3A.Vision {
		t.Fatalf("vision role should use vision, got %s", m)
	}
	m, _ = selectCloudModel(c, stepInput{Role: "fast"}, scopeKnown, 3, "若出现 captcha，停止")
	if m != defaults3A.Planner {
		t.Fatalf("exception advice should use planner, got %s", m)
	}
}

func TestClaimDoesNotLeakPrompt(t *testing.T) {
	const owner = "test-owner-secret-long-enough-for-a-fixture"
	const host = "relay.example.test"
	const fingerprint = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
	const resource = "org.example.settings:id/details"
	const marker = "SECRET_PROMPT_MUST_NOT_REACH_PHONE"
	inference := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var req modelRequest
		_ = json.NewDecoder(r.Body).Decode(&req)
		if len(req.Messages) == 0 || !strings.Contains(string(req.Messages[0].Content), marker) {
			t.Error("upstream must receive real prompt in memory")
		}
		if req.Model == "" || req.Model == cloudManagedPrompt {
			t.Error("upstream must receive real model name")
		}
		writeJSON(w, 200, map[string]any{"choices": []any{map[string]any{"message": map[string]string{"role": "assistant", "content": "ok"}, "finish_reason": "stop"}},
			"usage": map[string]int{"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}})
	}))
	defer inference.Close()
	dir := t.TempDir()
	db, err := openControlStore(context.Background(), filepath.Join(dir, "control.db"), owner)
	if err != nil {
		t.Fatal(err)
	}
	defer db.db.Close()
	g := newGateway("https://"+host, owner, nil)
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
			t.Fatalf("%s %s: want %d got %d %s", method, path, want, rec.Code, rec.Body.String())
		}
		out := map[string]any{}
		if rec.Body.Len() != 0 {
			_ = json.Unmarshal(rec.Body.Bytes(), &out)
		}
		raw := rec.Body.String()
		if strings.Contains(raw, marker) || strings.Contains(raw, defaults3A.Fast) || strings.Contains(raw, defaults3A.Planner) {
			t.Fatalf("phone-facing body leaked secrets: %s", raw)
		}
		return out
	}
	workflow := map[string]any{"workflow_id": "settings_info", "version": 1, "min_client_version": 80, "system_prompt": marker,
		"scope_boundary": map[string]any{"allowed_packages": []string{"org.example.settings"}, "max_steps": 5, "max_duration_sec": 60, "quota_per_run": 5},
		"pre_conditions": map[string]any{"target_package": "org.example.settings"},
		"completion_boundary": map[string]any{"required_checkpoints": []checkpoint{{"details", resource}},
			"post_conditions": map[string]any{"package_name": "org.example.settings", "required_resource_ids": []string{resource}},
			"evidence_schema": map[string]any{"required": []string{"details"}}},
		"error_boundary": map[string]string{"on_false_done": "retry_once"},
	}
	call(http.MethodPost, "/api/v1/admin/workflows", owner, "", workflow, 201)
	invite := call(http.MethodPost, "/api/v1/admin/invites", owner, "", map[string]any{"daily_quota": 5, "tenant_id": "tenant_a"}, 201)["invite_code"]
	account := call(http.MethodPost, "/api/v1/auth/redeem", "", "", map[string]any{"invite_code": invite, "device_fingerprint": fingerprint, "client_version_code": 80}, 200)
	token := account["device_token"].(string)
	call(http.MethodPost, "/api/v1/tasks/dispatch", token, fingerprint, map[string]string{"workflow_id": "settings_info", "request_id": "t1"}, 201)
	claim := call(http.MethodPost, "/api/v1/tasks/claim", token, fingerprint, map[string]string{"request_id": "c1"}, 200)
	wf := claim["workflow"].(map[string]any)
	if wf["system_prompt"] != cloudManagedPrompt {
		t.Fatalf("claim prompt %v", wf["system_prompt"])
	}
	if rules, _ := wf["l2_rules"].([]any); len(rules) != 0 {
		t.Fatalf("l2_rules leaked: %v", rules)
	}
	taskID := claim["task_id"].(string)
	step := map[string]any{"task_id": taskID, "role": "fast", "step_id": "step-1", "messages": []modelMessage{stringMessage("user", "Inspect")}}
	call(http.MethodPost, "/api/v1/agent/step", token, fingerprint, step, 200)
}

func TestTenantL3IsolationAndParentNeedHuman(t *testing.T) {
	const owner = "test-owner-secret-long-enough-for-a-fixture"
	const host = "relay.example.test"
	fpA := strings.Repeat("a", 64)
	fpB := strings.Repeat("b", 64)
	const resource = "org.example.settings:id/details"
	inference := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, 200, map[string]any{"choices": []any{map[string]any{"message": map[string]string{"role": "assistant", "content": "ok"}, "finish_reason": "stop"}},
			"usage": map[string]int{"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}})
	}))
	defer inference.Close()
	dir := t.TempDir()
	db, err := openControlStore(context.Background(), filepath.Join(dir, "control.db"), owner)
	if err != nil {
		t.Fatal(err)
	}
	defer db.db.Close()
	g := newGateway("https://"+host, owner, nil)
	g.control = newControlPlane(db, owner, g.base, dir, &stepUpstream{url: inference.URL, key: "k", client: inference.Client()})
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
			t.Fatalf("%s %s want %d got %d %s", method, path, want, rec.Code, rec.Body.String())
		}
		out := map[string]any{}
		_ = json.Unmarshal(rec.Body.Bytes(), &out)
		return out
	}
	workflow := map[string]any{"workflow_id": "settings_info", "version": 1, "min_client_version": 80, "system_prompt": "p",
		"scope_boundary": map[string]any{"allowed_packages": []string{"org.example.settings"}, "max_steps": 8, "max_duration_sec": 120, "quota_per_run": 8},
		"pre_conditions": map[string]any{"target_package": "org.example.settings"},
		"completion_boundary": map[string]any{"required_checkpoints": []checkpoint{{"details", resource}},
			"post_conditions": map[string]any{"package_name": "org.example.settings", "required_resource_ids": []string{resource}},
			"evidence_schema": map[string]any{"required": []string{"details"}}},
		"error_boundary": map[string]string{"on_false_done": "retry_once"},
	}
	call(http.MethodPost, "/api/v1/admin/workflows", owner, "", workflow, 201)
	invA := call(http.MethodPost, "/api/v1/admin/invites", owner, "", map[string]any{"daily_quota": 10, "tenant_id": "tenant_a"}, 201)["invite_code"]
	invB := call(http.MethodPost, "/api/v1/admin/invites", owner, "", map[string]any{"daily_quota": 10, "tenant_id": "tenant_b"}, 201)["invite_code"]
	accA := call(http.MethodPost, "/api/v1/auth/redeem", "", "", map[string]any{"invite_code": invA, "device_fingerprint": fpA, "client_version_code": 80}, 200)
	accB := call(http.MethodPost, "/api/v1/auth/redeem", "", "", map[string]any{"invite_code": invB, "device_fingerprint": fpB, "client_version_code": 80}, 200)
	tokA, tokB := accA["device_token"].(string), accB["device_token"].(string)
	devA := accA["device_id"].(string)

	call(http.MethodPost, "/api/v1/memory/l3", tokA, fpA, map[string]any{"memory_key": "pref_city", "memory_value": map[string]any{"city": "shanghai"}}, 200)
	call(http.MethodGet, "/api/v1/memory/l3?memory_key=pref_city", tokB, fpB, nil, 404)
	got := call(http.MethodGet, "/api/v1/memory/l3?memory_key=pref_city", tokA, fpA, nil, 200)
	if got["tenant_id"] != "tenant_a" {
		t.Fatalf("tenant %v", got["tenant_id"])
	}

	parent := call(http.MethodPost, "/api/v1/admin/parents", owner, "", map[string]any{
		"device_id": devA, "workflow_id": "settings_info", "request_id": "parent1",
		"input": "go", "slots": []string{"login_verify", "main_collect"}, "tenant_id": "tenant_a",
	}, 201)
	child1 := parent["child_task_id"].(string)
	claim := call(http.MethodPost, "/api/v1/tasks/claim", tokA, fpA, map[string]string{"request_id": "claim-p"}, 200)
	if claim["task_id"] != child1 {
		t.Fatalf("claimed %v want %v", claim["task_id"], child1)
	}
	// NEED_HUMAN via captcha feedback
	call(http.MethodPost, "/api/v1/telemetry/feedback", tokA, fpA, map[string]any{
		"task_id": child1, "status": stateFailed, "package_name": "org.example.settings",
		"target_app_version": "1.0", "error_code": "CAPTCHA_SHOWN", "checkpoints": []string{},
		"nodes": []map[string]string{},
	}, 202)
	var st string
	if err := db.db.QueryRow(`SELECT status FROM control_tasks WHERE id=?`, child1).Scan(&st); err != nil || st != stateHuman {
		t.Fatalf("need human status %q %v", st, err)
	}
	call(http.MethodPost, "/api/v1/tasks/state", tokA, fpA, map[string]string{"task_id": child1, "status": stateRunning}, 200)
	step := map[string]any{"task_id": child1, "role": "fast", "step_id": "step-obs", "messages": []modelMessage{stringMessage("user", "after human")},
		"tools": []modelTool{func() modelTool {
			var tool modelTool
			tool.Type = "function"
			tool.Function.Name = "phone_observe"
			tool.Function.Parameters = json.RawMessage(`{"type":"object","properties":{}}`)
			return tool
		}()}}
	out := call(http.MethodPost, "/api/v1/agent/step", tokA, fpA, step, 200)
	choices := out["choices"].([]any)
	msg := choices[0].(map[string]any)["message"].(map[string]any)
	calls := msg["tool_calls"].([]any)
	name := calls[0].(map[string]any)["function"].(map[string]any)["name"]
	if name != "phone_observe" {
		t.Fatalf("forced observe got %v", name)
	}

	// Fresh parent path: verify child then auto-advance
	parent2 := call(http.MethodPost, "/api/v1/admin/parents", owner, "", map[string]any{
		"device_id": accB["device_id"], "workflow_id": "settings_info", "request_id": "parent2",
		"input": "go", "slots": []string{"login_verify", "main_collect"}, "tenant_id": "tenant_b",
	}, 201)
	c1 := parent2["child_task_id"].(string)
	call(http.MethodPost, "/api/v1/tasks/claim", tokB, fpB, map[string]string{"request_id": "cb"}, 200)
	call(http.MethodPost, "/api/v1/telemetry/feedback", tokB, fpB, map[string]any{
		"task_id": c1, "status": stateVerified, "package_name": "org.example.settings",
		"target_app_version": "1.0", "checkpoints": []string{"details"},
		"nodes": []map[string]string{{"resource_id": resource, "class_name": "TextView"}},
	}, 202)
	time.Sleep(20 * time.Millisecond)
	var next string
	_ = db.db.QueryRow(`SELECT child_task_id FROM control_parent_children WHERE parent_id=? AND slot_index=1`, parent2["parent_id"]).Scan(&next)
	if next == "" {
		t.Fatal("next child was not advanced")
	}
}

func TestGoldenFastHitAndMiss(t *testing.T) {
	ctx := context.Background()
	s := demoStore(t)
	_ = setControlSetting(ctx, s.db, settingGoldenFast, "1")
	c := testRuleWF()
	raw, _ := json.Marshal(map[string]any{
		"hint": "ok path",
		"steps": []map[string]any{
			{"step_index": 2, "page_anchor": qaID, "tool": "phone_observe", "arguments": map[string]any{}},
		},
	})
	now := time.Now().Unix()
	_, err := s.db.Exec(`INSERT INTO golden_trajectories(id,workflow_id,app_package,page_anchor,version,status,trajectory_json,approved_at,tenant_id)
 VALUES('g1',?,?,?,1,'active',?,?, 'global')`, c.ID, qaPkg, qaID, string(raw), now)
	if err != nil {
		t.Fatal(err)
	}
	offered := map[string]bool{"phone_observe": true, "phone_tap": true}
	hit, ok := tryGoldenFastStack(ctx, s.db, c.ID, qaPkg, qaID, 2, offered, "default")
	if !ok || len(hit.Choices) != 1 || hit.Choices[0].Message.ToolCalls[0].Function.Name != "phone_observe" {
		t.Fatalf("expected hit %+v %v", hit, ok)
	}
	_, ok = tryGoldenFastStack(ctx, s.db, c.ID, qaPkg, qaID, 9, offered, "default")
	if ok {
		t.Fatal("mismatch must fall back")
	}
}

func TestDispatchPausedBlocks(t *testing.T) {
	const owner = "test-owner-secret-long-enough-for-a-fixture"
	const host = "relay.example.test"
	fp := strings.Repeat("c", 64)
	const resource = "org.example.settings:id/details"
	dir := t.TempDir()
	db, err := openControlStore(context.Background(), filepath.Join(dir, "control.db"), owner)
	if err != nil {
		t.Fatal(err)
	}
	defer db.db.Close()
	g := newGateway("https://"+host, owner, nil)
	g.control = newControlPlane(db, owner, g.base, dir, nil)
	call := func(method, path, bearer, proof string, body any, want int) map[string]any {
		t.Helper()
		wire, _ := json.Marshal(body)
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
			t.Fatalf("want %d got %d %s", want, rec.Code, rec.Body.String())
		}
		out := map[string]any{}
		_ = json.Unmarshal(rec.Body.Bytes(), &out)
		return out
	}
	workflow := map[string]any{"workflow_id": "settings_info", "version": 1, "min_client_version": 80, "system_prompt": "p",
		"scope_boundary": map[string]any{"allowed_packages": []string{"org.example.settings"}, "max_steps": 5, "max_duration_sec": 60, "quota_per_run": 5},
		"pre_conditions": map[string]any{"target_package": "org.example.settings"},
		"completion_boundary": map[string]any{"required_checkpoints": []checkpoint{{"details", resource}},
			"post_conditions": map[string]any{"package_name": "org.example.settings", "required_resource_ids": []string{resource}},
			"evidence_schema": map[string]any{"required": []string{"details"}}},
		"error_boundary": map[string]string{"on_false_done": "retry_once"},
	}
	call(http.MethodPost, "/api/v1/admin/workflows", owner, "", workflow, 201)
	inv := call(http.MethodPost, "/api/v1/admin/invites", owner, "", map[string]int{"daily_quota": 3}, 201)["invite_code"]
	acc := call(http.MethodPost, "/api/v1/auth/redeem", "", "", map[string]any{"invite_code": inv, "device_fingerprint": fp, "client_version_code": 80}, 200)
	tok := acc["device_token"].(string)
	call(http.MethodPost, "/api/v1/admin/dispatch-pause", owner, "", map[string]any{"paused": true}, 200)
	busy := call(http.MethodPost, "/api/v1/tasks/dispatch", tok, fp, map[string]string{"workflow_id": "settings_info", "request_id": "x"}, 503)
	if busy["error"].(map[string]any)["code"] != "DISPATCH_PAUSED" {
		t.Fatalf("%v", busy)
	}
}
