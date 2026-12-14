package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"
)

// Local synthetic observations and model replies only. All user requests
// traverse enrollment, authentication, preflight, checkpoint and feedback
// via the production gateway. No injected trainer runs or direct score writes.
func TestC10BurstRegressionHTTP(t *testing.T) {
	for _, mode := range []string{"same", "structure", "content", "missing", "capability", "evidence", "retry", "scope", "signer", "version", "replay"} {
		t.Run(mode, func(t *testing.T) {
			t.Setenv("MIKA_PLAN_V2_MAX_STEPS", "2048")
			f := newCancelWireFixture(t)
			c := f.g.control
			// Keep the production deadline independent of test-host scheduling.
			// The same selector and real live checks still run on every step.
			// TestC10LiveSelectorRetainsIndependentDeadline exercises the unmodified limit.
			if c.trainerSelectorBudget != 100*time.Millisecond {
				t.Fatal("unexpected production selection deadline")
			}
			c.trainerSelectorBudget = 2 * time.Second
			db := c.store.db
			now := c.now()
			c.now = func() time.Time { return now }
			must := func(err error) {
				t.Helper()
				if err != nil {
					t.Fatal(err)
				}
			}
			old := knowledgeHeadPath
			t.Cleanup(func() { knowledgeHeadPath = old })
			dir := t.TempDir()
			must(os.Chmod(dir, 0700))
			knowledgeHeadPath = filepath.Join(dir, "knowledge.head")
			var gen int64
			var marker string
			must(db.QueryRow("SELECT generation,marker FROM control_knowledge_head").Scan(&gen, &marker))
			must(os.WriteFile(knowledgeHeadPath, []byte(knowledgeHeadLine(gen, marker)), 0600))
			mutate := func(kind, raw string, want int) {
				t.Helper()
				if _, status := c.trainerMutation(context.Background(), kind, []byte(raw)); status != want {
					t.Fatalf("trainer %s: %d", kind, status)
				}
			}
			mutate("knowledge", `{"asset_id":"navigation","version":1,"status":"pending_review","package_name":"org.example.reader","rom_family":"OriginOS","android_api":36,"app_version":"123","scope":"third_party","intent":"search","hint":"row_title"}`, 201)
			mutate("evaluations", `{"asset_id":"navigation","version":1,"operation":"approve"}`, 200)
			post := func(path string, body any, want int) []byte {
				t.Helper()
				raw, err := json.Marshal(body)
				must(err)
				r := httptest.NewRequest(http.MethodPost, f.g.base+"/api/v1/"+path, bytes.NewReader(raw))
				r.Header.Set("Content-Type", "application/json")
				r.Header.Set("X-Mika-Version-Code", "89")
				r.Header.Set("Authorization", "Bearer "+f.token)
				r.Header.Set("X-Mika-Device-Fingerprint", f.fp)
				r.Header.Set("X-Mika-Plan", "v2")
				r.Header.Set(experienceModeHeader, "v1-on")
				w := httptest.NewRecorder()
				f.g.ServeHTTP(w, r)
				if w.Code != want {
					t.Fatalf("%s HTTP %d %s", path, w.Code, w.Body.String())
				}
				return w.Body.Bytes()
			}
			const pkg = "org.example.reader"
			for n := 1; n <= 6; n++ {
				failing := n == 6
				now = now.Add(2 * time.Second) // Separate the four-step tasks into distinct rate windows.
				if failing {
					for _, delta := range []int{-20, -5} {
						mutate("evaluations", fmt.Sprintf(`{"asset_id":"navigation","version":1,"operation":"adjust","delta":%d}`, delta), 200)
					}
				}
				sys := false
				in := planV2Input{TaskID: fmt.Sprintf("task_%032x", n), Step: 1, GoalRevision: 1, Goal: "search", ROMFamily: "OriginOS", AndroidAPI: 36,
					Package: "com.wangzan101.mika.dev", Version: "89", Capabilities: []string{"open_app", "tap", "finish", "fail"},
					Apps:  []planV2App{{Package: pkg, Label: "Reader", Version: "123", Signer: digest("fixture-app"), System: &sys}},
					Burst: &burstObservation{ExactText: true}}
				frame := func() string { return fmt.Sprintf("%032x", n*10+in.Step) }
				step := func(a planV2Action) planV2Output {
					t.Helper()
					var calls atomic.Int32
					// Isolate provider pacing between deterministic local replies.
					c.upstream = newStepUpstream("offline-c10")
					retry := failing && in.Step == 3 && mode == "retry"
					c.upstream.client.Transport = v33ReplyTransport(func(req *http.Request) (*http.Response, error) {
						if req.URL.String() != localModelEndpoint {
							return nil, fmt.Errorf("unexpected destination")
						}
						if calls.Add(1) == 1 && retry {
							return &http.Response{StatusCode: 503, Header: make(http.Header), Body: io.NopCloser(bytes.NewReader([]byte("{}")))}, nil
						}
						act, _ := json.Marshal(a)
						body, _ := json.Marshal(map[string]any{"choices": []any{map[string]any{"message": map[string]any{"content": string(act)}, "finish_reason": "stop"}}})
						return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(bytes.NewReader(body))}, nil
					})
					if in.Burst != nil {
						// V2Burst.page preserves structure and order, but not labels.
						value := in.Package + ":" + in.Version
						for _, node := range in.Controls {
							value += "|" + node.Role + ":" + node.Resource
						}
						in.Burst.Page = digest(value)
					}
					in.FrameID = frame()
					raw := post("agent/step", &in, 200)
					var out planV2Output
					must(json.Unmarshal(raw, &out))
					if out.Type != a.Type || out.TaskID != in.TaskID || out.Step != in.Step || out.FrameID != in.FrameID || !planV2ActionID.MatchString(out.ActionID) || !planV2CP.MatchString(out.CheckpointID) {
						t.Fatalf("task %d step %d want %s got %s", n, in.Step, a.Type, raw)
					}
					burst := failing && in.Step <= 2
					wantCalls := int32(1)
					if burst && in.Step == 2 {
						wantCalls = 0
					} else if retry {
						wantCalls = 2
					}
					if burst != (out.Burst != nil) || burst && out.Burst.Position != in.Step || calls.Load() != wantCalls {
						t.Fatalf("task %d step %d burst=%t calls=%d", n, in.Step, out.Burst != nil, calls.Load())
					}
					if in.Step <= 2 {
						post("tasks/state", map[string]string{"state": "STATUS", "task_id": in.TaskID, "action_id": out.ActionID}, 200)
					}
					in.Step++
					in.CheckpointID = out.CheckpointID
					in.Receipt = &planV2Receipt{ActionID: out.ActionID, Result: "APPLIED"}
					return out
				}
				launch := step(planV2Action{Type: "open_app", Package: pkg})
				in.Package, in.Version = pkg, "123"
				in.Controls = []planV2Node{
					{Ref: "e1", Text: "Reader list", Role: "TextView", Resource: pkg + ":id/title", Clickable: true, Surface: "row_action"},
					{Ref: "e2", Text: "Books", Role: "TextView", Resource: pkg + ":id/heading"},
				}
				in.Burst = &burstObservation{ExactText: true, NavigationText: []string{"e1"}}
				if failing {
					in.Burst.Ticket = launch.Burst.Ticket
				}
				step(planV2Action{Type: "tap", Ref: "e1"})
				want := stateVerified
				if !failing {
					in.Controls = []planV2Node{{Ref: "e1", Text: "Reader details", Role: "TextView", Resource: pkg + ":id/detail"}}
					in.Burst = &burstObservation{ExactText: true}
					step(planV2Action{Type: "finish", Ref: "e1", Text: "Reader details"})
					in.Receipt.Result = "VERIFIED"
				} else {
					in.Burst = &burstObservation{ExactText: true, Page: in.Burst.Page}
					reason := "NO_SAFE_PATH"
					in.Receipt.Result, in.Receipt.Reason = "NO_CHANGE", "NO_EFFECT"
					switch mode {
					case "missing":
						in.Burst = nil
					case "capability":
						reason = "MISSING_CAPABILITY"
					case "evidence":
						reason = "EVIDENCE_MISSING"
					case "structure":
						// Same normalized control set, different native page.
						in.Controls[0], in.Controls[1] = in.Controls[1], in.Controls[0]
						in.Controls[0].Ref, in.Controls[1].Ref = "e1", "e2"
					case "scope", "signer", "version", "replay":
						wantCode := "PLAN_CHANGED_OR_EXPIRED"
						// Step 2's frame ID remains in the request until step() refreshes it.
						if mode != "replay" {
							in.FrameID = frame()
						}
						switch mode {
						case "scope":
							sys = true
						case "signer":
							in.Apps[0].Signer = digest("another-app")
						case "version":
							in.Apps[0].Version, in.Version = "124", "124"
						case "replay":
							wantCode = "FRAME_REPLAYED"
						}
						raw := post("agent/step", &in, 409)
						var rejection struct{ Error struct{ Code string } }
						must(json.Unmarshal(raw, &rejection))
						var intact bool
						must(db.QueryRow(`SELECT status='active' AND confidence=60
 AND NOT EXISTS(SELECT 1 FROM control_trainer_runs WHERE task_id=?)
 FROM control_trainer_assets WHERE asset_id='navigation' AND version=1`, in.TaskID).Scan(&intact))
						if rejection.Error.Code != wantCode || !intact {
							t.Fatalf("expected neutral %s rejection, got %s intact=%t", wantCode, raw, intact)
						}
						t.Logf("native=%s rejected=%s intact=%t", mode, wantCode, intact)
						return
					case "content":
						in.Controls[0].Text = "Changed list"
					}
					step(planV2Action{Type: "fail", Reason: reason})
					in.Receipt.Result, in.Receipt.Reason = "FAILED", "NO_PATH"
					in.Controls, in.Apps, in.Capabilities = nil, nil, nil
					in.Goal, in.Package, in.Version = "", "", ""
					want = stateFailed
				}
				in.Burst = nil
				in.FrameID = frame()
				var out struct{ State string }
				raw := post("agent/step", &in, 200)
				must(json.Unmarshal(raw, &out))
				if out.State != want {
					t.Fatalf("task %d want %s got %s", n, want, raw)
				}
				var trace planV2Trace
				var encoded, status string
				var score, regressions, hits int
				must(db.QueryRow("SELECT trace_json FROM control_plan_v2 WHERE task_id=?", in.TaskID).Scan(&encoded))
				must(json.Unmarshal([]byte(encoded), &trace))
				must(db.QueryRow(`SELECT status,confidence, (SELECT count(*) FROM control_trainer_runs WHERE regression=1), (SELECT count(*) FROM control_trainer_runs WHERE hit=1 AND outcome='VERIFIED_DONE') FROM control_trainer_assets WHERE asset_id='navigation' AND version=1`).Scan(&status, &score, &regressions, &hits))
				if !failing {
					if hits != n || score != 60+n*5 {
						t.Fatalf("task %d status=%s score=%d hits=%d steps=%d admission=%s context=%v candidates=%d exp=%v/%v", n, status, score, hits, len(trace.Steps), trace.BurstAdmission, trace.TrainerContext, len(trace.TrainerHits), trace.ExperienceV1, trace.ExperienceOn)
					}
					continue
				}
				t.Logf("native=%s unchanged=%v pages=%d admission=%s hits=%d regressions=%d status=%s score=%d", mode, trace.Unchanged, len(trace.PageHistory), trace.BurstAdmission, hits, regressions, status, score)
				if !trace.BurstBroken || trace.BurstExecuted || len(trace.Steps) != 3 || hits != 5 {
					t.Fatal("missing real failed burst")
				}
				if (mode == "structure" && !trace.Unchanged) || (mode == "content" && trace.Unchanged) {
					t.Fatal("invalid independent-frame control")
				}
				if mode == "same" {
					if regressions != 1 || score != 35 || status != "degraded" {
						t.Fatal("unchanged navigation did not roll back")
					}
				} else if regressions != 0 || score != 60 || status != "active" {
					t.Fatal("contradictory frame penalized the asset")
				}
			}
		})
	}
}
