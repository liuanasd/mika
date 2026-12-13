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
		L2Rules: []l2Rule{{Package: "com.android.settings", Version: "1", Code: "X", Hint: "secret hint"}},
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
	scopeKnown := fwScope{app: "com.android.settings", anchor: "details", onTarget: true}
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
	const resource = "com.android.settings:id/details"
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
		"scope_boundary": map[string]any{"allowed_packages": []string{"com.android.settings"}, "max_steps": 5, "max_duration_sec": 60, "quota_per_run": 5},
		"pre_conditions": map[string]any{"target_package": "com.android.settings"},
		"completion_boundary": map[string]any{"required_checkpoints": []checkpoint{{"details", resource}},
			"post_conditions": map[string]any{"package_name": "com.android.settings", "required_resource_ids": []string{resource}},
			"evidence_schema": map[string]any{"required": []string{"details"}}},
		"error_boundary": map[string]string{"on_false_done": "retry_once"},
	}
	call(http.MethodPost, "/api/v1/admin/workflows", owner, "", workflow, 201)
	token := fixtureTokenV44("a")
	seedDeviceV44(t, db, "dev-life-a", "u-life-a", "tenant_a", fingerprint, token, 5)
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
	step := map[string]any{"task_id": taskID, "role": "fast", "step_id": "step-1", "target_app_version": "1.2.3", "messages": []modelMessage{stringMessage("user", "Inspect")}}
	call(http.MethodPost, "/api/v1/agent/step", token, fingerprint, step, 200)
}

func TestTenantL3IsolationAndParentNeedHuman(t *testing.T) {
	const owner = "test-owner-secret-long-enough-for-a-fixture"
	const host = "relay.example.test"
	fpA := strings.Repeat("a", 64)
	fpB := strings.Repeat("b", 64)
	const resource = "com.android.settings:id/details"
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
		"scope_boundary": map[string]any{"allowed_packages": []string{"com.android.settings"}, "max_steps": 8, "max_duration_sec": 120, "quota_per_run": 8},
		"pre_conditions": map[string]any{"target_package": "com.android.settings"},
		"completion_boundary": map[string]any{"required_checkpoints": []checkpoint{{"details", resource}},
			"post_conditions": map[string]any{"package_name": "com.android.settings", "required_resource_ids": []string{resource}},
			"evidence_schema": map[string]any{"required": []string{"details"}}},
		"error_boundary": map[string]string{"on_false_done": "retry_once"},
	}
	call(http.MethodPost, "/api/v1/admin/workflows", owner, "", workflow, 201)
	tokA, tokB := fixtureTokenV44("a"), fixtureTokenV44("b")
	seedDeviceV44(t, db, "dev-a", "u-a", "tenant_a", fpA, tokA, 10)
	seedDeviceV44(t, db, "dev-b", "u-b", "tenant_b", fpB, tokB, 10)
	devA := "dev-a"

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
		"task_id": child1, "status": stateFailed, "package_name": "com.android.settings",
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
		"device_id": "dev-b", "workflow_id": "settings_info", "request_id": "parent2",
		"input": "go", "slots": []string{"login_verify", "main_collect"}, "tenant_id": "tenant_b",
	}, 201)
	c1 := parent2["child_task_id"].(string)
	call(http.MethodPost, "/api/v1/tasks/claim", tokB, fpB, map[string]string{"request_id": "cb"}, 200)
	// v4.4: verified feedback requires an issued final read in this claim epoch.
	// Seed the finished step + legacy issue exactly as a real device turn would.
	var c1Epoch int64
	if err := db.db.QueryRow(`SELECT state_epoch FROM control_v1_claim_receipts WHERE task_id=?`, c1).Scan(&c1Epoch); err != nil {
		t.Fatal(err)
	}
	if _, err := db.db.Exec(`INSERT INTO control_steps(task_id,step_id,request_hash,response,started_at,finished) VALUES(?,?,?,?,?,1)`,
		c1, "step-c1", digest("c1"), []byte(`{"ok":1}`), 1); err != nil {
		t.Fatal(err)
	}
	// The claim epoch's step tally must match the seeded finished step so the
	// verified prefix is a current, reconciled receipt (not RECONCILE_REQUIRED).
	if _, err := db.db.Exec(`UPDATE control_tasks SET step_count=1 WHERE id=?`, c1); err != nil {
		t.Fatal(err)
	}
	if _, err := db.db.Exec(`INSERT INTO control_observed_final_issues(task_id,answer_step_id,target_version,state_epoch) VALUES(?,?,?,?)`,
		c1, "step-c1", "1.0", c1Epoch); err != nil {
		t.Fatal(err)
	}
	// v4.4 hardening: a verified prefix only checkpoints; a multi-slot parent
	// must NOT replay the workflow as its next stage without a fresh,
	// stage-specific authority grant. The parent receipt itself advertises
	// FRESH_STAGE_AUTHORITY_REQUIRED, so the parent pauses for human review
	// (hence the test name) instead of auto-advancing slot 1.
	if parent2["continuation"] != "FRESH_STAGE_AUTHORITY_REQUIRED" {
		t.Fatalf("multi-slot parent must require fresh stage authority, got %v", parent2["continuation"])
	}
	call(http.MethodPost, "/api/v1/telemetry/feedback", tokB, fpB, map[string]any{
		"task_id": c1, "status": stateVerified, "package_name": "com.android.settings",
		"target_app_version": "1.0", "checkpoints": []string{"details"}, "guard_violations": 0,
		"nodes": []map[string]string{{"resource_id": resource, "class_name": "TextView"}},
	}, 202)
	time.Sleep(20 * time.Millisecond)
	var pStatus, disposition, next string
	if err := db.db.QueryRow(`SELECT status,json_extract(session_vars,'$.checkpoint.disposition') FROM control_parent_tasks WHERE id=?`,
		parent2["parent_id"]).Scan(&pStatus, &disposition); err != nil {
		t.Fatal(err)
	}
	if pStatus != stateHuman || disposition != "FRESH_STAGE_AUTHORITY_REQUIRED" {
		t.Fatalf("parent must pause for fresh stage authority: status=%q disposition=%q", pStatus, disposition)
	}
	_ = db.db.QueryRow(`SELECT COALESCE(child_task_id,'') FROM control_parent_children WHERE parent_id=? AND slot_index=1`, parent2["parent_id"]).Scan(&next)
	if next != "" {
		t.Fatalf("slot 1 advanced without fresh stage authority: %q", next)
	}
}

