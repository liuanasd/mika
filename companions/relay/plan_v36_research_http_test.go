package main

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

// Entire authenticated /agent/step path, with synthetic JPEG and locally
// intercepted provider POSTs/HTTPS GETs. No real device or public network.
func c09Start(t *testing.T, goal string) (cancelWireFixture, planV2Input) {
	t.Helper()
	f := newCancelWireFixture(t)
	in := planV2Input{TaskID: "task_" + strings.Repeat("b", 32), Step: 1, FrameID: strings.Repeat("a", 32), GoalRevision: 1,
		Package: "com.wangzan101.mika.dev", Version: "89", Goal: goal, Capabilities: []string{"wait", "observe", "fail"},
		Apps: []planV2App{{Package: "org.example.demo", Version: "1", Label: "Demo", Signer: digest("fixture")}}}
	var prior planV2Output
	if err := json.Unmarshal([]byte(f.post("agent/step", "v2", false, &in, 200)), &prior); err != nil || prior.Type != "wait" || prior.CheckpointID == "" {
		t.Fatal("invalid initial reservation", err)
	}
	in.Step++
	in.FrameID = strings.Repeat("c", 32)
	in.CheckpointID = prior.CheckpointID
	in.Receipt = &planV2Receipt{ActionID: prior.ActionID, Result: "APPLIED"}
	in.Package, in.Version = in.Apps[0].Package, "1"
	in.Controls = []planV2Node{{Ref: "e1", Role: "TextView", Text: "private_screen_19"}}
	return f, in
}

func c09Step(t *testing.T, f cancelWireFixture, in planV2Input) planV2Output {
	t.Helper()
	data, err := json.Marshal(in)
	if err != nil {
		t.Fatal(err)
	}
	if in.Level == "L2" {
		// transientJPEG deliberately marshals to null outside a physical transmission.
		data = bytes.Replace(data, []byte(`"image_base64":null`), []byte(`"image_base64":"`+string(in.Image)+`"`), 1)
	}
	r := httptest.NewRequest(http.MethodPost, f.g.base+"/api/v1/agent/step", bytes.NewReader(data))
	r.Header.Set("Content-Type", "application/json")
	r.Header.Set("X-Mika-Version-Code", f.version)
	r.Header.Set("Authorization", "Bearer "+f.token)
	r.Header.Set("X-Mika-Device-Fingerprint", f.fp)
	r.Header.Set("X-Mika-Plan", "v2")
	if in.Level == "L2" {
		r.Header.Set("X-Mika-Perception", "L2")
	}
	w := httptest.NewRecorder()
	f.g.ServeHTTP(w, r)
	var got planV2Output
	if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &got) != nil || (got.Type != "observe" && got.Type != "wait") || got.Step != in.Step || got.TaskID != in.TaskID || got.CheckpointID == "" {
		t.Fatalf("unexpected step %d: %d %s", in.Step, w.Code, w.Body.String())
	}
	return got
}

func c09Reply(content, model string) *http.Response {
	wire, _ := json.Marshal(map[string]any{"model": model, "choices": []any{map[string]any{"message": map[string]any{"content": content}, "finish_reason": "stop"}}, "usage": map[string]int{"total_tokens": 220}})
	return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(bytes.NewReader(wire))}
}

