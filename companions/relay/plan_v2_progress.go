package main

import "context"

// A retry can only signal a transition. No model content, error body, prompt,
// credential or provider-specific identifier can enter the presentation path.
type planV2ProgressKey struct{}

func signalPlanV2Retry(ctx context.Context) {
	if notify, ok := ctx.Value(planV2ProgressKey{}).(func()); ok {
		notify()
	}
}
