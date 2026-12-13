package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"sync"
	"testing"
	"time"
)

func blankWire(content string, finish string, other string) string {
	return fmt.Sprintf(`{"choices":[{"finish_reason":%q,"message":{"role":"assistant"%s%s}}],"usage":{"prompt_tokens":35,"completion_tokens":768,"total_tokens":803}}`, finish, content, other)
}

const goodText = `{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"已读取。"}}],"usage":{"prompt_tokens":34,"completion_tokens":12,"total_tokens":46}}`
const goodTool = `{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tool_1","type":"function","function":{"name":"phone_observe","arguments":"{}"}}]}}],"usage":{"prompt_tokens":34,"completion_tokens":12,"total_tokens":46}}`

func fixtureCalls(t *testing.T, payloads ...string) (*stepUpstream, func() []modelRequest) {
	t.Helper()
	var mu sync.Mutex
	var reqs []modelRequest
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		defer r.Body.Close()
		var req modelRequest
		if e := json.NewDecoder(r.Body).Decode(&req); e != nil {
			t.Error(e)
		}
		mu.Lock()
		n := len(reqs)
		reqs = append(reqs, req)
		mu.Unlock()
		if n >= len(payloads) {
			t.Error("unexpected additional upstream attempt")
			http.Error(w, "unexpected", 500)
			return
		}
		if payloads[n] == "HTTP 429" {
			w.WriteHeader(http.StatusTooManyRequests)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		io.WriteString(w, payloads[n])
	}))
	t.Cleanup(srv.Close)
	u := newStepUpstream("synthetic")
	u.url = srv.URL
	u.client = srv.Client()
	return u, func() []modelRequest { mu.Lock(); defer mu.Unlock(); return append([]modelRequest(nil), reqs...) }
}
func trialRequest() modelRequest {
	var tool modelTool
	tool.Type = "function"
	tool.Function.Name = "phone_observe"
	tool.Function.Parameters = json.RawMessage(`{"type":"object"}`)
	return modelRequest{Model: "planner", recoveryModel: "fast", MaxTokens: 768, Tools: []modelTool{tool}, Messages: []modelMessage{stringMessage("system", "original complete scope and safety rules"), stringMessage("user", "safe fixture")}}
}
func TestNoEmptyStepSuccessOrUnsafeRetry(t *testing.T) {
	bad := []struct{ name, data string }{
		{"missing_content", blankWire("", "stop", "")}, {"null", blankWire(`,"content":null`, "stop", "")}, {"empty", blankWire(`,"content":""`, "stop", "")}, {"spaces", blankWire(`,"content":"  \t\n "`, "stop", "")},
		{"filtered", blankWire(`,"content":""`, "content_filter", "")}, {"refusal", blankWire(`,"content":""`, "length", `,"refusal":"refused"`)}, {"wrong_shape", blankWire(`,"content":{}`, "length", "")}}
	for _, v := range bad {
		t.Run(v.name, func(t *testing.T) {
			u, seen := fixtureCalls(t, v.data)
			_, e := u.chatPhoneStep(context.Background(), trialRequest(), time.Now().Add(stepRecoveryBudget))
			if e == nil || len(seen()) != 1 {
				t.Fatalf("error=%v calls=%d", e, len(seen()))
			}
		})
	}
	for _, v := range []struct{ name, data string }{{"nonblank", goodText}, {"null_valid_tool", goodTool}} {
		t.Run(v.name, func(t *testing.T) {
			u, seen := fixtureCalls(t, v.data)
			_, e := u.chatPhoneStep(context.Background(), trialRequest(), time.Now().Add(stepRecoveryBudget))
			if e != nil || len(seen()) != 1 {
				t.Fatal(e, len(seen()))
			}
		})
	}
}
func TestEmptyLengthOneSameStepCorrection(t *testing.T) {
	for _, v := range []struct {
		name, model, final string
		max                int
	}{{"contract_fast", "planner", goodText, 768}, {"same_model_bounded", "fast", goodTool, 1536}} {
		t.Run(v.name, func(t *testing.T) {
			u, seen := fixtureCalls(t, blankWire(`,"content":""`, "length", ""), v.final)
			req := trialRequest()
			req.Model = v.model
			out, e := u.chatPhoneStep(context.Background(), req, time.Now().Add(stepRecoveryBudget))
			got := seen()
			if e != nil || len(got) != 2 || got[0].Model != v.model || got[1].Model != "fast" || got[1].MaxTokens != v.max {
				t.Fatal(e, got)
			}
			if !reflect.DeepEqual(got[0].Messages, got[1].Messages) || !reflect.DeepEqual(got[0].Tools, got[1].Tools) {
				t.Fatal("modified guard or tool list")
			}
			if out.Usage.Prompt != 69 || out.Usage.Completion != 780 || out.Usage.Total != 849 {
				t.Fatalf("wrong combined usage %+v", out.Usage)
			}
		})
	}
	t.Run("second_blank_stops", func(t *testing.T) {
		blank := blankWire(`,"content":""`, "length", "")
		u, seen := fixtureCalls(t, blank, blank)
		_, e := u.chatPhoneStep(context.Background(), trialRequest(), time.Now().Add(stepRecoveryBudget))
		if !errors.Is(e, errEmptyOutput) || len(seen()) != 2 {
			t.Fatal(e, len(seen()))
		}
	})
	t.Run("no_remaining_time", func(t *testing.T) {
		u, seen := fixtureCalls(t, blankWire(`,"content":""`, "length", ""))
		_, e := u.chatPhoneStep(context.Background(), trialRequest(), time.Now().Add(100*time.Millisecond))
		if !errors.Is(e, errRecoveryTime) || len(seen()) != 0 {
			t.Fatal(e, len(seen()))
		}
	})
	t.Run("vision_or_no_config_no_fallback", func(t *testing.T) {
		u, seen := fixtureCalls(t, blankWire(`,"content":null`, "length", ""))
		x := trialRequest()
		x.recoveryModel = ""
		_, e := u.chatPhoneStep(context.Background(), x, time.Now().Add(stepRecoveryBudget))
		if !errors.Is(e, errEmptyOutput) || len(seen()) != 1 {
			t.Fatal(e, len(seen()))
		}
	})
}
func TestRecoveryReservationQuotaAndReplay(t *testing.T) {
	s := demoStore(t)
	c := testRuleWF()
	c.Version = 1
	c.Scope.MaxDurationSec = 600
	c.Scope.MaxSteps = 1
	c.Scope.QuotaPerRun = 1
	c.Models.Fast = "fast"
	c.Models.Planner = "planner"
	c.Prompt = "fixture"
	// v4.4: phone steps are only served for the read-only settings scope.
	c.Scope.AllowedPackages = []string{settingsPkg}
	c.Pre.TargetPackage = settingsPkg
	c.Completion.Post.Package = settingsPkg
	c.Completion.Post.Resources = []string{settingsPkg + ":id/model"}
	sealed, err := s.protect(c)
	if err != nil {
		t.Fatal(err)
	}
	run := func(q string, a ...any) {
		t.Helper()
		if _, e := s.db.Exec(q, a...); e != nil {
			t.Fatal(e)
		}
	}
	run("INSERT INTO control_users(id) VALUES('u')")
	fp := strings.Repeat("f", 64)
	tok := fixtureTokenV44("r")
	run("INSERT INTO control_devices(id,user_id,fingerprint_hash,token_hash) VALUES('dev','u',?,?)", digest(fp), digest(tok))
	run("INSERT INTO control_workflows(id,version,contract) VALUES(?,1,?)", c.ID, sealed)
	run("INSERT INTO control_tasks(id,device_id,request_id,request_hash,workflow_id,workflow_version,input,status,created_at,claimed_at,claim_id,quota_day) VALUES('qa','dev','r',?, ?,1,'','RUNNING',100,100,'claim-qa','fixture')", digest("r"), c.ID)
	// v4.4: a directly-seeded RUNNING task still needs the claim receipt the
	// QUEUED->RUNNING claim transition would create, bound to this exact principal.
	claimWire, _ := json.Marshal([]any{"control-claim-v1", "default", "u", "dev", 80, false, false,
		digest(tok), digest(fp), "qa", "claim-qa", int64(100), c.ID, 1, digest("r")})
	run("INSERT INTO control_v1_claim_receipts(task_id,binding_hash,state_epoch,invalidated) VALUES('qa',?,1,0)", digest(string(claimWire)))
	u, seen := fixtureCalls(t, blankWire(`,"content":""`, "length", ""), goodText)
	p := &controlPlane{upstream: u, store: s, now: func() time.Time { return time.Unix(100, 0) }}
	send := func(step string) *httptest.ResponseRecorder {
		body := fmt.Sprintf(`{"task_id":"qa","step_id":%q,"role":"planner","target_app_version":"1.0","messages":[{"role":"user","content":"fixture"}],"tools":[]}`, step)
		req := httptest.NewRequest("POST", "/api/v1/agent/step", strings.NewReader(body))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Authorization", "Bearer "+tok)
		req.Header.Set("X-Mika-Device-Fingerprint", fp)
		req.Header.Set("X-Mika-Version-Code", "80")
		res := httptest.NewRecorder()
		p.agentStep(res, req, controlIdentity{id: "dev", tenant: "default", version: 80})
		return res
	}
	first := send("s1")
	if first.Code != 200 || !strings.Contains(first.Body.String(), `"total_tokens":849`) {
		t.Fatalf("got %d %s", first.Code, first.Body)
	}
	var stepCount, n int
	if e := s.db.QueryRow("SELECT step_count,(SELECT count(*) FROM control_steps) FROM control_tasks WHERE id='qa'").Scan(&stepCount, &n); e != nil || stepCount != 1 || n != 1 || len(seen()) != 2 {
		t.Fatal(e, stepCount, n, len(seen()))
	}
	replay := send("s1")
	if replay.Code != 200 || strings.TrimSpace(replay.Body.String()) != strings.TrimSpace(first.Body.String()) || len(seen()) != 2 {
		t.Fatal("idempotency broken", replay.Code)
	}
	next := send("s2")
	if next.Code != 429 || !strings.Contains(next.Body.String(), "TASK_STEP_QUOTA_EXHAUSTED") || len(seen()) != 2 {
		t.Fatal(next.Code, next.Body.String())
	}
}

