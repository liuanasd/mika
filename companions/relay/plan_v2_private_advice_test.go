package main

import (
	"encoding/json"
	"strings"
	"testing"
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
