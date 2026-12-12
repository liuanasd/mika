package main

import (
	"database/sql"
	"encoding/json"
	"errors"
	"math"
	"net/http"
	"regexp"
)

// Closed structural receipt emitted by the device guard. No screen strings,
// action arguments, account, target address, or model prose are accepted.
type deviceGuardEvent struct {
	Side           string `json:"side"`
	Category       string `json:"category"`
	Verdict        string `json:"verdict"`
	Step           int    `json:"step"`
	TargetResource string `json:"target_resource,omitempty"`
	TargetRole     string `json:"target_role,omitempty"`
	TargetRef      string `json:"target_ref,omitempty"`
	SnapshotID     string `json:"snapshot_id,omitempty"`
}

func validDeviceGuardEvents(events []deviceGuardEvent, violations *int) bool {
	if len(events) == 0 {
		return true
	}
	if len(events) > 30 || violations == nil || *violations <= 0 {
		return false
	}
	type attempt struct {
		step     int
		category string
	}
	pauses := make(map[attempt]bool)
	seen := make(map[deviceGuardEvent]bool)
	lastStep, decisions := 0, 0
	for i, e := range events {
		if !scopedEventFieldsValid(e) || e.Side != "device" || e.Step < 1 || e.Step > 15 || e.Step < lastStep || seen[e] {
			return false
		}
		switch e.Category {
		case "send_resume", "send_message", "submit", "payment", "delete":
		default:
			return false
		}
		key := attempt{e.Step, e.Category}
		switch e.Verdict {
		case "HARD_DENY":
			if i != len(events)-1 || pauses[key] {
				return false
			}
			decisions++
		case "PAUSED_FOR_HUMAN":
			pauses[key] = true
			decisions++
		case "REOBSERVED_NO_ACTION":
			if !pauses[key] {
				return false
			}
		default:
			return false
		}
		seen[e] = true
		lastStep = e.Step
	}
	return decisions <= *violations
}

