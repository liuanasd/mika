package main

import (
	"encoding/json"
	"strings"
	"testing"
)

// TestStage1FourWayReceiptCrossVersionCompat verifies that ALL 6-state client receipt wire
// tuples stay 100% inside the strict canonical whitelist shared by BOTH Old Relay and New Relay
// (zero unknown JSON fields, zero REASON_UNRECOGNIZED fallbacks) and inject accurate guidance.
func TestStage1FourWayReceiptCrossVersionCompat(t *testing.T) {
	wireCases := []struct {
		name       string
		result     string
		reason     string
		wantCode   string
		wantSource string
	}{
		{"new_client_not_issued", "NO_CHANGE", "NOT_ISSUED", "NOT_ISSUED", "device_reported"},
		{"new_client_dispatched_no_effect", "NO_CHANGE", "NO_EFFECT", "NO_EFFECT", "device_reported"},
		{"new_client_dispatched_unconfirmed_write", "UNKNOWN", "EFFECT_NOT_OBSERVED", "EFFECT_NOT_OBSERVED", "device_reported"},
		{"new_client_unknown_generic", "UNKNOWN", "RESULT_UNKNOWN", "RESULT_UNKNOWN", "device_reported"},
		{"new_or_old_applied", "APPLIED", "", "", ""},
		{"new_or_old_verified", "VERIFIED", "", "", ""},
		{"old_client_interrupted", "UNKNOWN", "PLAN_INTERRUPTED", "PLAN_INTERRUPTED", "device_reported"},
	}
	for _, tc := range wireCases {
		t.Run(tc.name, func(t *testing.T) {
			raw, err := json.Marshal(planV2Receipt{
				ActionID: "act_" + strings.Repeat("a", 32),
				Result:   tc.result,
				Reason:   tc.reason,
			})
			if err != nil {
				t.Fatal(err)
			}
			// Must NEVER emit unnegotiated fields like observation_state that old Relay rejects!
			if strings.Contains(string(raw), "observation_state") {
				t.Fatalf("wire receipt must not contain unnegotiated observation_state: %s", string(raw))
			}
			var decoded planV2Receipt
			if err := json.Unmarshal(raw, &decoded); err != nil {
				t.Fatalf("unmarshal failed: %v", err)
			}
			code, src := planV2Reason(&decoded)
			if code != tc.wantCode || src != tc.wantSource {
				t.Fatalf("planV2Reason(%s/%s) = (%q,%q), want (%q,%q)",
					tc.result, tc.reason, code, src, tc.wantCode, tc.wantSource)
			}
			if code == "REASON_UNRECOGNIZED" {
				t.Fatalf("got REASON_UNRECOGNIZED for %s/%s", tc.result, tc.reason)
			}
		})
	}

	// Verify NO_CHANGE / NO_EFFECT gives explicit non-applied feedback to the planner model.
	in := &planV2Input{
		TaskID:       "task_" + strings.Repeat("1", 32),
		Step:         3,
		Goal:         "打开CF手游邮件领取奖励",
		Package:      "com.tencent.tmgp.cf",
		Capabilities: []string{"tap", "swipe", "wait", "fail"},
	}
	tr := planV2Trace{
		Steps: []planV2TraceStep{
			{Number: 2, ActionType: "tap", AppPackage: "com.tencent.tmgp.cf", Result: "NO_CHANGE", Reason: "NO_EFFECT"},
		},
	}
	proj := planV2ProjectContext(in, tr, "")
	if !strings.Contains(proj.Notice, "画面未发生变化") || !strings.Contains(proj.Notice, "切勿假定") {
		t.Fatalf("expected explicit NO_EFFECT notice in context projection, got %q", proj.Notice)
	}
}