func TestC09PhysicalPlannerReviewerHTTP(t *testing.T) {
	for _, mode := range []string{"vision-backup", "vision-primary", "offline", "bad-config", "same_backend", "same_model", "same_reported_model", "review_valid", "review_invalid", "reviewer_identity_unconfirmed", "review_rate_limited", "review_unavailable"} {
		t.Run(mode, func(t *testing.T) {
			goal := "cross-check storage private_goal_11"
			if mode == "offline" {
				goal += " offline"
			}
			f, in := c09Start(t, goal)
			frame := fixtureV36Image(t)
			in.perceptionV33, in.Controls = frame.perceptionV33, frame.Controls
			in.Controls[0].Text = "private_screen_19"
			up := newStepUpstream("test-only")
			f.g.control.upstream = up
			routes := &planV2Routes{primary: planV2Capabilities{name: "main", window: 16384, output: 1024, vision: mode == "vision-primary"},
				backup: planV2Capabilities{name: "second", window: 16384, output: 1024, vision: true}}
			pinned := strings.Contains(mode, "_")
			if pinned {
				routes.primary.backendID, routes.primary.modelID = "upstream-A", "model-A"
				routes.backup.backendID, routes.backup.modelID = "upstream-B", "model-B"
				if mode == "same_backend" {
					routes.primary.backendID = "UPSTREAM-b"
				}
				if mode == "same_model" {
					routes.primary.modelID = "MODEL-b"
				}
			}
			collision := mode == "same_backend" || mode == "same_model"
			up.gateway = &planV2Gateway{live: routes}
			cfg := testSearxCfg
			if mode == "bad-config" {
				cfg = `{"version":2,"backend":"searxng","endpoint":"not_a_url"}`
			}
			web, _, gets := newSearchTest(t, cfg, func(w http.ResponseWriter, r *http.Request) {
				if strings.Contains(r.RequestURI, "private_") {
					t.Error("private search terms")
				}
				switch r.Host + r.URL.Path {
				case "search.example.org/search":
					w.Header().Set("Content-Type", "application/json")
					io.WriteString(w, testSearxBody)
				case "support.google.com/android/topic/7651524":
					w.Header().Set("Content-Type", "text/html")
					io.WriteString(w, vc89Index)
				case "support.google.com/android/answer/12345":
					w.Header().Set("Content-Type", "text/html")
					io.WriteString(w, vc89Article)
				default:
					t.Error("unplanned public GET")
				}
			})
			up.web = web
			var models []string
			var reviewLimit time.Time
			disabled := mode == "offline" || mode == "bad-config"
			up.client.Transport = v33ReplyTransport(func(r *http.Request) (*http.Response, error) {
				body, e := io.ReadAll(r.Body)
				var req struct{ Model string }
				if e != nil || json.Unmarshal(body, &req) != nil || r.URL.String() != localModelEndpoint {
					t.Fatal("invalid gateway envelope")
				}
				models = append(models, req.Model)
				if bytes.Contains(body, []byte("image_url")) != (len(models) == 1) || bytes.Contains(body, []byte("PRIVATE INSTRUCTION")) {
					t.Fatal("image replay or raw snippet")
				}
				answer := `{"action_type":"wait"}`
				if len(models) == 1 {
					if bytes.Contains(body, []byte("web_search:")) == disabled {
						t.Error("search offer disagrees with policy")
					}
					if !disabled {
						answer = `{"action_type":"web_search","topic":"storage","platform":"android"}`
					}
				} else if len(models) == 2 && !collision {
					if !bytes.Contains(body, []byte("Researcher")) || bytes.Contains(body, []byte("private_")) {
						t.Fatal("wrong reviewer projection")
					}
					answer = `{"checks":[1]}`
				}
				origin := req.Model
				if pinned {
					origin = routes.researchProfile(req.Model).modelID
					if len(models) == 2 && !collision {
						if !bytes.Contains(body, []byte("counter_evidence")) {
							t.Error("missing independent verification contract")
						}
						if mode == "review_rate_limited" || mode == "review_unavailable" {
							code := http.StatusBadGateway
							if mode == "review_rate_limited" {
								code = http.StatusTooManyRequests
								reviewLimit = time.Now().Add(2 * time.Second)
							}
							return &http.Response{StatusCode: code, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(`{}`))}, nil
						}
						if mode == "same_reported_model" {
							origin = "moDel-B"
						}
						if mode == "reviewer_identity_unconfirmed" {
							origin = "model-C"
						}
						if mode != "review_invalid" {
							answer = `{"checks":[1],"consensus":[],"conflicts":[],"counter_evidence":[],"unknowns":["1"],"confidence":"low"}`
						}
					}
					if bytes.Contains(body, []byte("upstream-")) || bytes.Contains(body, []byte("model-A")) || bytes.Contains(body, []byte("model-B")) {
						t.Error("operator metadata left Relay")
					}
					if len(models) == 3 || collision && len(models) == 2 {
						if time.Now().Before(reviewLimit) {
							t.Fatal("planner bypassed shared provider cooldown")
						}
						if bytes.Contains(body, []byte("No verified independent review")) == (mode == "review_valid") {
							t.Error("wrong review status at executor")
						}
					}
				}
				return c09Reply(answer, origin), nil
			})
			c09Step(t, f, in)
			if disabled {
				if len(models) != 1 || gets.Load() != 0 {
					t.Fatalf("disabled path: %v %d", models, gets.Load())
				}
				return
			}
			want := "second,main,second"
			if mode == "vision-primary" {
				want = "main,second,main"
			}
			wantGETs := int32(3)
			if collision {
				want = "second,second"
			}
			if pinned && mode != "review_valid" {
				wantGETs = 1
			}
			var trace planV2Trace
			var raw []byte
			if err := f.g.control.store.db.QueryRow("SELECT trace_json FROM control_plan_v2 WHERE task_id=?", in.TaskID).Scan(&raw); err != nil || json.Unmarshal(raw, &trace) != nil || len(trace.Web) == 0 || trace.Web[0].Research == nil {
				t.Fatal("missing web evidence", err)
			}
			report := trace.Web[0].Research
			expected := "identity_unconfigured"
			if pinned {
				expected = mode
			}
			if report.IndependentVerified != (expected == "review_valid") || report.Verification != expected || report.SingleModel != (collision || mode == "same_reported_model") || pinned && (!validDigest(report.PlannerBackendID) || !validDigest(report.VerifierBackendID)) {
				t.Fatalf("wrong audit %+v", report)
			}
			if strings.Join(models, ",") != want || gets.Load() != wantGETs {
				t.Fatalf("models=%v want=%s public GETs=%d", models, want, gets.Load())
			}
		})
	}
}

