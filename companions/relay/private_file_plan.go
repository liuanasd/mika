package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"time"
)

const privatePlanPilot = "private_file_plan_v1"

var privatePlanSlot = make(chan struct{}, 1)

// This endpoint proposes an effect. It never queues a phone task, accepts a
// filename or file contents, grants rights, or reports that a write happened.
func (c *controlPlane) planPrivateFile(w http.ResponseWriter, r *http.Request, id controlIdentity, in taskRequest) {
	if id.owner || !id.general || id.version < 83 || id.tenant != "mika-dev-iqoo" {
		controlError(w, http.StatusForbidden, "FILE_PLANNER_UNAVAILABLE")
		return
	}
	if in.PlanKind != privatePlanPilot || !workflowIDPattern.MatchString(in.RequestID) ||
		in.Input != "" || in.DeviceID != "" || in.WorkflowID != "" || in.Forbidden != nil {
		controlError(w, http.StatusBadRequest, "INVALID_FILE_PLAN_REQUEST")
		return
	}
	if dispatchPaused(r.Context(), c.store.db) || c.upstream == nil {
		controlError(w, http.StatusServiceUnavailable, "FILE_PLANNER_UNAVAILABLE")
		return
	}
	if c.limit("file-plan:"+id.id, 6, time.Minute) {
		controlError(w, http.StatusTooManyRequests, "RATE_LIMITED")
		return
	}
	select {
	case privatePlanSlot <- struct{}{}:
		defer func() { <-privatePlanSlot }()
	default:
		controlError(w, http.StatusServiceUnavailable, "FILE_PLANNER_BUSY")
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 17*time.Second)
	defer cancel()
	result, err := c.upstream.chat(ctx, modelRequest{
		Model: defaults3A.Planner, MaxTokens: 96,
		Messages: []modelMessage{
			stringMessage("system", "Plan a reversible on-device private document task. Return one JSON object only, no Markdown. For a request to create a new document without overwriting and independently verify exact content, output {\"action\":\"create_and_verify\"}. If this is not appropriate, output {\"action\":\"refuse\"}. You cannot choose a path, contents, recipient, credentials, commands or permissions."),
			stringMessage("user", "Create a new plain text document in the app's private workspace, never overwrite an existing object, and read back the bytes to verify."),
		},
	})
	if err != nil {
		if errors.Is(err, errUpstreamRateLimit) {
			controlError(w, http.StatusTooManyRequests, "RATE_LIMITED")
		} else {
			controlError(w, http.StatusBadGateway, "FILE_PLANNER_FAILED")
		}
		return
	}
	var value string
	msg := result.Choices[0].Message
	if len(msg.ToolCalls) != 0 || json.Unmarshal(msg.Content, &value) != nil {
		controlError(w, http.StatusBadGateway, "FILE_PLAN_INVALID")
		return
	}
	var plan map[string]string
	if len(value) > 128 || json.Unmarshal([]byte(strings.TrimSpace(value)), &plan) != nil ||
		len(plan) != 1 || plan["action"] != "create_and_verify" {
		controlError(w, http.StatusUnprocessableEntity, "FILE_PLAN_REJECTED")
		return
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusOK, map[string]string{
		"request_id": in.RequestID, "plan_kind": privatePlanPilot, "action": "create_and_verify",
	})
}
