package main

import (
	"bytes"
	"io"
	"net/http"
	"strings"
	"sync"
	"testing"
	"time"
)

// A cross-check selects two follow-ups. Search + answer + index + article
// exhaust the four physical GETs before the second follow-up can run.
func TestC09ResearchResumeHTTP(t *testing.T) {
	for _, mode := range []string{"continue", "tampered", "off", "cancel", "new-revision", "token"} {
		t.Run(mode, func(t *testing.T) {
			f, in := c09Start(t, "cross-check storage private_goal_41")
			db := f.g.control.store.db
			config := vc89StackConfig
			var requests []string
			var mu sync.Mutex
			web, _, gets := newSearchTest(t, config, func(w http.ResponseWriter, r *http.Request) {
				w.Header().Set("Content-Type", "application/json")
				if strings.Contains(r.RequestURI, "private_") {
					t.Error("non-public query")
				}
				switch r.Host + r.URL.Path {
				case "api.stackexchange.com/2.3/search/advanced":
					q := r.URL.Query().Get("q")
					mu.Lock()
					requests = append(requests, q)
					mu.Unlock()
					switch q {
					case "android storage space":
						io.WriteString(w, vc89Question)
					case "android downloads":
						io.WriteString(w, `{"quota_remaining":3,"items":[]}`)
					default:
						t.Error("unexpected public term", q)
					}
				case "api.stackexchange.com/2.3/questions/17/answers":
					io.WriteString(w, vc89Answer)
				case "support.google.com/android/topic/7651524":
					w.Header().Set("Content-Type", "text/html")
					io.WriteString(w, vc89Index)
				case "support.google.com/android/answer/12345":
					w.Header().Set("Content-Type", "text/html")
					io.WriteString(w, vc89Article)
				default:
					t.Error("unexpected publisher")
				}
			})
			calls := 0
			up := newStepUpstream("test-only")
			up.gateway = &planV2Gateway{live: &planV2Routes{primary: planV2Capabilities{name: "main", window: 32768, output: 1024}, backup: planV2Capabilities{name: "second", window: 16384, output: 1024}}}
			up.web = web
			up.client.Transport = v33ReplyTransport(func(r *http.Request) (*http.Response, error) {
				calls++
				raw, e := io.ReadAll(r.Body)
				if e != nil || r.URL.String() != localModelEndpoint {
					t.Fatal("unexpected gateway request")
				}
				if calls == 1 {
					content := `{"action_type":"web_search","topic":"storage","platform":"android","subgoals":["downloads"]}`
					res := c09Reply(content, "main")
					if mode == "token" {
						data, _ := io.ReadAll(res.Body)
						res.Body = io.NopCloser(bytes.NewReader(bytes.Replace(data, []byte(`"total_tokens":220`), []byte(`"total_tokens":16384`), 1)))
					}
					return res, nil
				}
				if bytes.Contains(raw, []byte("Researcher")) {
					if bytes.Contains(raw, []byte("private_")) {
						t.Fatal("unsafe review")
					}
					return c09Reply(`{"checks":[1,2]}`, "second"), nil
				}
				if (mode == "off" || mode == "new-revision") && bytes.Contains(raw, []byte("UNTRUSTED_WEB_DATA")) {
					t.Error("disabled or old-revision web hints reached executor")
				}
				return c09Reply(`{"action_type":"observe"}`, "main"), nil
			})
			f.g.control.upstream = up
			got := c09Step(t, f, in)
			needCalls, needGETs := 2, int32(4)
			if mode == "token" {
				needCalls, needGETs = 1, 2
			}
			if gets.Load() != needGETs || calls != needCalls {
				t.Fatalf("expected observe + yield before executor: calls=%d HTTP=%d", calls, gets.Load())
			}
			var state, subgoals, findings, citations string
			var tokens int
			if err := db.QueryRow("SELECT status,subgoals_json,findings_json,citations_json,tokens_used FROM control_research_state WHERE user_task_id=?", in.TaskID).Scan(&state, &subgoals, &findings, &citations, &tokens); err != nil || state != "RESEARCH_STEP_BUDGET_YIELDED" || !strings.Contains(subgoals, "downloads") || !strings.Contains(findings, "Storage") || tokens != map[bool]int{true: 16384, false: 440}[mode == "token"] {
				t.Fatalf("incomplete M04: status=%s tokens=%d err=%v", state, tokens, err)
			}
			for _, blocked := range []string{"private_", "http", "image_url", "Bearer", "stackexchange", "support.google", "task_"} {
				if strings.Contains(subgoals+findings+citations, blocked) {
					t.Fatal("unsafe M04 field", blocked)
				}
			}
			// Preserve a pre-existing M04 row, including in the otherwise
			// identical same-task namespace. Re-open the actual WAL database
			// and gateway; no in-memory trace or current issuer survives.
			legacy := "c09_" + strings.Repeat("f", 64)
			if _, err := db.Exec(`INSERT INTO control_research_state(user_task_id,phase_id,status,updated_at)
                VALUES(?,?,'ACTIVE',1)`, in.TaskID, legacy); err != nil {
				t.Fatal(err)
			}
			reopen := lostWriteFixture{Dir: f.g.control.otaDir, Owner: "test-owner-secret-long-enough-for-a-fixture", Token: f.token, Device: f.device, Fingerprint: f.fp}
			if err := db.Close(); err != nil {
				t.Fatal(err)
			}
			f = reopen.open(t)
			db = f.g.control.store.db
			if mode == "cancel" {
				f.post("tasks/state", "v2", false, cancelWireBody(in.TaskID, "v2"), 200)
			} else {
				if mode == "tampered" {
					if _, err := db.Exec("UPDATE control_research_state SET subgoals_json=? WHERE user_task_id=?", strings.ReplaceAll(subgoals, "downloads", "wifi"), in.TaskID); err != nil {
						t.Fatal(err)
					}
				}
				if mode == "off" {
					config = `{"version":2,"backend":"off"}`
				}
				// Keep routing and local test transports, not an in-memory continuation.
				resumed := newStepUpstream("test-only")
				resumed.gateway = up.gateway
				resumed.client.Transport = up.client.Transport
				resumed.web = &planV2WebSource{transport: web.transport, readConfig: func(string) ([]byte, error) { return []byte(config), nil }}
				f.g.control.upstream = resumed
				in.Step++
				in.CheckpointID = got.CheckpointID
				in.FrameID = strings.Repeat("d", 32)
				in.Receipt = &planV2Receipt{ActionID: got.ActionID, Result: "APPLIED"}
				if mode == "new-revision" {
					in.RevisionNote = "offline, just observe"
				}
				c09Step(t, f, in)
			}
			var remaining int
			var check string
			if err := db.QueryRow("PRAGMA quick_check").Scan(&check); err != nil || check != "ok" {
				t.Fatal("database integrity", err)
			}
			if err := db.QueryRow("SELECT status FROM control_research_state WHERE user_task_id=? AND phase_id=?", in.TaskID, legacy).Scan(&check); err != nil || check != "ACTIVE" {
				t.Fatal("legacy row was altered", err)
			}
			if err := db.QueryRow("SELECT count(*) FROM control_research_state WHERE user_task_id=? AND phase_id<>?", in.TaskID, legacy).Scan(&remaining); err != nil || remaining != 0 {
				t.Fatal("stale M04 state", remaining, err)
			}
			mu.Lock()
			defer mu.Unlock()
			active := mode == "continue" || mode == "token"
			if active && (strings.Join(requests, ",") != "android storage space,android downloads" || gets.Load() > needGETs+4 || calls != 3) || !active && gets.Load() != needGETs {
				t.Fatalf("wrong continuation: calls=%d GETs=%d lookups=%v", calls, gets.Load(), requests)
			}
		})
	}
}

