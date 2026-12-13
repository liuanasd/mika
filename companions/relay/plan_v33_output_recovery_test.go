package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strings"
	"testing"
	"time"
)

type v33ReplyTransport func(*http.Request) (*http.Response, error)

func (f v33ReplyTransport) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

// No live upstream or device. Exercise the physical wire adapter, parser,
// recovery projection, real capability rules and recorded usage together.
func TestV33L3UnissuedDecisionRecovery(t *testing.T) {
	const conf = `{"version":1,"primary":{"model":"main","context_tokens":16384,"output_tokens":1024,"empty_retry_output_tokens":2048,"empty_retry_reasoning_effort":"none","format":"text","output_field":"max_tokens","reasoning":false,"vision":false},"backup":{"model":"fallback","context_tokens":16384,"output_tokens":1024,"empty_retry_output_tokens":2048,"format":"text","output_field":"max_tokens","reasoning":false,"vision":false}}`
	routes, valid := parsePlanV2Gateway([]byte(conf))
	if !valid {
		t.Fatal("fixture profiles")
	}
	in := planV2Input{Goal: "read the public label", Package: "org.example.demo", Step: 4,
		Capabilities: []string{"tap", "observe", "fail"}, Controls: []planV2Node{{Ref: "e1", Text: "Label", Role: "OcrText", Clickable: true, Scrollable: true, Bounds: []int{10, 10, 200, 200}}}}
	in.Level = "L3"
	if code := in.validateObservation(); code != "" {
		t.Fatal(code)
	}
	db, err := sql.Open("sqlite", ":memory:")
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	calls := 0
	fenceCalls := 0
	spec := modelRequest{Model: "main", recoveryModel: "fallback", routes: routes, planV2: true, planStep: 4,
		knowledge: &stepKnowledgeFence{db: db, current: func(context.Context, *sql.Tx) bool { fenceCalls++; return true }}}
	run := &planV2Run{}
	if err := planV2BuildContext(&spec, &in, run); err != nil {
		t.Fatal(err)
	}
	responses := []string{
		`{"choices":[{"finish_reason":"stop","message":{"content":"{\"thought_summary\":\"response-marker\"}"}}],"usage":{"completion_tokens":873,"completion_tokens_details":{"reasoning_tokens":840}}}`,
		`{"choices":[{"finish_reason":"stop","message":{"content":"bad-format-marker"}}],"usage":{"completion_tokens":279,"completion_tokens_details":{"reasoning_tokens":247}}}`,
		`{"choices":[{"finish_reason":"stop","message":{"content":"{\"action_type\":\"tap\",\"target_ref\":\"e1\"}"}}]}`,
	}
	caps := []int{1024, 1536, 2048}
	up := &stepUpstream{url: localModelEndpoint, client: &http.Client{Transport: v33ReplyTransport(func(r *http.Request) (*http.Response, error) {
		n := calls
		calls++
		if n >= len(responses) {
			t.Fatal("extra inference")
		}
		var body struct {
			Model    string         `json:"model"`
			Cap      int            `json:"max_tokens"`
			Effort   *string        `json:"reasoning_effort"`
			Messages []modelMessage `json:"messages"`
		}
		raw, err := io.ReadAll(r.Body)
		if err != nil || json.Unmarshal(raw, &body) != nil {
			t.Fatal("wire body")
		}
		if body.Cap != caps[n] || body.Model != []string{"main", "main", "fallback"}[n] || ((n == 1) != (body.Effort != nil)) || body.Effort != nil && *body.Effort != "none" {
			t.Fatalf("call %d: cap=%d model=%s unexpected route/effort", n, body.Cap, body.Model)
		}
		if strings.Contains(string(raw), "response-marker") || strings.Contains(string(raw), "bad-format-marker") || strings.Contains(string(raw), "image_url") {
			t.Fatal("prior model text or an image entered L3 retry")
		}
		var bodyText string
		var view planV2ContextData
		if len(body.Messages) != 2 || json.Unmarshal(body.Messages[1].Content, &bodyText) != nil || json.Unmarshal([]byte(bodyText), &view) != nil ||
			len(view.Controls) != 1 || view.Controls[0].Ref != "e1" || len(view.Controls[0].Bounds) != 4 || len(view.ValidRefs["tap"]) != 1 || view.Goal != in.Goal || view.Step != 4 {
			t.Fatal("frame evidence lost")
		}
		return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(responses[n]))}, nil
	})}}
	meter := &planV2Metrics{}
	ctx := context.WithValue(context.Background(), planV2MeterKey{}, meter)
	for i := range responses {
		r, err := up.chatPhoneStep(ctx, spec, time.Now().Add(planV2InferenceBudget))
		if err != nil {
			t.Fatal(err)
		}
		a, err := decodePlanV2Reply(r)
		if i == 2 {
			if err != nil || a.Type != "tap" || (&controlPlane{}).checkPlanV2Action(&in, run, a) != "" {
				t.Fatal("valid action failed")
			}
		} else {
			if !errors.Is(err, errPlanReply) || (i == 0) != errors.Is(err, errNoPlanDecision) || a.Type != "" {
				t.Fatalf("unusable case %d classified incorrectly", i)
			}
			spec = spec.planV2EmptyRetry(run, r, err, i == 1)
			if spec.compact == 0 {
				t.Fatal("unusable visible decision not compacted")
			}
		}
		if run.Pending.Action != "" || run.Pending.IssuedAt != 0 || run.Pending.Checked || len(run.Trace.Steps) != 0 || run.Trace.Confirmed {
			t.Fatal("recovery issued or verified an action")
		}
	}
	if fenceCalls != 3 || calls != 3 || len(meter.Calls) != 3 || meter.Calls[1].Reasoning == nil || *meter.Calls[1].Reasoning != 247 || meter.Calls[2].Reasoning != nil {
		t.Fatal("lost attempt or inferred missing usage")
	}
}

