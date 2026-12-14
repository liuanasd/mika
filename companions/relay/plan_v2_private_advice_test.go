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

// Inspect the actual messages used by the gateway, not just the storage model.
func TestPlanV2ExternalProjectionKeepsPrivateAdviceInsideRelay(t *testing.T) {
	const advice = "Inspect the matching row title before opening its details."
	const seed = "Use an observable confirmation for a changed setting."
	input := &planV2Input{Goal: "Read the settings label", Step: 1, Package: "org.example.reader"}
	type testCase struct {
		name      string
		trace     planV2Trace
		hint      string
		release   string
		want      string
		keptLocal bool
	}
	for _, tc := range []testCase{
		{name: "trainer", trace: planV2Trace{ExperienceOn: true, LearningAllowed: true, StepLimit: 2048}, hint: advice, keptLocal: true},
		{name: "legacy local experience", trace: planV2Trace{ReuseAllowed: true, StepLimit: 2048}, hint: advice, keptLocal: true},
		{name: "unreleased", trace: planV2Trace{ExternalSeedEligible: true, StepLimit: 2048}, hint: seed, keptLocal: true},
		{name: "public seed", trace: planV2Trace{ExternalSeedEligible: true, StepLimit: 2048}, hint: seed, release: "operator-release", want: seed},
		{name: "mixed provenance never external", trace: planV2Trace{ExternalSeedEligible: true, ReuseAllowed: true, StepLimit: 2048}, hint: advice, release: "operator-release"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			run := &planV2Run{Trace: tc.trace, Hint: tc.hint}
			run.Pending.ExternalSeedRelease = tc.release
			spec := modelRequest{Model: "main", routes: &planV2Routes{
				primary: planV2Capabilities{name: "main", window: 8192, output: 1024},
			}}
			if err := planV2BuildContext(&spec, input, run); err != nil {
				t.Fatal(err)
			}
			if len(spec.Messages) != 2 {
				t.Fatalf("unexpected messages: %d", len(spec.Messages))
			}
			var body string
			if err := json.Unmarshal(spec.Messages[1].Content, &body); err != nil {
				t.Fatal(err)
			}
			var projection planV2ContextData
			if err := json.Unmarshal([]byte(body), &projection); err != nil {
				t.Fatal(err)
			}
			if projection.Advice != tc.want || (tc.want == "" && strings.Contains(body, tc.hint)) {
				t.Fatal("a non-public hint was projected, or an explicitly released public seed was lost")
			}
			if tc.keptLocal && run.Hint != tc.hint {
				t.Fatal("private route or receipt fencing lost its local input")
			}
		})
	}
}

