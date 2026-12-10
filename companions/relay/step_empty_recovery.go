package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"strings"
	"time"
)

var errEmptyOutput = errors.New("inference returned no visible text or actions")
var errEmptyLength = fmt.Errorf("completion budget exhausted without visible output: %w", errEmptyOutput)
var errRecoveryTime = errors.New("empty-response recovery exceeded its remaining budget")
var errUpstreamRateLimit = errors.New("upstream rate limited")
var errUpstreamTimeout = errors.New("upstream request timed out")

const stepRecoveryBudget = 24 * time.Second
const minRetryWindow = 2 * time.Second
const sameModelRecoveryMax = 1536

func visibleResponseText(raw json.RawMessage) bool {
	var value string
	return json.Unmarshal(raw, &value) == nil && strings.TrimSpace(value) != ""
}

// A provider can decline explicitly even if a gateway reports finish_reason=length.
// Decode only the response metadata; refusal text/reasoning is never persisted.
func providerRefused(raw json.RawMessage) bool {
	var v struct {
		Choices []struct {
			Message struct {
				Refusal json.RawMessage `json:"refusal"`
			} `json:"message"`
		} `json:"choices"`
	}
	if e := json.Unmarshal(raw, &v); e != nil || len(v.Choices) != 1 {
		return true
	}
	r := bytes.TrimSpace(v.Choices[0].Message.Refusal)
	return len(r) > 0 && !bytes.Equal(r, []byte("null")) && !bytes.Equal(r, []byte(`""`))
}

func stepFailureCode(e error) string {
	switch {
	case errors.Is(e, errRecoveryTime):
		return "MODEL_EMPTY_RECOVERY_TIMEOUT"
	case errors.Is(e, errEmptyOutput):
		return "MODEL_EMPTY_OUTPUT"
	case errors.Is(e, errRepeatedOpenLink):
		return "MODEL_REPEATED_OPEN_LINK"
	case errors.Is(e, errUpstreamRateLimit):
		return "MODEL_UPSTREAM_RATE_LIMITED"
	case errors.Is(e, errUpstreamTimeout):
		return "MODEL_UPSTREAM_TIMEOUT"
	default:
		return "MODEL_STEP_FAILED"
	}
}

func isUpstreamTimeout(err error) bool {
	if err == nil {
		return false
	}
	if errors.Is(err, context.DeadlineExceeded) {
		return true
	}
	var ne interface{ Timeout() bool }
	return errors.As(err, &ne) && ne.Timeout()
}

func retryableUpstream(err error) bool {
	return errors.Is(err, errUpstreamRateLimit) || errors.Is(err, errUpstreamTimeout)
}

// This runs only for phone steps and after exactly one successful step reservation.
// It does not run for the background distiller. Explicit refusals, content filters
// and malformed replies are never retried. Empty finish_reason=length still gets
// one same-step correction. HTTP 429 and network timeouts may fall back once to
// the contract recovery model inside the remaining phone-step budget.
func (u *stepUpstream) chatPhoneStep(ctx context.Context, spec modelRequest, cutoff time.Time) (modelResponse, error) {
	first, err := u.chat(ctx, spec)
	reason := ""
	switch {
	case errors.Is(err, errEmptyLength):
		reason = "blank_length"
	case retryableUpstream(err):
		if errors.Is(err, errUpstreamRateLimit) {
			reason = "http_429"
		} else {
			reason = "upstream_timeout"
		}
	default:
		return first, err
	}
	if spec.recoveryModel == "" {
		return first, err
	}
	if p, ok := ctx.Deadline(); ok && p.Before(cutoff) {
		cutoff = p
	}
	if ctx.Err() != nil || time.Until(cutoff) < minRetryWindow {
		return first, errRecoveryTime
	}
	retryCtx, cancel := context.WithDeadline(ctx, cutoff)
	defer cancel()
	retry := spec
	strategy := "contract_fast"
	if spec.recoveryModel != spec.Model {
		retry.Model = spec.recoveryModel
	} else {
		strategy = "same_model_bounded"
		retry.MaxTokens = min(2*spec.MaxTokens, sameModelRecoveryMax)
	}
	// Only model / output budget may change for blank-length recovery. 429/timeout
	// fallback uses the same rule: original scope and tools stay identical.
	second, e := u.chat(retryCtx, retry)
	if e != nil {
		if errors.Is(e, context.DeadlineExceeded) || errors.Is(retryCtx.Err(), context.DeadlineExceeded) {
			e = errRecoveryTime
		}
		log.Printf("model_step_recovery reason=%s route=%s attempts=2 outcome=%s", reason, strategy, stepFailureCode(e))
		return second, e
	}
	// The client sees one step, but diagnostics must count both actual provider calls.
	second.Usage.Prompt += first.Usage.Prompt
	second.Usage.Completion += first.Usage.Completion
	second.Usage.Total += first.Usage.Total
	log.Printf("model_step_recovery reason=%s route=%s attempts=2 outcome=usable", reason, strategy)
	return second, nil
}
