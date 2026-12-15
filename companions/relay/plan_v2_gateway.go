package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
	"sort"
	"strconv"
	"strings"
	"time"
)

var (
	errPlanReply       = errors.New("invalid plan reply format")
	errPlanBudget      = errors.New("local plan token budget exhausted")
	errPlanCapability  = errors.New("incompatible plan model capabilities")
	errPlanContext     = errors.New("upstream context limit")
	errPlanQuota       = errors.New("upstream quota exhausted")
	errPlanAccess      = errors.New("upstream access denied")
	errPlanUnavailable = errors.New("upstream temporarily unavailable")
	errPlanTransport   = errors.New("shared model gateway temporarily unreachable")
)

// These are local policy ceilings, not claims about an upstream tokenizer or
// the current size of an account's quota. Only the server selects profiles.
type planV2Capabilities struct {
	name               string
	backendID, modelID string // optional operator-pinned identities, never in a provider/phone request
	window, output     int
	emptyRetryOutput   int    // optional per-route ceiling; zero keeps ordinary output
	emptyRetryEffort   string // explicitly checked route support; empty preserves legacy policy
	jsonObject         bool
	completionOnly     bool
	reasoning          bool
	vision             bool
}

func planV2DefaultProfile(model string) (planV2Capabilities, bool) {
	var prefix string
	switch model {
	case defaults3A.Planner:
		prefix = "MIKA_PLAN_V2_PLANNER_"
	case defaults3A.Fast:
		prefix = "MIKA_PLAN_V2_FAST_"
	default:
		return planV2Capabilities{}, false
	}
	number := func(name string, fallback int) int {
		if s, set := os.LookupEnv(prefix + name); set {
			n, err := strconv.Atoi(s)
			if err != nil {
				return 0
			}
			return n
		}
		return fallback
	}
	p := planV2Capabilities{name: model, window: number("CONTEXT", 16384), output: number("OUTPUT", 1024)}
	if p.window < 1024 || p.window > 65536 || p.output < 128 || p.output > 1024 {
		return planV2Capabilities{}, false
	}
	// Only opt in after the operator has verified this route. The ordinary
	// chat-completions text envelope remains the conservative default.
	switch os.Getenv(prefix + "FORMAT") {
	case "", "text":
	case "json_object":
		p.jsonObject = true
	default:
		return planV2Capabilities{}, false
	}
	switch os.Getenv(prefix + "OUTPUT_FIELD") {
	case "", "max_tokens":
	case "max_completion_tokens":
		p.completionOnly = true
	default:
		return planV2Capabilities{}, false
	}
	return p, true
}

func (s modelRequest) planV2Alternate() (modelRequest, bool) {
	r := s.routes
	if r == nil || s.Model != r.primary.name || s.recoveryModel == "" ||
		s.recoveryModel != r.backup.name || s.recoveryModel == s.Model {
		return s, false
	}
	// Future visual inputs must not be routed to a text-only backup. This
	// capability is not permission to capture or transmit a screenshot.
	if !r.backup.vision {
		for _, m := range s.Messages {
			if len(m.Content) > 0 && m.Content[0] == '[' && messageHasImage(m.Content) {
				return s, false
			}
		}
	}
	if r.backup.output < 128 || planV2InputTokensWithImages(s.Messages, s.visionFrameCount()) > r.backup.window-128 {
		return s, false
	}
	s.Model = r.backup.name
	return s, true
}

func (s modelRequest) visionFrameCount() int {
	if len(s.visionAttachments) > 0 {
		return len(s.visionAttachments)
	}
	if s.visionFrame != "" {
		return 1
	}
	return 0
}

func (s modelRequest) orderedVisionFrames() []transientJPEG {
	if len(s.visionAttachments) > 0 {
		keys := make([]int, 0, len(s.visionAttachments))
		for k := range s.visionAttachments {
			keys = append(keys, k)
		}
		sort.Ints(keys)
		out := make([]transientJPEG, 0, len(keys))
		for _, k := range keys {
			out = append(out, s.visionAttachments[k])
		}
		return out
	}
	if s.visionFrame != "" {
		return []transientJPEG{s.visionFrame}
	}
	return nil
}

func validGatewayMessageContent(raw json.RawMessage) bool {
	if visibleResponseText(raw) {
		return true
	}
	if len(raw) == 0 || raw[0] != '[' {
		return false
	}
	var parts []struct {
		Type string `json:"type"`
		Text string `json:"text"`
	}
	if json.Unmarshal(raw, &parts) != nil || len(parts) == 0 {
		return false
	}
	for _, part := range parts {
		if part.Type == "text" && strings.TrimSpace(part.Text) != "" {
			return true
		}
	}
	return false
}

