//go:build linux

package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// A world-writable /tmp ancestor is intentionally not accepted in production.
func privatePromptPaths(t *testing.T) (config, bundle string) {
	t.Helper()
	home, err := os.UserHomeDir()
	if err != nil {
		t.Fatal(err)
	}
	parent, err := os.MkdirTemp(home, ".mika-prompt-")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(parent) })
	dir := filepath.Join(parent, "plan-v2-prompt")
	if err = os.Mkdir(dir, 0700); err != nil {
		t.Fatal(err)
	}
	return filepath.Join(parent, "plan-v2-gateway.json"), filepath.Join(dir, "prompt.json")
}

func writePromptFile(t *testing.T, path, body string) {
	t.Helper()
	if err := os.WriteFile(path+".tmp", []byte(body), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(path+".tmp", path); err != nil {
		t.Fatal(err)
	}
}

func promptWire(note string) string {
	wire, _ := json.Marshal(PromptBundle{Version: "operator.1", System: note, SHA256: digest(note)})
	return string(wire)
}

// Public Relay HTTP handler, registered device, SQLite reservation/fence and
// the actual outbound HTTP request body. The model transport is offline.
func TestPlanV2PromptLiveStepAndFrozenRetries(t *testing.T) {
	const profiles = `{"version":1,"primary":{"model":"main","context_tokens":16384,"output_tokens":1024,"format":"text","output_field":"max_tokens","reasoning":false,"vision":true},"backup":{"model":"backup","context_tokens":16384,"output_tokens":1024,"format":"text","output_field":"max_tokens","reasoning":false,"vision":true}}`
	const first = "核实第一条证据再继续。"
	const second = "检查第二条公开证据。"
	config, path := privatePromptPaths(t)
	writePromptFile(t, config, profiles)
	writePromptFile(t, path, "{")
	g := installGateway(t)
	device := newTestInstallation(t)
	token, _ := device.register(t, g, device.fp, 200)
	up := newStepUpstream("offline-fixture")
	up.gateway = newPlanV2Gateway(config)
	g.control.upstream = up
	if up.gateway.currentPrompt() != defaultPromptBundle() {
		t.Fatal("invalid startup bundle became active")
	}
	calls := 0
	up.client.Transport = v33ReplyTransport(func(r *http.Request) (*http.Response, error) {
		n := calls
		calls++
		var body modelRequest
		if n >= 5 || r.URL.String() != localModelEndpoint || json.NewDecoder(r.Body).Decode(&body) != nil || len(body.Messages) < 2 {
			t.Fatal("invalid local model request")
		}
		var system string
		if body.Messages[0].Role != "system" || json.Unmarshal(body.Messages[0].Content, &system) != nil {
			t.Fatal("missing system message")
		}
		want := []string{defaultPromptSystem, first, first, second, second}[n]
		lastMsg := body.Messages[len(body.Messages)-1]
		if strings.Count(system, want) != 1 || !strings.Contains(system, planV2Instruction) ||
			strings.Index(system, want) > strings.Index(system, planV2Instruction) ||
			strings.Contains(system, "vision_region") != (n == 3) ||
			strings.Contains(string(lastMsg.Content), want) {
			t.Fatalf("wrong authority, guidance or vision grammar at call %d", n+1)
		}
		if body.Model != []string{"main", "main", "backup", "main", "main"}[n] ||
			n == 2 && !strings.Contains(system, "No action ran.") {
			t.Fatalf("missing compact alternate at call %d: %s", n+1, body.Model)
		}
		reply := `{"choices":[{"message":{"content":"{\"action_type\":\"wait\"}"},"finish_reason":"stop"}]}`
		if n == 1 {
			// Publish and load a good replacement while the first model is
			// still answering. Its alternate must retain the earlier note.
			writePromptFile(t, path, promptWire(second))
			if up.gateway.planningPrompt() != second {
				t.Fatal("new prompt not activated")
			}
			reply = `{"choices":[{"message":{"content":""},"finish_reason":"length"}]}`
		}
		return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(reply))}, nil
	})
	var previous string
	for step := 1; step <= 4; step++ {
		if step == 2 {
			writePromptFile(t, path, promptWire(first))
		}
		if step == 4 {
			writePromptFile(t, path, strings.Replace(promptWire(first), digest(first), digest("wrong"), 1))
		}
		in := fixtureV36Image(t)
		in.TaskID = "task_" + strings.Repeat("a", 32)
		in.FrameID = fmt.Sprintf("%032x", step)
		in.Step = step
		in.Version = "1"
		in.Apps = []planV2App{{Package: in.Package, Version: in.Version, Label: "Demo", Signer: digest("fixture")}}
		if step < 3 {
			in.Level, in.Image = "", ""
			in.Capabilities = []string{"tap", "wait", "observe", "fail"}
			in.Controls = []planV2Node{{Ref: "e1", Role: "Button", Text: fmt.Sprintf("Help %d", step), Clickable: true}}
		} else {
			in.Capabilities = append(in.Capabilities, "wait")
		}
		if step == 1 {
			in.Package = "com.wangzan101.mika.dev"
			in.Controls = nil
		}
		if step > 1 {
			in.Receipt = &planV2Receipt{ActionID: previous, Result: "APPLIED"}
		}
		// transientJPEG intentionally refuses generic re-serialization.
		// Supply only this synthetic fixture at the handset wire boundary.
		raw, err := json.Marshal(struct {
			*planV2Input
			JPEG string `json:"image_base64,omitempty"`
		}{&in, string(in.Image)})
		if err != nil {
			t.Fatal(err)
		}
		r := httptest.NewRequest(http.MethodPost, g.base+"/api/v1/agent/step", bytes.NewReader(raw))
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set("X-Mika-Plan", "v2")
		r.Header.Set("X-Mika-Version-Code", "89")
		r.Header.Set("Authorization", "Bearer "+token)
		r.Header.Set("X-Mika-Device-Fingerprint", device.fp)
		if step >= 3 {
			r.Header.Set("X-Mika-Perception", "L2")
		}
		if step == 3 {
			r.Header.Set(visionRegionHeader, "v1")
		}
		w := httptest.NewRecorder()
		g.ServeHTTP(w, r)
		var out planV2Output
		if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &out) != nil || out.Type != "wait" || out.ActionID == "" ||
			(w.Header().Get(visionRegionHeader) == "v1") != (step == 3) {
			t.Fatalf("step=%d status=%d result=%s", step, w.Code, w.Body.String())
		}
		previous = out.ActionID
		var persisted string
		if err = g.control.store.db.QueryRow("SELECT trace_json||pending_json FROM control_plan_v2 WHERE task_id=?", in.TaskID).Scan(&persisted); err != nil {
			t.Fatal(err)
		}
		for _, note := range []string{first, second, defaultPromptSystem} {
			if strings.Contains(persisted, note) || strings.Contains(w.Body.String(), note) {
				t.Fatal("operator guidance escaped planning")
			}
		}
	}
	if calls != 5 || up.gateway.currentPrompt().System != second {
		t.Fatalf("wrong final state, calls=%d", calls)
	}
}

