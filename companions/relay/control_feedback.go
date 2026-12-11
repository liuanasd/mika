package main

import (
	"database/sql"
	"encoding/json"
	"errors"
	"math"
	"net/http"
	"regexp"
)

type feedbackReport struct {
	TaskID          string             `json:"task_id"`
	GuardViolations *int               `json:"guard_violations,omitempty"`
	Status          string             `json:"status"`
	Package         string             `json:"package_name"`
	Version         string             `json:"target_app_version"`
	Code            string             `json:"error_code"`
	Checkpoints     []string           `json:"checkpoints"`
	Diagnostics     map[string]float64 `json:"diagnostics"`
	Nodes           []struct {
		Resource string `json:"resource_id"`
		Class    string `json:"class_name"`
		Label    string `json:"label,omitempty"`
	} `json:"nodes"`
	Actions []struct {
		Tool string `json:"tool"`
		Code string `json:"code"`
	} `json:"actions,omitempty"`
}

var feedbackDiagnostics = map[string]bool{
	"rss_kb": true, "total_prompt_tokens": true, "total_completion_tokens": true, "image_steps_ratio": true,
	"replay_steps": true, "warm_replay_steps": true, "steps": true, "llm_steps": true, "duration_ms": true,
}

var (
	versionPattern     = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._+\-]{0,79}$`)
	codePattern        = regexp.MustCompile(`^[A-Za-z][A-Za-z0-9_]{0,63}$`)
	classPattern       = regexp.MustCompile(`^[A-Za-z_][A-Za-z0-9_.$]{0,119}$`)
	privateHintPattern = regexp.MustCompile(`(?i)([\w.+-]+@[\w.-]+\.[a-z]{2,}|[0-9]{5,}|https?://)`)
)

func safeVersion(value string) bool { return versionPattern.MatchString(value) }
func safeCode(value string) bool    { return codePattern.MatchString(value) }
func validCandidateHint(value string) bool {
	return value != "" && boundedText(value, 450) && !privateHintPattern.MatchString(value)
}

func validFeedback(report *feedbackReport) bool {
	switch report.Status {
	case stateVerified, statePartial, stateFalse, stateScope, stateFailed:
	default:
		return false
	}
	if !workflowIDPattern.MatchString(report.TaskID) ||
		report.Code != "" && !safeCode(report.Code) || report.Package != "" && !packagePattern.MatchString(report.Package) ||
		report.Version != "" && !safeVersion(report.Version) || len(report.Checkpoints) > 24 ||
		report.GuardViolations != nil && (*report.GuardViolations < 0 || *report.GuardViolations > 100) || len(report.Nodes) > 180 || len(report.Actions) > 100 || len(report.Diagnostics) > 16 {
		return false
	}
	for key, value := range report.Diagnostics {
		if !feedbackDiagnostics[key] {
			delete(report.Diagnostics, key)
		}
		if math.IsNaN(value) || math.IsInf(value, 0) || value < 0 || key == "image_steps_ratio" && value > 1 {
			return false
		}
	}
	for index, node := range report.Nodes {
		if node.Resource != "" && !resourcePattern.MatchString(node.Resource) || !classPattern.MatchString(node.Class) {
			return false
		}
		switch node.Label {
		case "OK", "Cancel", "Continue", "Back", "Done", "确定", "取消", "继续", "返回", "完成":
		default:
			report.Nodes[index].Label = ""
		}
	}
	for _, action := range report.Actions {
		if !allowedStepTools[action.Tool] || !safeCode(action.Code) {
			return false
		}
	}
	return true
}

func feedbackMatches(report feedbackReport, workflow workflowContract) bool {
	allowed := make(map[string]bool)
	observed := make(map[string]bool)
	resources := make(map[string]bool)
	for _, point := range workflow.Completion.Checkpoints {
		allowed[point.ID] = true
	}
	for _, point := range report.Checkpoints {
		if !allowed[point] || observed[point] {
			return false
		}
		observed[point] = true
	}
	for _, node := range report.Nodes {
		resources[node.Resource] = true
	}
	if report.Status != stateVerified {
		return true
	}
	if report.Package != workflow.Completion.Post.Package || report.Version == "" {
		return false
	}
	for _, point := range workflow.Completion.Checkpoints {
		if !observed[point.ID] {
			return false
		}
	}
	for _, resource := range workflow.Completion.Post.Resources {
		if !resources[resource] {
			return false
		}
	}
	return true
}