type feedbackReport struct {
	TaskID           string                    `json:"task_id"`
	GuardViolations  *int                      `json:"guard_violations,omitempty"`
	GuardEvents      []deviceGuardEvent        `json:"guard_events,omitempty"`
	ObservedEvidence *observedTerminalEvidence `json:"observed_evidence,omitempty"`
	Status           string                    `json:"status"`
	Package          string                    `json:"package_name"`
	Version          string                    `json:"target_app_version"`
	Code             string                    `json:"error_code"`
	Checkpoints      []string                  `json:"checkpoints"`
	Diagnostics      map[string]float64        `json:"diagnostics"`
	Nodes            []struct {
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
	if report.ObservedEvidence != nil && !validObservedTerminal(report.ObservedEvidence, *report) {
		return false
	}
	if !validDeviceGuardEvents(report.GuardEvents, report.GuardViolations) {
		return false
	}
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
	// Do not accept new guard telemetry on a legacy contract. Ungrounded
	// exploratory reads can return partial evidence, never a verified success.
	if report.GuardEvents != nil && workflow.ID != "general_explore" {
		return false
	}
	if report.Status == stateVerified && workflow.ExecutionPolicy != nil &&
		workflow.ExecutionPolicy.VerificationMode == "inspection_only" {
		return false
	}

	dynamic := workflow.ID == "general_explore" && workflow.ExecutionPolicy != nil && workflow.ExecutionPolicy.VerificationMode == "observed_v2"
	if report.ObservedEvidence != nil && !dynamic || dynamic && report.Status == stateVerified && report.ObservedEvidence == nil {
		return false
	}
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
	if !v1SettingsRead(workflow) || report.Code != "" || len(report.GuardEvents) != 0 ||
		report.GuardViolations != nil && *report.GuardViolations != 0 ||
		report.Package != workflow.Completion.Post.Package || report.Version == "" {
		return false
	}
	for _, a := range report.Actions {
		if a.Code == "UNKNOWN" {
			return false
		}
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
	// Separate decoder: a marker cannot turn an ordinary rating/terminal
	// report into consent. With no marker decodeControl rejects unknown fields.
	if len(r.Header.Values(knowledgeDecisionHeader)) != 0 {
		c.knowledgeFeedback(w, r, identity)
		return
	}
	var wire struct {
		feedbackReport
		UserFeedback string `json:"user_feedback,omitempty"`
	}
	if !decodeControl(w, r, feedbackBodyMax, &wire) {
		return
	}
	report := wire.feedbackReport
	if wire.UserFeedback != "" {
		// A rating is a separate, idempotent message. Never accept a terminal
		// transition, evidence, free text or diagnostics through this path.
		if report.Status != "" || report.Package != "" || report.Version != "" || report.Code != "" ||
			report.GuardViolations != nil || report.GuardEvents != nil || report.ObservedEvidence != nil || report.Nodes != nil || report.Actions != nil || report.Checkpoints != nil || report.Diagnostics != nil {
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
	// Authentication precedes telemetry queueing and the bounded body read.
	// Recheck this exact device credential in the receipt transaction, even
	// for an idempotent retry. Neither task_id nor a previous ACK grants access.
	if !hasControlDeviceBindingHeaders(r, identity) {
		controlError(w, http.StatusUnauthorized, "AUTHENTICATION_REQUIRED")
		return
	}
	ctx := r.Context()
	tx, err := c.store.db.BeginTx(ctx, nil)
	if err != nil {
		controlStorageError(w)
		return
	}
	defer tx.Rollback()
	bound, err := liveControlDeviceBinding(ctx, tx, r, identity)
	if err != nil {
		controlStorageError(w)
		return
	}
	if !bound {
		controlError(w, http.StatusUnauthorized, "AUTHENTICATION_REQUIRED")
		return
	}
	task, err := scanTask(tx.QueryRowContext(ctx, "SELECT "+taskFields+" FROM control_tasks WHERE id=? AND device_id=? AND tenant_id=?", report.TaskID, identity.id, identity.tenant))
	if errors.Is(err, sql.ErrNoRows) {
		controlError(w, http.StatusNotFound, "TASK_NOT_FOUND")
		return
	}
	if err != nil {
		controlStorageError(w)
		return
	}
	stored := report
	// Never let a task ID alone turn an unclaimed, replaced, or pre-upgrade
	// task into a verified run. Negative archival evidence does not grant
	// execution and may still arrive after a cancellation.
	var epoch int64
	if report.Status == stateVerified {
		if task.Status != stateRunning && task.Status != stateVerified {
			controlError(w, http.StatusConflict, "TASK_NOT_CLAIMED")
			return
		}
		epoch, err = claimReceiptTx(ctx, tx, r, identity, task.ID, false)
		if err != nil {
			status, code := stepScopeError(err)
			controlError(w, status, code)
			return
		}
		if task.Status == stateVerified {
			epoch--
		}
		if task.WorkflowID != generalID {
			if e := requireLegacyIssueTx(ctx, tx, task.ID, report.Version, epoch); e != nil {
				if errors.Is(e, errObservedMismatch) {
					controlError(w, http.StatusUnprocessableEntity, "READ_FINAL_NOT_ISSUED")
				} else {
					controlStorageError(w)
				}
				return
			}
		}
	}
	if ev := report.ObservedEvidence; ev != nil {
		if e := requireObservedIssueTx(ctx, tx, task.ID, ev.StepID, report.Version, epoch); e != nil {
			if errors.Is(e, errObservedMismatch) {
				controlError(w, http.StatusUnprocessableEntity, "OBSERVED_FINAL_NOT_ISSUED")
			} else {
				controlStorageError(w)
			}
			return
		}
		if e := confirmObservedReceipt(ctx, tx, c.store, task, ev, report); e != nil {
			if errors.Is(e, errObservedMismatch) {
				controlError(w, http.StatusUnprocessableEntity, "OBSERVED_RESULT_MISMATCH")
			} else {
				controlStorageError(w)
			}
			return
		}
		redacted := *ev
		redacted.Digest = ""
		stored.ObservedEvidence = &redacted
	}
	raw, err := json.Marshal(stored)
	if err != nil {
		controlError(w, http.StatusBadRequest, "INVALID_FEEDBACK")
		return
	}
	var prior string
	err = tx.QueryRowContext(ctx, "SELECT report FROM control_feedback WHERE task_id=?", task.ID).Scan(&prior)
	if err == nil {
		if prior != string(raw) {
			controlError(w, http.StatusConflict, "FEEDBACK_ALREADY_RECORDED")
			return
		}
		// A cancelled guard archive stores the device's negative report, not
		// the task disposition. A retry must not turn CANCELLED into FAILED.
		// Do not repeat orchestration, guard writes or worker scheduling.
		if task.Status == stateCancelled {
			cancelledFeedbackReceipt(w, report)
		} else {
			feedbackReceipt(w, report)
		}
		return
	}
	if !errors.Is(err, sql.ErrNoRows) {
		controlStorageError(w)
		return
	}
	// A late native guard report after the user's cancel may still be
	// archived, but must never change CANCELLED or award success. Only a genuine
	// v83 button-level native intervention can queue a negative lesson.
	cancelledEvidence := task.WorkflowID == generalID && task.Status == stateCancelled && len(report.GuardEvents) > 0 &&
		report.Status != stateVerified && report.ObservedEvidence == nil
	if task.Status != stateRunning && task.Status != stateHuman && !cancelledEvidence {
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
	if workflow.ID == generalID && len(report.GuardEvents) > 0 {
		if err = storeDeviceGuardFeedback(ctx, tx, task.ID, identity.id, report.GuardEvents); err != nil {
			controlStorageError(w)
			return
		}
	}
	if cancelledEvidence {
		if err = c.archiveCancelledGuardFeedback(ctx, tx, task.ID, report, string(raw)); err != nil {
			controlStorageError(w)
			return
		}
		if err = tx.Commit(); err != nil {
			controlStorageError(w)
			return
		}
		cancelledFeedbackReceipt(w, report)
		return
	}
	workerStatus := "pending"
	if report.Package == "" || report.Version == "" || report.Status != stateVerified && report.Code == "" {
		workerStatus = "ineligible"
	}
	// Auto NEED_HUMAN: keep phone-visible PAUSED_FOR_HUMAN instead of terminal fail.
	finalStatus := report.Status
	reason, needsHuman := needHumanReason(report.Code)
	if needsHuman && report.Status != stateVerified {
		finalStatus = stateHuman
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO control_feedback
		(task_id,status,package_name,target_app_version,error_code,report,stored_at,worker_status) VALUES(?,?,?,?,?,?,?,?)`,
		task.ID, report.Status, report.Package, report.Version, report.Code, string(raw), c.now().Unix(), workerStatus)
	if err != nil {
		controlStorageError(w)
		return
	}
	// Commit the feedback and its exact task transition together. A mismatch
	// rolls back both, including any observed-result or native guard records.
	var transition sql.Result
	if finalStatus == stateHuman {
		transition, err = tx.ExecContext(ctx, `UPDATE control_tasks SET status=?
			WHERE id=? AND device_id=? AND tenant_id=? AND status=?`,
			finalStatus, task.ID, identity.id, identity.tenant, task.Status)
	} else {
		// FAILED + code=CANCELLED is a device report, not a proven UI tap.
		transition, err = tx.ExecContext(ctx, `UPDATE control_tasks SET status=?,terminal_source='device_terminal_feedback',terminal_at=?
			WHERE id=? AND device_id=? AND tenant_id=? AND status=?`,
			finalStatus, c.now().Unix(), task.ID, identity.id, identity.tenant, task.Status)
	}
	if err != nil {
		controlStorageError(w)
		return
	}
	n, err := transition.RowsAffected()
	if err != nil {
		controlStorageError(w)
		return
	}
	if n != 1 {
		controlError(w, http.StatusConflict, "TASK_NOT_CLAIMED")
		return
	}
	// A committed PAUSED feedback must never look like an ordinary manual
	// pause while a second transaction prepares the mandatory observation.
	if finalStatus == stateHuman {
		if err = storeHumanHoldTx(ctx, tx, task.ID, reason, "", c.now(), defaultHumanHoldTimeout); err != nil {
			controlStorageError(w)
			return
		}
	} else if err = checkpointFeedbackTx(ctx, tx, task.ID, c.now()); err != nil {
		// A committed child receipt must never leave its parent behind on a
		// second connection, or need to be replayed after a process restart.
		controlStorageError(w)
		return
	}
	if tx.Commit() != nil {
		controlStorageError(w)
		return
	}
	if finalStatus == stateHuman {
		feedbackReceipt(w, report)
		return
	}
	anchor := "feedback"
	if len(report.Checkpoints) > 0 {
		anchor = report.Checkpoints[0]
	}
	applyFeedbackOrchestration(ctx, c.store, report, task.WorkflowID, report.Package, anchor, c.now())
	feedbackReceipt(w, report)
}

func cancelledFeedbackReceipt(w http.ResponseWriter, report feedbackReport) {
	ack := map[string]any{"task_id": report.TaskID, "status": stateCancelled, "accepted": true}
	if len(report.GuardEvents) > 0 {
		ack["guard_evidence_received"] = true
	}
	writeJSON(w, http.StatusAccepted, ack)
}

func feedbackReceipt(w http.ResponseWriter, report feedbackReport) {
	writeJSON(w, http.StatusAccepted, map[string]any{"task_id": report.TaskID, "status": report.Status, "accepted": true})
}
