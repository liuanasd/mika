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
	"time"
)

// Private HTTP, production P-256 registration, consent, SQLite transactions,
// real preflights and terminal receipts. Only UI observations/model replies
// are synthetic. No seeded assets, hits, score rows or production credentials.
type strategyPairFixture struct {
	pins *planV2Gateway
	cancelWireFixture
	master, draft, review string
	now                   time.Time
	afterLaunch           func()
}

func newStrategyPair(t *testing.T) *strategyPairFixture {
	f := &strategyPairFixture{cancelWireFixture: newCancelWireFixture(t), now: time.Now()}
	c := f.g.control
	c.now = func() time.Time { return f.now }
	c.trainerSelectorBudget = 2 * time.Second
	old := knowledgeHeadPath
	t.Cleanup(func() { knowledgeHeadPath = old })
	dir := t.TempDir()
	pairMust(t, os.Chmod(dir, 0700))
	knowledgeHeadPath = filepath.Join(dir, "knowledge.head")
	var gen int64
	var marker string
	pairMust(t, c.store.db.QueryRow("SELECT generation,marker FROM control_knowledge_head").Scan(&gen, &marker))
	pairMust(t, os.WriteFile(knowledgeHeadPath, []byte(knowledgeHeadLine(gen, marker)), 0600))
	home, err := os.UserHomeDir()
	pairMust(t, err)
	protected, err := os.MkdirTemp(home, ".pair-review-")
	pairMust(t, err)
	c.trainerTokenFile = filepath.Join(protected, "trainer.token")
	t.Cleanup(func() { os.Remove(c.trainerTokenFile); os.Remove(protected) })
	f.master = "mktr_" + digest(secret())
	f.draft = string(trainerScopedKey([]byte(f.master), "mkdr_"))
	f.review = string(trainerScopedKey([]byte(f.master), "mkrv_"))
	pairMust(t, os.WriteFile(c.trainerTokenFile, []byte(f.master), 0600))
	return f
}

func pairMust(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}

func (f *strategyPairFixture) request(path, key string, body any, want int) []byte {
	f.t.Helper()
	f.now = f.now.Add(2 * time.Second)
	raw, err := json.Marshal(body)
	pairMust(f.t, err)
	method := "POST"
	if body == nil {
		method = "GET"
		raw = nil
	}
	r := httptest.NewRequest(method, f.g.base+"/api/v1/"+path, bytes.NewReader(raw))
	r.RemoteAddr = "127.0.0.1:12345"
	r.Header.Set("Authorization", "Bearer "+key)
	if body != nil {
		r.Header.Set("Content-Type", "application/json")
	}
	if key == f.token {
		r.Header.Set("X-Mika-Device-Fingerprint", f.fp)
		r.Header.Set("X-Mika-Version-Code", "89")
		if path == "telemetry/feedback" {
			r.Header.Set(experiencePolicyHeader, "v1")
			r.Header.Set("X-Mika-Capabilities", generalCap)
		} else {
			r.Header.Set("X-Mika-Plan", "v2")
			r.Header.Set(experienceModeHeader, "v1-on")
		}
	}
	w := httptest.NewRecorder()
	f.g.ServeHTTP(w, r)
	if w.Code != want || !json.Valid(w.Body.Bytes()) {
		f.t.Fatalf("%s status=%d want=%d", path, w.Code, want)
	}
	if path == "trainer/evaluations" {
		for _, value := range []string{"task_", "org.example.reader", "search", f.device, f.fp, f.master, "signing_digest", "tenant_id", "trace_json", "RoutedAction"} {
			if strings.Contains(w.Body.String(), value) {
				f.t.Fatal("private field in evaluation response")
			}
		}
	}
	return w.Body.Bytes()
}

func (f *strategyPairFixture) publish(version int, route string) {
	f.t.Helper()
	f.request("trainer/strategies", f.draft, map[string]any{"asset_id": "pair", "version": version, "status": "pending_review", "package_name": "org.example.reader", "rom_family": "OriginOS", "android_api": 36, "app_version": "123", "scope": "third_party", "intent": "search", "hint": "verify_detail", "route": route}, 201)
	var q struct {
		Pending []trainerDraft `json:"pending_review"`
	}
	pairMust(f.t, json.Unmarshal(f.request("trainer/metrics?status=pending_review", f.review, nil, 200), &q))
	if len(q.Pending) != 1 || q.Pending[0].Version != version {
		f.t.Fatal("missing private draft")
	}
	f.request("trainer/evaluations", f.review, map[string]any{"asset_id": "pair", "version": version, "operation": "approve", "content_digest": q.Pending[0].ContentDigest}, 200)
}