// Validate again for each physical request, including the alternate model.
// Supports arbitrary multi-turn conversations (system + user/assistant turns + live user)
// and multi-image ephemeral attachments without leaking pixels into transcripts or SQLite.
func planV2GatewayBody(spec modelRequest) ([]byte, error) {
	p, ok := spec.routes.profile(spec.Model)
	if !ok || spec.knowledge == nil || len(spec.Tools) != 0 || len(spec.ToolChoice) != 0 ||
		len(spec.Messages) < 2 || spec.Messages[0].Role != "system" || spec.Messages[len(spec.Messages)-1].Role != "user" {
		return nil, errPlanCapability
	}
	for i, m := range spec.Messages {
		if i > 0 && m.Role != "user" && m.Role != "assistant" {
			return nil, errPlanCapability
		}
		if len(m.ToolCalls) != 0 || m.ToolCallID != "" || m.Name != "" || !validGatewayMessageContent(m.Content) {
			return nil, errPlanCapability
		}
	}
	cap := spec.planV2OutputLimit(p)
	if cap < 128 {
		return nil, errPlanBudget
	}
	payload := struct {
		Model      string            `json:"model"`
		Messages   []modelMessage    `json:"messages"`
		Tokens     int               `json:"max_tokens,omitempty"`
		Completion int               `json:"max_completion_tokens,omitempty"`
		Format     map[string]string `json:"response_format,omitempty"`
		Reasoning  string            `json:"reasoning_effort,omitempty"`
	}{Model: spec.Model, Messages: spec.Messages}
	if len(spec.visionAttachments) > 0 {
		if !p.vision {
			return nil, errPlanCapability
		}
		payload.Messages = append([]modelMessage(nil), spec.Messages...)
		for idx, frame := range spec.visionAttachments {
			if idx <= 0 || idx >= len(payload.Messages) || payload.Messages[idx].Role != "user" || len(frame) == 0 || len(frame) > visionBase64Limit {
				return nil, errPlanCapability
			}
			payload.Messages[idx].Content = visionEnvelope(spec.Messages[idx].Content)
		}
	} else if spec.visionFrame != "" {
		if !p.vision || len(spec.visionFrame) > visionBase64Limit {
			return nil, errPlanCapability
		}
		payload.Messages = append([]modelMessage(nil), spec.Messages...)
		last := len(payload.Messages) - 1
		payload.Messages[last].Content = visionEnvelope(spec.Messages[last].Content)
	}
	if p.completionOnly {
		payload.Completion = cap
	} else {
		payload.Tokens = cap
	}
	if p.jsonObject {
		payload.Format = map[string]string{"type": "json_object"}
	}
	payload.Reasoning = spec.planV2Effort(p)
	return json.Marshal(payload)
}

// After a web call, a second primary can otherwise leave only 4s for the
// alternate. Keep up to 15s plus retry pacing for it, without extending
// the shared deadline or starving the primary on an already busy step.
func (s modelRequest) planV2CallDeadline(cutoff time.Time, round int) time.Time {
	left := time.Until(cutoff)
	remaining := planV2MaxCalls - 1 - round
	if remaining <= 0 {
		return cutoff
	}
	reserve := time.Duration(remaining) * 4 * time.Second
	if s.recoveryModel != "" && s.Model != s.recoveryModel {
		reserve = min(15500*time.Millisecond, left*3/5)
	} else if round > 0 && s.Model == s.recoveryModel && left-reserve < 15*time.Second {
		// Do not cut the first backup short for a speculative third call.
		return cutoff
	}
	if left-reserve < minRetryWindow || reserve < minRetryWindow {
		return cutoff
	}
	return cutoff.Add(-reserve)
}

// Exactly one physical attempt. All retries (including a cold-plan or ref
// correction) share one budget and request fence in proposeV2.
func (u *stepUpstream) planV2Chat(ctx context.Context, spec modelRequest, cutoff time.Time) (modelResponse, error) {
	if u == nil || u.url != localModelEndpoint || !spec.planV2 || spec.routes == nil {
		return modelResponse{}, errPlanCapability
	}
	if cutoff.IsZero() || time.Until(cutoff) > planV2InferenceBudget {
		cutoff = time.Now().Add(planV2InferenceBudget)
	}
	call, cancel := context.WithDeadline(ctx, cutoff)
	defer cancel()
	return u.chat(call, spec)
}

