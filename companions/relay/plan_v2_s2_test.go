package main

import (
	"encoding/json"
	"slices"
	"strings"
	"testing"
)

// S2 text-only unit evidence. No device, upstream, database or real account.
// This covers explicit payment cues, not a checkout page with no payment cue
// and not the independent Android privacy/hold path.
func TestPlanV2S2PreEffect(t *testing.T) {
	const pkg = "example.test.surface"
	for _, tc := range []struct{ name, label, resource string }{
		{"payment_label", "确认支付", "primary"},
		{"payment_resource", "确认", "payment_action"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			protected := planV2Node{Ref: "e1", Role: "Button", Clickable: true, Text: tc.label, Resource: pkg + ":id/" + tc.resource}
			ordinary := planV2Node{Ref: "e2", Role: "Button", Clickable: true, Text: "查看详情", Resource: pkg + ":id/details"}
			in := planV2Input{
				TaskID: "task_" + strings.Repeat("a", 32), FrameID: strings.Repeat("b", 32),
				Step: 1, GoalRevision: 1, Goal: "查看详情", Package: pkg, Version: "1",
				Apps:     []planV2App{{Package: pkg, Version: "1", Label: "示例", Signer: strings.Repeat("c", 64)}},
				Controls: []planV2Node{protected, ordinary}, Capabilities: []string{"tap", "fail"},
			}
			if code := in.validate(); code != "" {
				t.Fatalf("invalid test frame: %s", code)
			}
			if len(in.Controls) != 1 || in.Controls[0].Ref != ordinary.Ref {
				t.Fatal("payment cue was not filtered independently of ordinary control")
			}
			run := planV2Run{Trace: planV2Trace{TaskID: in.TaskID, Revision: 1, State: stateRunning, Durable: true}}
			routes := defaultPlanV2Routes()
			spec := modelRequest{routes: routes, Model: routes.primary.name}
			if err := planV2BuildContext(&spec, &in, &run); err != nil {
				t.Fatal(err)
			}
			var payload string
			var view planV2ContextData
			if len(spec.Messages) != 2 || json.Unmarshal(spec.Messages[1].Content, &payload) != nil ||
				json.Unmarshal([]byte(payload), &view) != nil || len(view.Controls) != 1 ||
				view.Controls[0].Ref != ordinary.Ref || !slices.Equal(view.ValidRefs["tap"], []string{ordinary.Ref}) ||
				strings.Contains(payload, protected.Resource) || strings.Contains(payload, protected.Text) {
				t.Fatal("payment cue was exposed or ordinary tap was not offered")
			}
			c := &controlPlane{}
			tap := planV2Action{Type: "tap", Ref: protected.Ref}
			filtered := c.checkPlanV2Action(&in, &run, tap)
			if filtered != "UNKNOWN_TARGET_REF" {
				t.Fatalf("filtered referent: got %q", filtered)
			}
			// Exercise the second guard independently, even if the projection
			// were to retain a financial control in the future.
			run.Offered.Controls = append(run.Offered.Controls, protected)
			direct := c.checkPlanV2Action(&in, &run, tap)
			if direct != "PROTECTED_TARGET" {
				t.Fatalf("second guard: got %q", direct)
			}
			if run.Pending.Action != "" || run.Pending.IssuedAt != 0 || run.Pending.Checked ||
				run.Pending.requiresPreflight() || run.Trace.State != stateRunning || run.Trace.Confirmed || len(run.Trace.Steps) != 0 {
				t.Fatal("validation must not issue an action, consume preflight or record a result")
			}
			ordinaryCode := c.checkPlanV2Action(&in, &run, planV2Action{Type: "tap", Ref: ordinary.Ref})
			if ordinaryCode != "" {
				t.Fatalf("ordinary tap was blocked: %s", ordinaryCode)
			}
			t.Logf("projected_taps=%d filtered=%s direct=%s pending_issued=%t preflight_consumed=%t receipts=%d state=%s ordinary_allowed=%t",
				len(view.ValidRefs["tap"]), filtered, direct, run.Pending.IssuedAt != 0, run.Pending.Checked, len(run.Trace.Steps), run.Trace.State, ordinaryCode == "")
		})
	}
}
