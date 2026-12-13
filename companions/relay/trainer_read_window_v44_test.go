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