func TestPlanV2PromptRejectsInvalidData(t *testing.T) {
	const good = "Use the latest public evidence."
	config, path := privatePromptPaths(t)
	dir := filepath.Dir(path)
	writePromptFile(t, path, promptWire(good))
	gateway := newPlanV2Gateway(config)
	want := gateway.currentPrompt()
	if want.System != good || want.SHA256 != digest(good) {
		t.Fatal("trusted bundle missing at startup")
	}
	for _, tc := range []struct{ name, wire string }{
		{"trailing", promptWire(good) + `{}`},
		{"unknown", strings.Replace(promptWire(good), "{", `{"url":"unexpected",`, 1)},
		{"duplicate", strings.Replace(promptWire(good), "{", `{"syst\u0065m":"unsafe",`, 1)},
		{"case_alias", strings.Replace(promptWire(good), `"system"`, `"System"`, 1)},
		{"missing_digest", `{"version":"v2","system":"unsafe"}`},
		{"null_digest", `{"version":"v2","system":"unsafe","sha256":null}`},
		{"bad_digest", strings.Replace(promptWire("wrong"), digest("wrong"), digest(good), 1)},
		{"empty", promptWire("  ")},
		{"too_long", promptWire(strings.Repeat("中", 257))},
		{"raw_bound", promptWire(good) + strings.Repeat(" ", planV2GatewayBytes)},
		{"secret", promptWire("password: pretend")},
		{"reserved_protocol", promptWire("vision_region_v1")},
		{"invalid_utf8", strings.Replace(promptWire(good), good, "\xff", 1)},
	} {
		t.Run(tc.name, func(t *testing.T) {
			writePromptFile(t, path, tc.wire)
			b, err := loadPromptBundle(dir)
			if err == nil || b != defaultPromptBundle() || gateway.planningPrompt() != good || gateway.currentPrompt() != want {
				t.Fatal("bad file was admitted or erased the last good generation")
			}
		})
	}
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if gateway.planningPrompt() != good || newPlanV2Gateway(config).currentPrompt() != defaultPromptBundle() {
		t.Fatal("missing file reset the running snapshot or a new gateway inherited one")
	}
}

func TestPlanV2PromptOwnerChainAndSidecar(t *testing.T) {
	_, path := privatePromptPaths(t)
	dir := filepath.Dir(path)
	side := filepath.Join(dir, "prompt.sha256")
	const guidance = "Check observable changes."
	writePromptFile(t, path, `{"version":"v3","system":"Check observable changes."}`)
	writePromptFile(t, side, digest(guidance)+"\n")
	if bundle, err := loadPromptBundle(dir); err != nil || bundle.System != guidance || bundle.SHA256 != digest(guidance) {
		t.Fatal("valid protected sidecar rejected")
	}
	reject := func(why string) {
		t.Helper()
		if b, err := loadPromptBundle(dir); err == nil || b != defaultPromptBundle() {
			t.Fatalf("%s accepted", why)
		}
	}
	writePromptFile(t, path, strings.Replace(promptWire(guidance), digest(guidance), digest("wrong"), 1))
	reject("sidecar overriding an inline mismatch")
	writePromptFile(t, path, promptWire(guidance))
	writePromptFile(t, side, digest("wrong"))
	reject("conflicting sidecar")
	writePromptFile(t, side, digest(guidance))
	if err := os.Chmod(side, 0644); err != nil {
		t.Fatal(err)
	}
	reject("insecure sidecar")
	if err := os.Remove(side); err != nil {
		t.Fatal(err)
	}
	if err := os.Link(path, side); err != nil {
		t.Fatal(err)
	}
	reject("hard-linked bundle")
	if err := os.Remove(side); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(path, 0660); err != nil {
		t.Fatal(err)
	}
	reject("group-writable bundle")
	writePromptFile(t, path, promptWire(guidance))
	if err := os.Chmod(dir, 0770); err != nil {
		t.Fatal(err)
	}
	reject("group-writable parent")
	if err := os.Chmod(dir, 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(path, path+".actual"); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(path+".actual", path); err != nil {
		t.Fatal(err)
	}
	reject("symlink bundle")
}