// All models share the same New-API account. Never advance to the alternate
// until any account-wide Retry-After has elapsed. If it won't fit, return the
// original transient failure so the unissued reservation can checkpoint.
func (u *stepUpstream) waitPlanV2Retry(ctx context.Context, cutoff time.Time, retry int) bool {
	if retry < 0 || retry >= planV2MaxCalls {
		return false
	}
	ready := time.Now()
	if retry > 0 {
		ready = ready.Add(250 * time.Millisecond << (retry - 1))
	}
	signalled := false
	for ctx.Err() == nil {
		u.cooldownMu.Lock()
		if u.retryAfter.After(ready) {
			ready = u.retryAfter
		}
		if u.nextPlanRequest.After(ready) {
			ready = u.nextPlanRequest
		}
		u.cooldownMu.Unlock()
		if cutoff.Sub(ready) < minRetryWindow || time.Until(cutoff) < minRetryWindow {
			return false
		}
		if !signalled {
			signalPlanV2Retry(ctx)
			signalled = true
		}
		delay := time.Until(ready)
		if delay <= 0 {
			return true
		}
		timer := time.NewTimer(delay)
		select {
		case <-ctx.Done():
			timer.Stop()
			return false
		case <-timer.C:
		}
	}
	return false
}

// Reserve only a short metadata slot. No transaction, STOP or network I/O
// is held behind a pacing sleep. Revalidate the knowledge fence afterwards.
func (u *stepUpstream) pacePlanV2(ctx context.Context) error {
	for {
		if err := ctx.Err(); err != nil {
			return err
		}
		u.cooldownMu.Lock()
		now := time.Now()
		if now.Before(u.retryAfter) {
			u.cooldownMu.Unlock()
			return errUpstreamRateLimit
		}
		delay := u.nextPlanRequest.Sub(now)
		if delay <= 0 {
			u.nextPlanRequest = now.Add(time.Second)
			u.cooldownMu.Unlock()
			return nil
		}
		u.cooldownMu.Unlock()
		timer := time.NewTimer(delay)
		select {
		case <-ctx.Done():
			timer.Stop()
			return ctx.Err()
		case <-timer.C:
		}
	}
}

func (u *stepUpstream) planV2RetryAfterSeconds() int {
	if u == nil {
		return 0
	}
	u.cooldownMu.Lock()
	defer u.cooldownMu.Unlock()
	d := time.Until(u.retryAfter)
	if d <= 0 {
		return 0
	}
	return int((d-1)/time.Second + 1)
}

// Read only bounded structured error identifiers, never forward the provider
// message (which may echo prompts, credentials or page data). No substring
// inference that a generic 400/413 or an empty reply meant context overflow.
func planV2ProviderError(resp *http.Response) error {
	if resp.StatusCode == http.StatusUnauthorized || resp.StatusCode == http.StatusForbidden {
		return errPlanAccess
	}
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 8193))
	if err == nil && len(raw) <= 8192 {
		if e := planV2KnownProviderError(raw); e != nil {
			return e
		}
	}
	switch resp.StatusCode {
	case http.StatusTooManyRequests:
		return errUpstreamRateLimit
	case http.StatusNotFound, http.StatusInternalServerError, http.StatusBadGateway,
		http.StatusServiceUnavailable, http.StatusGatewayTimeout:
		return errPlanUnavailable
	default:
		return errors.New("model gateway rejected request")
	}
}

func planV2KnownProviderError(raw []byte) error {
	var envelope struct {
		Error struct {
			Code string `json:"code"`
			Type string `json:"type"`
		} `json:"error"`
	}
	if json.Unmarshal(raw, &envelope) == nil {
		rateLimit := false
		for _, class := range []string{envelope.Error.Code, envelope.Error.Type} {
			switch strings.ToLower(class) {
			case "insufficient_quota", "insufficient_user_quota", "quota_exhausted", "billing_hard_limit_reached":
				return errPlanQuota
			case "rate_limit_exceeded", "rate_limit_error", "too_many_requests":
				// A generic 429 marker must not override a more specific
				// denial or exhausted-quota marker in the other field.
				rateLimit = true
			case "invalid_api_key", "permission_denied", "authentication_error":
				return errPlanAccess
			case "context_length_exceeded", "context_window_exceeded", "max_context_length_exceeded":
				return errPlanContext
			case "content_filter", "content_policy_violation", "safety_violation":
				return errPreEvidenceRefused
			}
		}
		if rateLimit {
			return errUpstreamRateLimit
		}
	}
	return nil
}