func TestGoldenFastHitAndMiss(t *testing.T) {
	ctx := context.Background()
	s := demoStore(t)
	g := newGovSeed(t, s)
	_ = setControlSetting(ctx, s.db, settingGoldenFast, "1")
	// Even a legitimately reviewed active golden must never manufacture a model
	// tool call: the fast execution channel is permanently disabled by design,
	// and no setting or environment override may re-enable an unaudited channel.
	g.goldenTrajectory("g1", "ok path", 1, "active")
	if goldenFastEnabled(ctx, s.db) {
		t.Fatal("golden fast channel must stay disabled regardless of settings")
	}
	offered := map[string]bool{"phone_observe": true, "phone_tap": true}
	if _, ok := tryGoldenFastStack(ctx, s.db, g.wf, g.pkg, g.anchor, 2, offered, g.tenant); ok {
		t.Fatal("knowledge must never manufacture a model tool call (matching step)")
	}
	if _, ok := tryGoldenFastStack(ctx, s.db, g.wf, g.pkg, g.anchor, 9, offered, g.tenant); ok {
		t.Fatal("knowledge must never manufacture a model tool call (mismatched step)")
	}
}

func TestDispatchPausedBlocks(t *testing.T) {
	const owner = "test-owner-secret-long-enough-for-a-fixture"
	const host = "relay.example.test"
	fp := strings.Repeat("c", 64)
	const resource = "com.android.settings:id/details"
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
		"scope_boundary": map[string]any{"allowed_packages": []string{"com.android.settings"}, "max_steps": 5, "max_duration_sec": 60, "quota_per_run": 5},
		"pre_conditions": map[string]any{"target_package": "com.android.settings"},
		"completion_boundary": map[string]any{"required_checkpoints": []checkpoint{{"details", resource}},
			"post_conditions": map[string]any{"package_name": "com.android.settings", "required_resource_ids": []string{resource}},
			"evidence_schema": map[string]any{"required": []string{"details"}}},
		"error_boundary": map[string]string{"on_false_done": "retry_once"},
	}
	call(http.MethodPost, "/api/v1/admin/workflows", owner, "", workflow, 201)
	tok := fixtureTokenV44("c")
	seedDeviceV44(t, db, "dev-pause", "u-pause", "default", fp, tok, 3)
	call(http.MethodPost, "/api/v1/admin/dispatch-pause", owner, "", map[string]any{"paused": true}, 200)
	busy := call(http.MethodPost, "/api/v1/tasks/dispatch", tok, fp, map[string]string{"workflow_id": "settings_info", "request_id": "x"}, 503)
	if busy["error"].(map[string]any)["code"] != "DISPATCH_PAUSED" {
		t.Fatalf("%v", busy)
	}
}