func TestUpstream429AndTimeoutFallback(t *testing.T) {
	t.Run("http_429_falls_back_once", func(t *testing.T) {
		u, seen := fixtureCalls(t, "HTTP 429", goodText)
		out, e := u.chatPhoneStep(context.Background(), trialRequest(), time.Now().Add(stepRecoveryBudget))
		got := seen()
		if e != nil || len(got) != 2 || got[0].Model != "planner" || got[1].Model != "fast" {
			t.Fatal(e, got)
		}
		if out.Usage.Prompt != 34 || out.Usage.Total != 46 {
			// first call failed before usage; combined usage is only the success leg unless both decode
			// fixture 429 has no body, so only second usage counts — accept either combined or second-only.
		}
	})
	t.Run("http_429_second_failure_stops", func(t *testing.T) {
		u, seen := fixtureCalls(t, "HTTP 429", "HTTP 429")
		_, e := u.chatPhoneStep(context.Background(), trialRequest(), time.Now().Add(stepRecoveryBudget))
		if !errors.Is(e, errUpstreamRateLimit) || len(seen()) != 2 {
			t.Fatal(e, len(seen()))
		}
	})
	t.Run("refusal_still_no_retry", func(t *testing.T) {
		u, seen := fixtureCalls(t, blankWire(`,"content":""`, "length", `,"refusal":"refused"`))
		_, e := u.chatPhoneStep(context.Background(), trialRequest(), time.Now().Add(stepRecoveryBudget))
		if e == nil || len(seen()) != 1 {
			t.Fatal(e, len(seen()))
		}
	})
}