// Active private knowledge and a canary strategy are both selected from real
// isolated SQLite. Inspect the actual outgoing HTTP bytes on the gateway
// transport; no production database, user task, credential or provider is used.
func TestPlanV2GatewayWireOmitsRecalledPrivateTraining(t *testing.T) {
	const privateCard = "private_fixture_card_31"
	const privateTrial = "private_fixture_trial_64"
	const liveLabel = "Public live observation 17"
	f := newPortableFixture(t)
	f.card(privateCard, "knowledge", "third_party", "OriginOS", 36, "123", 1, "active")
	f.card(privateTrial, "strategies", "third_party", "OriginOS", 36, "123", 1, "canary")
	for _, purpose := range []string{"private_reuse", "distill"} {
		f.grant("local", purpose, "123")
	}
	in, run, selected := f.recall("OriginOS", 36, "123", false)
	if selected == "" || len(run.Trace.TrainerHits) != 2 {
		t.Fatal("expected positive selection from real SQLite before checking privacy")
	}
	run.Hint = selected
	in.Step, in.Package = 1, "org.example.reader"
	in.Controls = []planV2Node{{Ref: "e1", Role: "TextView", Text: liveLabel}}
	spec := modelRequest{planV2: true, planStep: 1, Model: "main", recoveryModel: "backup", routes: &planV2Routes{
		primary: planV2Capabilities{name: "main", window: 8192, output: 1024},
		backup:  planV2Capabilities{name: "backup", window: 8192, output: 1024},
	}}
	if err := planV2BuildContext(&spec, &in, &run); err != nil {
		t.Fatal(err)
	}
	if run.Hint != selected {
		t.Fatal("the private hint must stay available to Relay fencing")
	}
	spec.knowledge = &stepKnowledgeFence{db: f.c.store.db, current: func(ctx context.Context, tx *sql.Tx) bool {
		return f.c.trainerLiveHint(ctx, tx, &run.Trace) == selected
	}}
	up := newStepUpstream("dummy-local-test-key")
	calls := 0
	up.client.Transport = v33ReplyTransport(func(req *http.Request) (*http.Response, error) {
		calls++
		raw, err := io.ReadAll(req.Body)
		if err != nil || req.URL.String() != localModelEndpoint || req.Method != http.MethodPost {
			t.Fatalf("missing genuine outgoing model transport path: %v", err)
		}
		var wire struct {
			Model    string         `json:"model"`
			Messages []modelMessage `json:"messages"`
		}
		if err := json.Unmarshal(raw, &wire); err != nil || len(wire.Messages) != 2 || calls > 2 ||
			wire.Model != []string{"main", "backup"}[calls-1] {
			t.Fatalf("invalid wire or no compact alternate: calls=%d model=%s", calls, wire.Model)
		}
		header, err := json.Marshal(req.Header)
		if err != nil {
			t.Fatal(err)
		}
		decoded := req.URL.String() + "\n" + string(header)
		var liveDecoded string
		for _, message := range wire.Messages {
			// Decode both the provider JSON and the nested message payload.
			var value string
			if err := json.Unmarshal(message.Content, &value); err != nil {
				t.Fatal(err)
			}
			decoded += "\n" + value
			if message.Role == "user" {
				var inner any
				if err := json.Unmarshal([]byte(value), &inner); err != nil {
					t.Fatal(err)
				}
				data, err := json.Marshal(inner)
				if err != nil {
					t.Fatal(err)
				}
				liveDecoded = string(data)
			}
		}
		decoded += "\n" + liveDecoded
		if !strings.Contains(liveDecoded, liveLabel) {
			t.Fatal("test must actually serialize a current observed device field")
		}
		for _, restricted := range []string{trainerHints["search_entry"], trainerHints["verify_detail"],
			privateCard, privateTrial, "optional_advice", "TrainerHits", "BurstSample"} {
			if restricted == "" || strings.Contains(decoded, restricted) {
				t.Fatalf("private field escaped to the model gateway (%q)", restricted)
			}
		}
		return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(
			`{"choices":[{"message":{"content":"{\"action_type\":\"observe\"}"},"finish_reason":"stop"}]}`))}, nil
	})
	if _, err := up.planV2Chat(context.Background(), spec, time.Now().Add(3*time.Second)); err != nil || calls != 1 {
		t.Fatalf("gateway did not run exactly one actual serialization path: requests=%d err=%v", calls, err)
	}
	compact := spec.planV2Compact(&run, false, true)
	if _, err := up.planV2Chat(context.Background(), compact, time.Now().Add(3*time.Second)); err != nil || calls != 2 {
		t.Fatalf("compact alternate did not traverse the genuine provider request path: requests=%d err=%v", calls, err)
	}
	f.exec("DELETE FROM control_plan_learning_live WHERE task_id='local' AND purpose='private_reuse'")
	if _, err := up.planV2Chat(context.Background(), compact, time.Now().Add(3*time.Second)); !errors.Is(err, errKnowledgeDecisionDenied) || calls != 2 {
		t.Fatalf("withdrawn private evidence must stop this stale outbound retry: requests=%d err=%v", calls, err)
	}
}
