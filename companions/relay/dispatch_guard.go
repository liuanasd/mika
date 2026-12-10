package main

import (
	"encoding/json"
	"net/http"
	"strings"
)

// Use the paired phone's live task list as the source of truth, including tasks
// started through local entry points or before a relay reconnect.
func dispatchProbe(req frame) (overview, sameTask string) {
	if req.Method != http.MethodPost || req.Query != "" {
		return "", ""
	}
	var body struct {
		Goal   string          `json:"goal"`
		Method string          `json:"method"`
		ID     json.RawMessage `json:"id"`
		Params struct {
			Name string `json:"name"`
		} `json:"params"`
		AutoFix bool `json:"auto_fix"`
	}
	_ = json.Unmarshal(req.Body, &body)
	switch req.Path {
	case "/api/v1/control/tasks", "/api/v1/control/conversations":
		if strings.TrimSpace(body.Goal) != "" {
			return "/api/v1/control/overview", ""
		}
	case "/api/v1/tasks":
		if strings.TrimSpace(body.Goal) != "" {
			return "/api/v1/running", ""
		}
	case "/mcp":
		if body.Method == "tools/call" && len(body.ID) != 0 && body.Params.Name == "mika_run_task" {
			return "/api/v1/running", ""
		}
	default:
		rest, ok := strings.CutPrefix(req.Path, "/api/v1/control/tasks/")
		if !ok {
			break
		}
		taskID, action, ok := strings.Cut(rest, "/")
		if ok && validControlID(taskID) && (action == "resume" || action == "restart" || action == "accept" && body.AutoFix) {
			return "/api/v1/control/overview", taskID
		}
	}
	return "", ""
}

func deviceBusy(body []byte, sameTask string) (busy, valid bool) {
	var snapshot struct {
		Running []struct {
			TaskID string `json:"task_id"`
		} `json:"running"`
	}
	if err := json.Unmarshal(body, &snapshot); err != nil || snapshot.Running == nil {
		return false, false
	}
	for _, task := range snapshot.Running {
		if sameTask == "" || task.TaskID != sameTask {
			return true, true
		}
	}
	return false, true
}