func (f *strategyPairFixture) task(n int, mode string) string {
	t := f.t
	t.Helper()
	sys := false
	const pkg = "org.example.reader"
	in := planV2Input{TaskID: fmt.Sprintf("task_%032x", n), Step: 1, GoalRevision: 1, Goal: "search", ROMFamily: "OriginOS", AndroidAPI: 36, Package: "com.wangzan101.mika.dev", Version: "89", Capabilities: []string{"open_app", "wait", "observe", "back", "finish", "fail"}, Apps: []planV2App{{Package: pkg, Label: "Reader", Version: "123", Signer: digest("fixture-app"), System: &sys}}}
	if mode == "goal" || mode == "adverse_goal" {
		in.Goal = "search another"
	}
	if mode == "signer" || mode == "adverse_signer" {
		in.Apps[0].Signer = digest("different-app")
	}
	frame := func() string {
		if mode == "adverse_reused_frame" && in.Step == 5 {
			return fmt.Sprintf("%032x", 45)
		}
		return fmt.Sprintf("%032x", n*10+in.Step)
	}
	step := func(a planV2Action) {
		t.Helper()
		up := newStepUpstream("test-local-only")
		if f.pins != nil {
			up.gateway = f.pins
		}
		retried := false
		up.client.Transport = v33ReplyTransport(func(r *http.Request) (*http.Response, error) {
			if r.URL.String() != localModelEndpoint {
				return nil, fmt.Errorf("unexpected destination")
			}
			if mode == "adverse_retry" && a.Type == "fail" && !retried {
				retried = true
				return &http.Response{StatusCode: 503, Header: make(http.Header), Body: io.NopCloser(strings.NewReader("{}"))}, nil
			}
			act, _ := json.Marshal(a)
			var model string
			if f.pins != nil {
				var request struct{ Model string }
				pairMust(t, json.NewDecoder(r.Body).Decode(&request))
				p, ok := f.pins.snapshot().profile(request.Model)
				if !ok {
					t.Fatal("unknown supplied alias")
				}
				model = p.modelID
				if mode == "adverse_model" && a.Type == "fail" {
					model = "different-model"
				}
			}
			body, _ := json.Marshal(map[string]any{"model": model, "choices": []any{map[string]any{"message": map[string]any{"content": string(act)}, "finish_reason": "stop"}}})
			return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(bytes.NewReader(body))}, nil
		})
		f.g.control.upstream = up
		in.FrameID = frame()
		var out planV2Output
		pairMust(t, json.Unmarshal(f.request("agent/step", f.token, &in, 200), &out))
		if out.Type != a.Type || out.FrameID != in.FrameID || !planV2CP.MatchString(out.CheckpointID) || !planV2ActionID.MatchString(out.ActionID) {
			t.Fatalf("step %d wrong proposal %s", in.Step, out.Type)
		}
		if out.Type == "open_app" || out.Type == "back" {
			f.request("tasks/state", f.token, map[string]string{"state": "STATUS", "task_id": in.TaskID, "action_id": out.ActionID}, 200)
		}
		in.Step++
		in.CheckpointID = out.CheckpointID
		in.Receipt = &planV2Receipt{ActionID: out.ActionID, Result: "APPLIED"}
	}
	step(planV2Action{Type: "open_app", Package: pkg})
	if f.afterLaunch != nil {
		f.afterLaunch()
		f.afterLaunch = nil
	}
	in.Package, in.Version = pkg, "123"
	if mode != "" {
		in.Controls = []planV2Node{{Ref: "e1", Text: "Reader list", Role: "TextView", Resource: pkg + ":id/list"}}
		step(planV2Action{Type: "wait"})
		step(planV2Action{Type: "back"})
	}
	in.Controls = []planV2Node{{Ref: "e1", Text: "Reader details", Role: "TextView", Resource: pkg + ":id/title"}}
	if mode == "target" {
		in.Controls[0].Resource = pkg + ":id/another"
	}
	want := stateVerified
	if strings.HasPrefix(mode, "adverse") {
		if mode == "adverse_content" {
			in.Controls[0].Text = "different on same resource"
		}
		step(planV2Action{Type: "back"})
		in.Receipt.Result, in.Receipt.Reason = "NO_CHANGE", "NO_EFFECT"
		reason := "NO_SAFE_PATH"
		switch mode {
		case "adverse_changed":
			in.Controls[0].Text = "different after action"
		case "adverse_notissued":
			in.Receipt.Reason = "PAGE_CHANGED"
		case "adverse_missing":
			reason = "MISSING_CAPABILITY"
		case "adverse_default":
			reason = ""
		}
		step(planV2Action{Type: "fail", Reason: reason})
		in.Receipt.Result, in.Receipt.Reason = "FAILED", "NO_PATH"
		in.Controls, in.Apps, in.Capabilities = nil, nil, nil
		in.Goal, in.Package, in.Version = "", "", ""
		want = stateFailed
	} else {
		step(planV2Action{Type: "finish", Ref: "e1", Text: "Reader details"})
		in.Receipt.Result = "VERIFIED"
	}
	in.FrameID = frame()
	var reply struct{ State string }
	pairMust(t, json.Unmarshal(f.request("agent/step", f.token, &in, 200), &reply))
	if reply.State != want {
		t.Fatalf("unverified %d", n)
	}
	return in.TaskID
}