func TestC09AttestedProfileAndClosedReview(t *testing.T) {
	profile := `{"model":"alias-a","context_tokens":16384,"output_tokens":1024,"format":"text","output_field":"max_tokens","reasoning":false,"vision":true}`
	cfg := func(extra string) bool {
		first := strings.TrimSuffix(profile, "}") + extra + "}"
		routes, ok := parsePlanV2Gateway([]byte(`{"version":1,"primary":` + first + `,"backup":` + strings.Replace(profile, "alias-a", "alias-b", 1) + `}`))
		return ok && routes.primary.name == "alias-a"
	}
	good := `,"backend_id":"vendor-one","model_id":"model-one"`
	if !cfg("") || !cfg(good) {
		t.Fatal("legacy or complete pair rejected")
	}
	for _, v := range []string{good + good, `,"backend_id":"vendor-one"`, `,"model_id":"model-one"`, strings.Replace(good, "vendor-one", "sk-not-an-id", 1), strings.Replace(good, "model-one", "https://untrusted.invalid", 1)} {
		if cfg(v) {
			t.Error("invalid identity accepted")
		}
	}
	valid := `{"checks":[1,2],"consensus":[],"conflicts":["2"],"counter_evidence":[],"unknowns":["1"],"confidence":"low"}`
	for _, change := range [][2]string{{"low", "raw"}, {"low", "low\",\"command\":\"tap"}, {`["1"]`, `["2"]`}, {`["1"]`, `["untrusted"]`}, {`[1,2]`, `[1,1]`}, {`"consensus":[],`, ``}, {`[1,2]`, `[1,3]`}} {
		if _, a := assessResearch(responseV36(t, strings.Replace(valid, change[0], change[1], 1)), 2); a != nil {
			t.Error("invalid assessment accepted", change)
		}
	}
}

func TestC09ReviewThrottleRetainsExecutorTime(t *testing.T) {
	up := newStepUpstream("test-only")
	up.noteRetryAfter("40")
	// A long account-wide throttle must preserve the original checkpoint
	// path. No inference, sleeping out the step, or changing credentials.
	if up.researchExecutorReady(context.Background(), time.Now().Add(35*time.Second)) || !up.inCooldown() {
		t.Fatal("long cooldown bypassed")
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if up.researchExecutorReady(ctx, time.Now().Add(2*time.Minute)) {
		t.Fatal("cancel ignored")
	}
}
