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

var errPreEvidenceFinal = errors.New("plain final is not allowed before native readback")
var errPreEvidenceRefused = errors.New("upstream refused before native readback")
var errEmptyOutput = errors.New("inference returned no visible text or actions")
var errEmptyLength = fmt.Errorf("completion budget exhausted without visible output: %w", errEmptyOutput)
var errRecoveryTime = errors.New("empty-response recovery exceeded its remaining budget")
var errUpstreamRateLimit = errors.New("upstream rate limited")
var errUpstreamTimeout = errors.New("upstream request timed out")

const stepRecoveryBudget = 20 * time.Second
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
	case errors.Is(e, errPreEvidenceFinal), errors.Is(e, errPreEvidenceRefused):
		return "PRE_EVIDENCE_FINAL_BLOCKED"
	case errors.Is(e, errFinalReplyExpected):
		return "FINAL_REPLY_EXPECTED"
	case errors.Is(e, errFinalValueMismatch):
		return "FINAL_VALUE_MISMATCH"
	case errors.Is(e, errGeneralAck):
		return "OBSERVED_READBACK_NOT_CONFIRMED"
	case errors.Is(e, errGuardObserve):
		return "OBSERVATION_REQUIRED"
	case errors.Is(e, errGeneralAction):
		return "GENERAL_ACTION_DENIED"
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
// one same-step correction. A 429 freezes new step admissions across all roles,
// but R6/C09-2 still grants exactly one recovery to a distinct backup model.
func (u *stepUpstream) chatPhoneStep(ctx context.Context, spec modelRequest, cutoff time.Time) (modelResponse, error) {
	if spec.planV2 {
		return u.planV2Chat(ctx, spec, cutoff)
	}
	// Reserve time for one contract-selected retry. Never circulate the
	// task among an unreviewed list of providers after the bound is spent.
	firstCtx, stop := context.WithDeadline(ctx, cutoff.Add(-5*time.Second))
	if firstCtx.Err() != nil {
		// The single-step budget cannot even fund the reserved retry window;
		// report honest recovery-time instead of burning a doomed upstream call.
		stop()
		return modelResponse{}, errRecoveryTime
	}
	first, err := u.chat(firstCtx, spec)
	stop()
	// A genuine model tried to finish before native evidence existed. Do not
	// deliver that message (even as sanitized prose), spend another phone step,
	// retry a refusal, or manufacture an action. Re-ask the same real model once.
	if errors.Is(err, errPreEvidenceFinal) {
		return u.correctPreEvidenceFinal(ctx, spec, cutoff, first)
	}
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
	// R6/C09-2: a 429/502 switches once to the independent backup model with the
	// exponential backoff already recorded by noteRetryAfter. The cooldown gates
	// NEW admissions (control_step.go), not this single contracted recovery.
	// Without a distinct second model we honestly degrade instead of faking one.
	if spec.recoveryModel == "" ||
		(errors.Is(err, errUpstreamRateLimit) && spec.recoveryModel == spec.Model) {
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
	second, e := u.chatAdmit(retryCtx, retry, true)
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

// Exactly one same-reservation correction.  No inner recovery/fallback chain.
func (u *stepUpstream) correctPreEvidenceFinal(ctx context.Context, spec modelRequest, cutoff time.Time, previous modelResponse) (modelResponse, error) {
	if !spec.generalMode || spec.generalFinalOnly || ctx.Err() != nil {
		return modelResponse{}, errPreEvidenceFinal
	}
	if d, ok := ctx.Deadline(); ok && d.Before(cutoff) {
		cutoff = d
	}
	if time.Until(cutoff) < minRetryWindow {
		return modelResponse{}, errPreEvidenceFinal
	}
	retry := spec
	rule := "Do not output a plain answer. No native evidence has been acknowledged. Use one offered tool to advance the scoped read, or the allowed incomplete tool if not achievable."
	if spec.generalObserveOnly {
		rule = "The preceding navigation changed the surface. You must call an available genuine native observation now, with empty arguments. No text final, guessed result, or navigation."
	} else {
		hasFresh := false
		for _, t := range spec.Tools {
			if t.Function.Name == "finish_observed_read" {
				hasFresh = true
			}
		}
		if hasFresh {
			// Having a public scalar on the actual current surface does not mean it
			// answers this user's goal. Never force a positive proposal.
			retry.Tools = nil
			for _, t := range spec.Tools {
				if t.Function.Name == "finish_observed_read" || t.Function.Name == "end_not_done" {
					retry.Tools = append(retry.Tools, t)
				}
			}
			rule = "Choose an offered tool: only if the actual fresh page answers the entire requested task, propose the exact visible resource and scalar; otherwise mark the task incomplete. Do not guess, output final prose, or propose an action not evidenced by the page."
		}
	}
	if len(retry.Tools) == 0 {
		return modelResponse{}, errPreEvidenceFinal
	}
	if len(retry.ToolChoice) == 0 {
		retry.ToolChoice = json.RawMessage(`"required"`)
	}
	// Never replay a provider's prior output or expose it to the phone/logs.
	retry.Messages = append([]modelMessage(nil), spec.Messages...)
	if len(retry.Messages) == 0 || retry.Messages[0].Role != "system" {
		return modelResponse{}, errPreEvidenceFinal
	}
	var system string
	if json.Unmarshal(retry.Messages[0].Content, &system) != nil {
		return modelResponse{}, errPreEvidenceFinal
	}
	retry.Messages[0] = stringMessage("system", system+" "+rule)
	limited, cancel := context.WithDeadline(ctx, cutoff)
	defer cancel()
	next, e := u.chat(limited, retry)
	next.Usage.Prompt += previous.Usage.Prompt
	next.Usage.Completion += previous.Usage.Completion
	next.Usage.Total += previous.Usage.Total
	log.Printf("model_step_recovery reason=premature_final route=same_model_bounded attempts=2 outcome=%s", func() string {
		if e == nil {
			return "usable"
		}
		return stepFailureCode(e)
	}())
	return next, e
}
