package main

import (
	"context"
	"errors"
	"log"
	"time"
)

var errRepeatedOpenLink = errors.New("rejected redundant phone_open_link while already on target page")

func responseHasOpenLink(resp modelResponse) bool {
	if len(resp.Choices) != 1 {
		return false
	}
	for _, call := range resp.Choices[0].Message.ToolCalls {
		if call.Function.Name == "phone_open_link" {
			return true
		}
	}
	return false
}

// Hard intercept before the phone receives the step. Soft prompt advice alone is
// not enough: if the last receipt already confirmed the target page and the model
// still emits phone_open_link, refuse to dispatch (with one same-step correction).
func (u *stepUpstream) guardRedundantOpenLink(ctx context.Context, spec modelRequest, first modelResponse, cutoff time.Time) (modelResponse, error) {
	if !spec.onTargetPage || !responseHasOpenLink(first) {
		return first, nil
	}
	if p, ok := ctx.Deadline(); ok && p.Before(cutoff) {
		cutoff = p
	}
	if ctx.Err() != nil || time.Until(cutoff) < minRetryWindow || spec.recoveryModel == "" {
		log.Printf("open_link_guard outcome=reject remaining_budget=insufficient")
		return first, errRepeatedOpenLink
	}
	retryCtx, cancel := context.WithDeadline(ctx, cutoff)
	defer cancel()
	retry := spec
	if spec.recoveryModel != spec.Model {
		retry.Model = spec.recoveryModel
	} else {
		retry.MaxTokens = min(2*spec.MaxTokens, sameModelRecoveryMax)
	}
	nudge := stringMessage("system", onPageAdvice+" 禁止再次调用 phone_open_link，请改用 phone_observe 或滚动。")
	retry.Messages = append(append([]modelMessage{}, spec.Messages...), nudge)
	second, err := u.chat(retryCtx, retry)
	if err != nil {
		if errors.Is(err, context.DeadlineExceeded) || errors.Is(retryCtx.Err(), context.DeadlineExceeded) {
			err = errRecoveryTime
		}
		log.Printf("open_link_guard outcome=%s", stepFailureCode(err))
		return second, err
	}
	second.Usage.Prompt += first.Usage.Prompt
	second.Usage.Completion += first.Usage.Completion
	second.Usage.Total += first.Usage.Total
	if responseHasOpenLink(second) {
		log.Printf("open_link_guard outcome=reject after_correction")
		return second, errRepeatedOpenLink
	}
	log.Printf("open_link_guard outcome=corrected")
	return second, nil
}