func (f *strategyPairFixture) check(version int, status string, score int) {
	f.t.Helper()
	var state string
	var confidence int
	pairMust(f.t, f.g.control.store.db.QueryRow("SELECT status,confidence FROM control_trainer_assets WHERE asset_id='pair' AND version=?", version).Scan(&state, &confidence))
	if state != status || confidence != score {
		f.t.Fatalf("v%d got %s %d want %s %d", version, state, confidence, status, score)
	}
}

func (f *strategyPairFixture) setup(mode string) map[string]any {
	f.t.Helper()
	f.publish(1, "backup")
	f.task(1, "")
	f.task(2, "")
	f.check(1, "active", 70)
	base := f.task(3, mode)
	f.check(1, "active", 75)
	f.publish(2, "adaptive")
	f.check(2, "canary", 60)
	return map[string]any{"operation": "bind_strategy", "asset_id": "pair", "version": 2, "baseline_version": 1, "baseline_task_id": base}
}

func TestC10StrategyReviewHTTP(t *testing.T) {
	f := newStrategyPair(t)
	body := f.setup("")
	send := func(key string, want int) map[string]any {
		t.Helper()
		var out map[string]any
		pairMust(t, json.Unmarshal(f.request("trainer/evaluations", key, body, want), &out))
		return out
	}
	for _, k := range []string{f.review, f.draft} {
		send(k, 403)
	}
	f.request("trainer/evaluations", f.token, body, 401)
	// The prior promotion receipt was a canary when issued. Only a
	// subsequent run of the active baseline can be bound.
	base := body["baseline_task_id"]
	body["baseline_task_id"] = fmt.Sprintf("task_%032x", 2)
	send(f.master, 409)
	body["baseline_task_id"] = base
	body["baseline_version"] = 2
	send(f.master, 400)
	body["baseline_version"] = 1
	body["delta"] = -20
	send(f.master, 400)
	delete(body, "delta")
	if send(f.master, 200)["baseline_calls"] != float64(2) {
		t.Fatal("baseline calls")
	}
	send(f.master, 409)
	body["operation"] = "compare_strategy"
	body["candidate_task_id"] = fmt.Sprintf("task_%032x", 2)
	send(f.master, 409)
	body["candidate_task_id"] = f.task(4, "long")
	f.check(2, "canary", 65)
	for _, k := range []string{f.review, f.draft} {
		send(k, 403)
	}
	result := send(f.master, 200)
	seal, _ := result["review_digest"].(string)
	if !validDigest(seal) || result["candidate_calls"] != float64(4) || result["retire_eligible"] != true {
		t.Fatal("missing real comparison")
	}
	f.check(2, "canary", 65)
	body["operation"] = "retire_strategy"
	send(f.master, 400)
	body["review_digest"] = strings.Repeat("a", 64)
	send(f.master, 409)
	body["review_digest"] = seal
	for _, k := range []string{f.review, f.draft} {
		send(k, 403)
	}
	body["asset_id"] = "other_strategy"
	send(f.master, 409)
	body["asset_id"] = "pair"
	body["version"] = 3
	send(f.master, 409)
	body["version"] = 2
	body["candidate_task_id"] = body["baseline_task_id"]
	send(f.master, 400)
	body["candidate_task_id"] = fmt.Sprintf("task_%032x", 4)
	db := f.g.control.store.db
	_, err := db.Exec(`CREATE TRIGGER fail_audit BEFORE INSERT ON control_trainer_events WHEN NEW.operation='reviewed_retirement' BEGIN SELECT RAISE(ABORT,'test'); END`)
	pairMust(t, err)
	send(f.master, 503)
	f.check(2, "canary", 65)
	f.check(1, "active", 75)
	_, err = db.Exec("DROP TRIGGER fail_audit")
	pairMust(t, err)
	if send(f.master, 200)["status"] != "stale" {
		t.Fatal("not retired")
	}
	send(f.master, 409)
	f.check(2, "stale", 65)
	f.check(1, "active", 75)
	var events int
	pairMust(t, db.QueryRow("SELECT count(*) FROM control_trainer_events WHERE operation='reviewed_retirement' AND related_version=1 AND related_id=?", seal).Scan(&events))
	if events != 1 {
		t.Fatal("unexpected event count")
	}
	f.task(5, "")
	f.check(1, "active", 80)
	f.check(2, "stale", 65)
	t.Log("verified sessions calls=2 vs 4; operator only; event abort rolled back; reviewed canary stale at 65, unchanged baseline 75 selected on next task; replay 409")
}