func TestC09SeparateResearchCeilingsAndBinding(t *testing.T) {
	l := researchLimits()
	if l.RequestTimeout != 10*time.Second || l.StepMaxTokens >= l.ResearchPhaseMaxTokens || l.ResearchPhaseMaxTokens >= l.UserTaskMaxTokens {
		t.Fatal("budget tiers collapsed")
	}
	p := &researchProgress{}
	p.charge(planV2Call{Cap: 1024, SystemBytes: 30, ContextBytes: 50})
	if p.Reported != 0 || p.Charge <= 1024 {
		t.Fatal("missing usage treated as measured")
	}
	p.Charge = l.ResearchPhaseMaxTokens
	trace := planV2Trace{Revision: 1, TaskID: "task", TenantID: "tenant", DeviceID: "local", Web: []planV2WebEvidence{{Step: 1, Revision: 1, Research: &planV36Research{Progress: p}}}}
	if !p.exhausted(&trace) || p.Status != "RESEARCH_PHASE_BUDGET_EXHAUSTED" {
		t.Fatal("phase not bounded")
	}
	trace.Revision++
	if task, phase := researchRemaining(&trace); task != l.UserTaskMaxTokens-p.Charge || phase != l.ResearchPhaseMaxTokens {
		t.Fatal("revision replenished task budget")
	}
	p.Charge = l.UserTaskMaxTokens
	if !p.exhausted(&trace) || p.Status != "RESEARCH_TASK_BUDGET_EXHAUSTED" {
		t.Fatal("task not bounded")
	}
	c := controlPlane{redeemKey: []byte("test-only")}
	phase := c.researchPhase(&trace, trace.Web[0], "[]")
	for _, field := range []string{"device", "task", "tenant", "revision", "endpoint"} {
		clone := trace
		switch field {
		case "device":
			clone.DeviceID += "x"
		case "tenant":
			clone.TenantID += "x"
		case "task":
			clone.TaskID += "x"
		case "revision":
			clone.Revision++
		case "endpoint":
			clone.webConfig.endpoint = "changed"
		}
		if phase == c.researchPhase(&clone, trace.Web[0], "[]") {
			t.Error("research binding omitted", field)
		}
	}
}