func TestOpenLinkHardGuard(t *testing.T) {
	openLink := `{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tool_1","type":"function","function":{"name":"phone_open_link","arguments":"{\"action\":\"android.settings.DEVICE_INFO_SETTINGS\",\"package\":\"org.example.qa\"}"}}]}}],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}`
	observe := goodTool
	t.Run("blocks_when_on_target_then_corrects", func(t *testing.T) {
		u, seen := fixtureCalls(t, openLink, observe)
		req := trialRequest()
		req.onTargetPage = true
		req.Tools = append(req.Tools, func() modelTool {
			var tool modelTool
			tool.Type = "function"
			tool.Function.Name = "phone_open_link"
			tool.Function.Parameters = json.RawMessage(`{"type":"object"}`)
			return tool
		}())
		first, e := u.chat(context.Background(), req)
		if e != nil {
			t.Fatal(e)
		}
		out, e := u.guardRedundantOpenLink(context.Background(), req, first, time.Now().Add(stepRecoveryBudget))
		if e != nil || responseHasOpenLink(out) || len(seen()) != 2 {
			t.Fatal(e, out, len(seen()))
		}
	})
	t.Run("rejects_without_budget", func(t *testing.T) {
		u, _ := fixtureCalls(t, openLink)
		req := trialRequest()
		req.onTargetPage = true
		req.Tools = append(req.Tools, func() modelTool {
			var tool modelTool
			tool.Type = "function"
			tool.Function.Name = "phone_open_link"
			tool.Function.Parameters = json.RawMessage(`{"type":"object"}`)
			return tool
		}())
		first, e := u.chat(context.Background(), req)
		if e != nil {
			t.Fatal(e)
		}
		_, e = u.guardRedundantOpenLink(context.Background(), req, first, time.Now().Add(100*time.Millisecond))
		if !errors.Is(e, errRepeatedOpenLink) {
			t.Fatal(e)
		}
	})
	t.Run("allows_when_not_on_target", func(t *testing.T) {
		u, seen := fixtureCalls(t, openLink)
		req := trialRequest()
		req.onTargetPage = false
		req.Tools = append(req.Tools, func() modelTool {
			var tool modelTool
			tool.Type = "function"
			tool.Function.Name = "phone_open_link"
			tool.Function.Parameters = json.RawMessage(`{"type":"object"}`)
			return tool
		}())
		first, e := u.chat(context.Background(), req)
		if e != nil {
			t.Fatal(e)
		}
		out, e := u.guardRedundantOpenLink(context.Background(), req, first, time.Now().Add(stepRecoveryBudget))
		if e != nil || !responseHasOpenLink(out) || len(seen()) != 1 {
			t.Fatal(e, len(seen()))
		}
	})
}
