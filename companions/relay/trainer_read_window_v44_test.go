package main

import (
	"net/url"
	"testing"
)

func TestValidTrainerReadTimeWindow(t *testing.T) {
	ok := url.Values{"from_ts": {"1700000000"}, "to_ts": {"1700086400"}, "limit": {"20"}}
	if !validTrainerRead("trajectories", ok) {
		t.Fatalf("expected valid trajectory window")
	}
	bad := url.Values{"from_ts": {"1700086400"}, "to_ts": {"1700000000"}}
	if validTrainerRead("trajectories", bad) {
		t.Fatalf("expected inverted window to be rejected")
	}
}

func TestClassifyFailureCauseDeterministic(t *testing.T) {
	if got := classifyFailureCause("", "AMBIGUOUS_TARGET_REBIND", 0); got != "dynamic_list_shift" {
		t.Fatalf("unexpected cause: %s", got)
	}
	if got := classifyFailureCause("page_cycle", "", 0); got != "navigation_cycle" {
		t.Fatalf("unexpected cause: %s", got)
	}
}

func TestTrainerProjectionAttachesFailureCause(t *testing.T) {
	c := &controlPlane{redeemKey: []byte("fixture")}
	failed := &trainerSample{id: "r1", pkg: "com.android.settings", status: stateFailed}
	failed.trace = planV2Trace{TenantID: "t", Steps: []planV2TraceStep{{Number: 1, ActionType: "tap", Result: "NO_CHANGE"}}}
	out := c.trainerProjection(failed)
	if out.Cause != "action_no_effect" {
		t.Fatalf("projection must attribute the failure, got %q", out.Cause)
	}
	cause := c.planV2MAC("trainer-run", "t", "r1")[:32]
	if out.ID != cause {
		t.Fatalf("unexpected projection id %q", out.ID)
	}
	verified := &trainerSample{id: "r2", pkg: "com.android.settings", status: stateVerified}
	verified.trace = planV2Trace{TenantID: "t", Confirmed: true}
	if got := c.trainerProjection(verified); got.Cause != "" {
		t.Fatalf("verified run must not carry a failure cause: %q", got.Cause)
	}
}
