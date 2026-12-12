package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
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
// the current size of an account's quota. Only server-owned roles can select
// a profile. No URL, credentials, prompt or new route can be supplied here.
type planV2Capabilities struct {
	window, output int
	jsonObject     bool
	completionOnly bool
}

func planV2Profile(model string) (planV2Capabilities, bool) {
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
	p := planV2Capabilities{window: number("CONTEXT", 16384), output: number("OUTPUT", 1024)}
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

func planV2GatewayBudget(model string) (contextTokens, outputTokens int) {
	p, _ := planV2Profile(model)
	return p.window, p.output
}

// Validate again for each physical request, including the alternate model.
// Do not silently downgrade images, discard controls, replay a session or
// reduce the result grammar to fit a narrower model. V2 supplies a sanitized
// text observation and one action grammar, not native tools or screenshots.
func planV2GatewayBody(spec modelRequest) ([]byte, error) {
	p, ok := planV2Profile(spec.Model)
	if !ok || spec.knowledge == nil || len(spec.Tools) != 0 || len(spec.ToolChoice) != 0 ||
		len(spec.Messages) != 2 || spec.Messages[0].Role != "system" || spec.Messages[1].Role != "user" {
		return nil, errPlanCapability
	}
	for _, m := range spec.Messages {
		if len(m.ToolCalls) != 0 || m.ToolCallID != "" || m.Name != "" || !visibleResponseText(m.Content) {
			return nil, errPlanCapability
		}
	}
	cap := min(spec.MaxTokens, p.output, p.window-planV2InputTokens(spec.Messages))
	if cap < 128 {
		return nil, errPlanBudget
	}
	payload := struct {
		Model      string            `json:"model"`
		Messages   []modelMessage    `json:"messages"`
		Tokens     int               `json:"max_tokens,omitempty"`
		Completion int               `json:"max_completion_tokens,omitempty"`
		Format     map[string]string `json:"response_format,omitempty"`
	}{Model: spec.Model, Messages: spec.Messages}
	if p.completionOnly {
		payload.Completion = cap
	} else {
		payload.Tokens = cap
	}
	if p.jsonObject {
		payload.Format = map[string]string{"type": "json_object"}
	}
	return json.Marshal(payload)
}

// V2 is a single planner with at most one alternate inference, never a
// sequence of agents. Changing model does not change what can be executed.
func (u *stepUpstream) planV2Chat(ctx context.Context, spec modelRequest, cutoff time.Time) (modelResponse, error) {
	if u == nil || u.url != localModelEndpoint || spec.Model != defaults3A.Planner || !spec.planV2 {
		return modelResponse{}, errPlanCapability
	}
	if d, ok := ctx.Deadline(); ok && (cutoff.IsZero() || d.Before(cutoff)) {
		cutoff = d
	}
	if cutoff.IsZero() || time.Until(cutoff) > stepRecoveryBudget {
		cutoff = time.Now().Add(stepRecoveryBudget)
	}
	retry := spec
	retry.Model = spec.recoveryModel
	canRetry := retry.Model == defaults3A.Fast && retry.Model != spec.Model
	if canRetry {
		// No serialized second payload until an alternate is actually needed.
		// An undersized fallback must not steal time from a working primary.
		window, output := planV2GatewayBudget(retry.Model)
		canRetry = output >= 128 && planV2InputTokens(spec.Messages) <= window-128 &&
			time.Until(cutoff) > 5*time.Second+minRetryWindow
	}
	firstDeadline := cutoff
	if canRetry {
		firstDeadline = cutoff.Add(-5 * time.Second)
	}
	firstCtx, cancel := context.WithDeadline(ctx, firstDeadline)
	first, err := u.chat(firstCtx, spec)
	cancel()
	if !canRetry || ctx.Err() != nil || u.inCooldown() || time.Until(cutoff) < minRetryWindow ||
		(!errors.Is(err, errUpstreamTimeout) && !errors.Is(err, errPlanUnavailable)) {
		return first, err
	}
	// No rotation on 429, policy, authentication, exhausted quota, invalid
	// observations or overflow. Empty/malformed content is handled alongside
	// the action decoder, within the same reservation and physical call cap.
	lastCtx, stop := context.WithDeadline(ctx, cutoff)
	defer stop()
	return u.chat(lastCtx, retry)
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
	var envelope struct {
		Error struct {
			Code string `json:"code"`
			Type string `json:"type"`
		} `json:"error"`
	}
	if resp.StatusCode == http.StatusUnauthorized || resp.StatusCode == http.StatusForbidden {
		return errPlanAccess
	}
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 8193))
	if err == nil && len(raw) <= 8192 && json.Unmarshal(raw, &envelope) == nil {
		for _, class := range []string{envelope.Error.Code, envelope.Error.Type} {
			switch strings.ToLower(class) {
			case "insufficient_quota", "insufficient_user_quota", "quota_exhausted", "billing_hard_limit_reached":
				return errPlanQuota
			case "rate_limit_exceeded", "rate_limit_error", "too_many_requests":
				return errUpstreamRateLimit
			case "invalid_api_key", "permission_denied", "authentication_error":
				return errPlanAccess
			case "context_length_exceeded", "context_window_exceeded", "max_context_length_exceeded":
				return errPlanContext
			case "content_filter", "content_policy_violation", "safety_violation":
				return errPreEvidenceRefused
			}
		}
	}
	switch resp.StatusCode {
	case http.StatusTooManyRequests:
		return errUpstreamRateLimit
	case http.StatusBadGateway, http.StatusServiceUnavailable, http.StatusGatewayTimeout:
		return errPlanUnavailable
	default:
		return errors.New("model gateway rejected request")
	}
}
