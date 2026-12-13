package main

import (
	"context"
	"errors"
	"testing"
	"time"
)

// v4.4 R6/C09-2: the free-model pool rotation is retired. One gateway, two real
// model aliases: a 429 grants exactly one recovery to the distinct backup model.
func TestBackupModelRecoveryOnRateLimit(t *testing.T) {
	u, seen := fixtureCalls(t, "HTTP 429", goodTool)
	req := trialRequest()
	req.Model = "cn:glm-5.4"
	req.recoveryModel = "cn:hy4flash-free"
	_, e := u.chatPhoneStep(context.Background(), req, time.Now().Add(stepRecoveryBudget))
	got := seen()
	if e != nil || len(got) != 2 {
		t.Fatalf("err=%v calls=%d", e, len(got))
	}
	if got[0].Model != "cn:glm-5.4" || got[1].Model != "cn:hy4flash-free" {
		t.Fatalf("unexpected recovery route: %s, %s", got[0].Model, got[1].Model)
	}
}

func TestRateLimitRecoveryStopsAfterOneBackup(t *testing.T) {
	u, seen := fixtureCalls(t, "HTTP 429", "HTTP 429")
	req := trialRequest()
	req.Model = "cn:glm-5.4"
	req.recoveryModel = "cn:hy4flash-free"
	_, e := u.chatPhoneStep(context.Background(), req, time.Now().Add(stepRecoveryBudget))
	if !errors.Is(e, errUpstreamRateLimit) || len(seen()) != 2 {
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