func TestC10StrategyReviewExcludesDrift(t *testing.T) {
	for _, mode := range []string{"goal", "signer", "actor", "target", "inflight", "unused", "equal", "adjusted", "promoted", "rotated", "expired", "optout", "witness"} {
		t.Run(mode, func(t *testing.T) {
			f := newStrategyPair(t)
			baselineMode := ""
			if mode == "equal" {
				baselineMode = "long"
			}
			body := f.setup(baselineMode)
			send := func(want int) map[string]any {
				t.Helper()
				var out map[string]any
				pairMust(t, json.Unmarshal(f.request("trainer/evaluations", f.master, body, want), &out))
				return out
			}
			if mode == "inflight" {
				f.afterLaunch = func() { send(200) }
			} else {
				send(200)
			}
			if mode == "actor" {
				other := newTestInstallation(t)
				f.token, f.device = other.register(t, f.g, other.fp, 200)
				f.fp = other.fp
			}
			shape := mode
			if mode == "unused" {
				shape = ""
			}
			trial := f.task(4, shape)
			body["operation"] = "compare_strategy"
			body["candidate_task_id"] = trial
			expected, score := "canary", 65
			switch mode {
			case "goal", "signer", "actor", "target", "inflight":
				send(409)
			case "unused":
				score = 60
				send(409)
			case "equal":
				out := send(200)
				if out["retire_eligible"] != false || out["review_digest"] != nil || out["candidate_calls"] != float64(4) || out["baseline_calls"] != out["candidate_calls"] {
					t.Fatal("unwarranted retirement")
				}
				body["operation"] = "retire_strategy"
				body["review_digest"] = strings.Repeat("b", 64)
				send(409)
			default:
				out := send(200)
				seal, _ := out["review_digest"].(string)
				if !validDigest(seal) {
					t.Fatal("expected matched pair")
				}
				body["operation"] = "retire_strategy"
				body["review_digest"] = seal
				switch mode {
				case "adjusted":
					// Undo the score change as well; the old approval still
					// cannot cross intervening operator decisions.
					for _, delta := range []int{-1, 1} {
						f.request("trainer/evaluations", f.master, map[string]any{"operation": "adjust", "asset_id": "pair", "version": 2, "delta": delta}, 200)
					}
				case "promoted":
					f.task(5, "long")
					expected, score = "active", 70
				case "rotated":
					old := f.master
					f.master = "mktr_" + digest(secret())
					pairMust(t, os.WriteFile(f.g.control.trainerTokenFile, []byte(f.master), 0600))
					f.request("trainer/evaluations", old, body, 401)
				case "expired":
					f.now = f.now.Add(24 * time.Hour)
				case "optout":
					for _, enabled := range []bool{false, true} {
						f.request("telemetry/feedback", f.token, map[string]bool{"enabled": enabled}, 200)
					}
				case "witness":
					pairMust(t, os.Rename(knowledgeHeadPath, knowledgeHeadPath+".offline"))
				}
				send(409)
			}
			f.check(1, "active", 75)
			f.check(2, expected, score)
			var count int
			pairMust(t, f.g.control.store.db.QueryRow("SELECT count(*) FROM control_trainer_events WHERE operation='reviewed_retirement'").Scan(&count))
			if count != 0 {
				t.Fatal("unexpected retirement audit")
			}
		})
	}
}