func TestV33RecoveryEvidenceAndCaps(t *testing.T) {
	for _, tc := range []struct {
		n, r, cap int
		want      bool
	}{
		{279, 247, 1024, true}, {873, 840, 1024, true}, {1024, 1024, 1024, true}, {279, 1, 1024, false},
		{80, 79, 1024, false}, {1024, 1100, 1024, false}, {1200, 1200, 1024, false}, {279, -1, 1024, false},
	} {
		res := modelResponse{planReasoning: &tc.r}
		res.Usage.Completion = tc.n
		if reasoningCrowded(res, tc.cap) != tc.want {
			t.Fatalf("incorrect usage: %+v", tc)
		}
	}
	unknown := modelResponse{}
	unknown.Usage.Completion = 512
	if reasoningCrowded(unknown, 1024) {
		t.Fatal("inferred reasoning from missing usage")
	}
	for _, raw := range []string{`{}`, `null`, `{"action_type":""}`, `{"thought_summary":[]}`} {
		if !emptyDecisionObject(raw) {
			t.Fatal("empty shape", raw)
		}
	}
	for _, raw := range []string{`{"action_type":"finish"}`, `{"action_type":null,"action_type":null}`, `{"action_type":"","extra":1}`, `broken`, `{}{}`} {
		if emptyDecisionObject(raw) {
			t.Fatal("accepted malformed as empty")
		}
	}
	p := planV2Capabilities{name: "unknown", window: 16384, output: 1024}
	if p.outputFor(2) != 1024 || (modelRequest{emptyRetry: true}).planV2Effort(p) != "" {
		t.Fatal("unknown route got new capabilities")
	}
	p.emptyRetryOutput = 2048
	s := modelRequest{MaxTokens: 4096, outputTier: 2, Messages: []modelMessage{stringMessage("system", "plan"), stringMessage("user", "state")}}
	p.window = planV2InputTokens(s.Messages) + 220
	if s.planV2OutputLimit(p) != 220 {
		t.Fatal("exceeded remaining context")
	}
}