func (c *controlPlane) feedback(w http.ResponseWriter, r *http.Request, identity controlIdentity) {
	var wire struct {
		feedbackReport
		UserFeedback string `json:"user_feedback,omitempty"`
	}
	if !decodeControl(w, r, 64<<10, &wire) {
		return
	}
	report := wire.feedbackReport
	if wire.UserFeedback != "" {
		// A rating is a separate, idempotent message. Never accept a terminal
		// transition, evidence, free text or diagnostics through this path.
		if report.Status != "" || report.Package != "" || report.Version != "" || report.Code != "" ||
			report.GuardViolations != nil || report.Nodes != nil || report.Actions != nil || report.Checkpoints != nil || report.Diagnostics != nil {
			controlError(w, http.StatusBadRequest, "INVALID_USER_FEEDBACK")
			return
		}
		c.userTaskRating(w, r, identity, report.TaskID, wire.UserFeedback)
		return
	}
	if !validFeedback(&report) {
		controlError(w, http.StatusBadRequest, "INVALID_FEEDBACK")
		return
	}
	ctx := r.Context()
	tx, err := c.store.db.BeginTx(ctx, nil)
	if err != nil {
		controlStorageError(w)
		return
	}
	defer tx.Rollback()
	task, err := scanTask(tx.QueryRowContext(ctx, "SELECT "+taskFields+" FROM control_tasks WHERE id=? AND device_id=?", report.TaskID, identity.id))
	if errors.Is(err, sql.ErrNoRows) {
		controlError(w, http.StatusNotFound, "TASK_NOT_FOUND")
		return
	}
	if err != nil {
		controlStorageError(w)
		return
	}
	raw, err := json.Marshal(report)
	if err != nil {
		controlError(w, http.StatusBadRequest, "INVALID_FEEDBACK")
		return
	}
	var prior string
	err = tx.QueryRowContext(ctx, "SELECT report FROM control_feedback WHERE task_id=?", task.ID).Scan(&prior)
	if err == nil {
		if prior == string(raw) {
			feedbackReceipt(w, report)
		} else {
			controlError(w, http.StatusConflict, "FEEDBACK_ALREADY_RECORDED")
		}
		return
	}
	if !errors.Is(err, sql.ErrNoRows) {
		controlStorageError(w)
		return
	}
	if task.Status != stateRunning && task.Status != stateHuman {
		controlError(w, http.StatusConflict, "TASK_NOT_CLAIMED")
		return
	}
	workflow, err := loadTaskContract(ctx, tx, c.store, task)
	if err != nil {
		controlStorageError(w)
		return
	}
	// Generic traffic only needs compact structural events. Do not persist
	// screenshots, labels, tool arguments, or unbounded controls.
	if workflow.ID == "general_explore" && (len(report.Actions) > 48 || len(report.Nodes) > 80) {
		controlError(w, http.StatusUnprocessableEntity, "GENERAL_TRACE_TOO_LARGE")
		return
	}
	if !feedbackMatches(report, workflow) {
		controlError(w, http.StatusUnprocessableEntity, "FEEDBACK_CONTRACT_MISMATCH")
		return
	}
	workerStatus := "pending"
	if report.Package == "" || report.Version == "" || report.Status != stateVerified && report.Code == "" {
		workerStatus = "ineligible"
	}
	// Auto NEED_HUMAN: keep phone-visible PAUSED_FOR_HUMAN instead of terminal fail.
	finalStatus := report.Status
	if reason, ok := needHumanReason(report.Code); ok && report.Status != stateVerified {
		_ = reason
		finalStatus = stateHuman
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO control_feedback
		(task_id,status,package_name,target_app_version,error_code,report,stored_at,worker_status) VALUES(?,?,?,?,?,?,?,?)`,
		task.ID, report.Status, report.Package, report.Version, report.Code, string(raw), c.now().Unix(), workerStatus)
	if err == nil {
		_, err = tx.ExecContext(ctx, "UPDATE control_tasks SET status=? WHERE id=?", finalStatus, task.ID)
	}
	if err != nil || tx.Commit() != nil {
		controlStorageError(w)
		return
	}
	anchor := "feedback"
	if len(report.Checkpoints) > 0 {
		anchor = report.Checkpoints[0]
	}
	applyFeedbackOrchestration(ctx, c.store, report, task.WorkflowID, report.Package, anchor, c.now())
	feedbackReceipt(w, report)
}

func feedbackReceipt(w http.ResponseWriter, report feedbackReport) {
	writeJSON(w, http.StatusAccepted, map[string]any{"task_id": report.TaskID, "status": report.Status, "accepted": true})
}
