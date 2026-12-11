package main

import (
	"context"
	"errors"
	"testing"
	"time"
)

func TestFreeModelPollingRotatesUntilUsable(t *testing.T) {
	u, seen := fixtureCalls(t, "HTTP 429", "HTTP 429", "HTTP 429", goodTool)
	req := trialRequest()
	req.Model = "cn:glm-5.4"
	req.recoveryModel = "cn:hy4flash-free"
	_, e := u.chatPhoneStep(context.Background(), req, time.Now().Add(stepRecoveryBudget))
	got := seen()
	if e != nil || len(got) != 4 {
		t.Fatalf("err=%v calls=%d", e, len(got))
	}
	if got[2].Model != "cn:deepseek-v4.1-flash" || got[3].Model != "global:hy4flash-free" {
		t.Fatalf("unexpected rotation: %s, %s", got[2].Model, got[3].Model)
	}
}

func TestFreeModelPollingStopsWhenAllLimited(t *testing.T) {
	u, seen := fixtureCalls(t, "HTTP 429", "HTTP 429", "HTTP 429", "HTTP 429", "HTTP 429", "HTTP 429")
	req := trialRequest()
	req.Model = "cn:glm-5.4"
	req.recoveryModel = "cn:hy4flash-free"
	_, e := u.chatPhoneStep(context.Background(), req, time.Now().Add(stepRecoveryBudget))
	if !errors.Is(e, errUpstreamRateLimit) || len(seen()) != 5 {
		t.Fatalf("err=%v calls=%d", e, len(seen()))
	}
}

func TestNonFreeModelsKeepSingleFallback(t *testing.T) {
	u, seen := fixtureCalls(t, "HTTP 429", "HTTP 429")
	_, e := u.chatPhoneStep(context.Background(), trialRequest(), time.Now().Add(stepRecoveryBudget))
	if !errors.Is(e, errUpstreamRateLimit) || len(seen()) != 2 {
		t.Fatalf("err=%v calls=%d", e, len(seen()))
	}
}
