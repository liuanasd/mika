package main

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"
	"time"
)

const (
	stateQueued   = "QUEUED"
	stateRunning  = "RUNNING"
	stateHuman    = "PAUSED_FOR_HUMAN"
	stateVerified = "VERIFIED_DONE"
	statePartial  = "PARTIAL_DONE"
	stateFalse    = "FALSE_DONE"
	stateScope    = "OUT_OF_SCOPE"
	stateFailed   = "FAILED"
)

type controlTask struct {
	ID              string `json:"task_id"`
	Status          string `json:"status"`
	WorkflowID      string `json:"workflow_id"`
	WorkflowVersion int    `json:"workflow_version"`
	input           string
	requestHash     string
	claimedAt       sql.NullInt64
}

const taskFields = "id,status,workflow_id,workflow_version,input,request_hash,claimed_at"

func scanTask(row *sql.Row) (controlTask, error) {
	var task controlTask
	err := row.Scan(&task.ID, &task.Status, &task.WorkflowID, &task.WorkflowVersion, &task.input, &task.requestHash, &task.claimedAt)
	return task, err
}

func controlStorageError(w http.ResponseWriter) {
	controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
}

type taskReceipt struct {
	controlTask
	Remaining int `json:"remaining_tasks"`
}

func expireQueued(ctx context.Context, tx *sql.Tx, id string, now time.Time) error {
	_, err := tx.ExecContext(ctx, `UPDATE control_tasks SET status='FAILED'
		WHERE device_id=? AND ((status='QUEUED' AND created_at<?) OR
		(status IN ('RUNNING','PAUSED_FOR_HUMAN') AND claimed_at<?))`, id, now.Add(-15*time.Minute).Unix(), now.Add(-32*time.Minute).Unix())
	return err
}

type taskRequest struct {
	WorkflowID string `json:"workflow_id"`
	RequestID  string `json:"request_id"`
	DeviceID   string `json:"device_id"`
	Input      string `json:"input"`
}

func (c *controlPlane) dispatchTask(w http.ResponseWriter, r *http.Request, identity controlIdentity) {
	var input taskRequest
	if !decodeControl(w, r, 8192, &input) {
		return
	}
	if !identity.owner && input.DeviceID == "" {
		input.DeviceID = identity.id
	}
	if !identity.owner && input.DeviceID != identity.id {
		controlError(w, http.StatusForbidden, "TASK_OWNER_REQUIRED")
		return
	}
	if !workflowIDPattern.MatchString(input.WorkflowID) || !workflowIDPattern.MatchString(input.RequestID) ||
		!workflowIDPattern.MatchString(input.DeviceID) || !boundedText(input.Input, 1200) {
		controlError(w, http.StatusBadRequest, "INVALID_TASK_REQUEST")
		return
	}
	c.storeDispatch(w, r.Context(), input, identity)
}

func (c *controlPlane) storeDispatch(w http.ResponseWriter, ctx context.Context, input taskRequest, identity controlIdentity) {
	now := c.now()
	if dispatchPaused(ctx, c.store.db) {
		controlError(w, http.StatusServiceUnavailable, "DISPATCH_PAUSED")
		return
	}
	tx, err := c.store.db.BeginTx(ctx, nil)
	if err != nil {
		controlStorageError(w)
		return
	}
	defer tx.Rollback()
	var quota int
	var tenantID string
	err = tx.QueryRowContext(ctx, `SELECT u.daily_quota, COALESCE(u.tenant_id,'default') FROM control_devices d
		JOIN control_users u ON u.id=d.user_id WHERE d.id=? AND d.revoked=0`, input.DeviceID).Scan(&quota, &tenantID)
	if errors.Is(err, sql.ErrNoRows) {
		controlError(w, http.StatusNotFound, "DEVICE_NOT_FOUND")
		return
	}
	if err != nil || expireQueued(ctx, tx, input.DeviceID, now) != nil {
		controlStorageError(w)
		return
	}
	remaining, err := c.remaining(ctx, tx, input.DeviceID, quota)
	if err != nil {
		controlStorageError(w)
		return
	}
	requestBytes, _ := json.Marshal(input)
	requestHash := digest(string(requestBytes))
	task, err := scanTask(tx.QueryRowContext(ctx, "SELECT "+taskFields+" FROM control_tasks WHERE device_id=? AND request_id=?", input.DeviceID, input.RequestID))
	if err == nil {
		if requestHash != task.requestHash {
			controlError(w, http.StatusConflict, "REQUEST_ID_CONFLICT")
		} else if tx.Commit() != nil {
			controlStorageError(w)
		} else {
			writeJSON(w, http.StatusOK, taskReceipt{task, remaining})
		}
		return
	}
	if !errors.Is(err, sql.ErrNoRows) {
		controlStorageError(w)
		return
	}
	var active bool
	err = tx.QueryRowContext(ctx, `SELECT EXISTS (SELECT 1 FROM control_tasks
		WHERE device_id=? AND status IN ('QUEUED','RUNNING','PAUSED_FOR_HUMAN'))`, input.DeviceID).Scan(&active)
	if err != nil {
		controlStorageError(w)
		return
	}
	if active {
		controlError(w, http.StatusConflict, "DEVICE_BUSY")
		return
	}
	if remaining == 0 {
		controlError(w, http.StatusTooManyRequests, "DAILY_QUOTA_EXHAUSTED")
		return
	}
	var version int
	var encrypted []byte
	err = tx.QueryRowContext(ctx, "SELECT version,contract FROM control_workflows WHERE id=? AND active=1", input.WorkflowID).Scan(&version, &encrypted)
	if errors.Is(err, sql.ErrNoRows) {
		controlError(w, http.StatusNotFound, "WORKFLOW_NOT_AVAILABLE")
		return
	}
	if err != nil {
		controlStorageError(w)
		return
	}
	// A stable cohort limits evaluation to roughly one device in ten. The named
	// workflow stays on its last active version for callers outside the cohort.
	cohort := sha256.Sum256([]byte(input.DeviceID + "\x00" + input.WorkflowID))
	if cohort[0] < 26 {
		var nextVersion int
		var nextEncrypted []byte
		err := tx.QueryRowContext(ctx, `SELECT w.version,w.contract FROM control_workflows w
			JOIN control_candidates p ON p.id=w.candidate_id AND p.status='canary'
			WHERE w.id=? AND w.previous_version=? ORDER BY w.version DESC LIMIT 1`, input.WorkflowID, version).Scan(&nextVersion, &nextEncrypted)
		if err == nil {
			version, encrypted = nextVersion, nextEncrypted
		} else if !errors.Is(err, sql.ErrNoRows) {
			controlStorageError(w)
			return
		}
	}
	contract, err := c.store.unprotect(input.WorkflowID, version, encrypted)
	if err != nil {
		controlStorageError(w)
		return
	}
	if !identity.owner && identity.version < contract.MinClient {
		controlError(w, http.StatusUpgradeRequired, "CLIENT_UPDATE_REQUIRED")
		return
	}
	if tenantID == "" {
		tenantID = "default"
	}
	task = controlTask{ID: "task_" + secret()[:25], Status: stateQueued, WorkflowID: contract.ID, WorkflowVersion: contract.Version}
	_, err = tx.ExecContext(ctx, `INSERT INTO control_tasks
		(id,device_id,request_id,request_hash,workflow_id,workflow_version,input,status,created_at,quota_day,tenant_id)
		VALUES(?,?,?,?,?,?,?,?,?,?,?)`, task.ID, input.DeviceID, input.RequestID, requestHash, task.WorkflowID,
		task.WorkflowVersion, input.Input, task.Status, now.Unix(), c.store.quotaDay(now), tenantID)
	if err != nil || tx.Commit() != nil {
		controlStorageError(w)
		return
	}
	writeJSON(w, http.StatusCreated, taskReceipt{task, remaining - 1})
}

func (c *controlPlane) claimTask(w http.ResponseWriter, r *http.Request, identity controlIdentity) {
	var input struct {
		RequestID string `json:"request_id"`
	}
	if !decodeControl(w, r, 1024, &input) {
		return
	}
	if !workflowIDPattern.MatchString(input.RequestID) {
		controlError(w, http.StatusBadRequest, "INVALID_CLAIM")
		return
	}
	ctx := r.Context()
	now := c.now()
	tx, err := c.store.db.BeginTx(ctx, nil)
	if err != nil {
		controlStorageError(w)
		return
	}
	defer tx.Rollback()
	if err := expireQueued(ctx, tx, identity.id, now); err != nil {
		controlStorageError(w)
		return
	}
	task, err := scanTask(tx.QueryRowContext(ctx, `SELECT `+taskFields+` FROM control_tasks WHERE device_id=?
		AND (status='QUEUED' OR (status='RUNNING' AND claim_id=?))`, identity.id, input.RequestID))
	if errors.Is(err, sql.ErrNoRows) {
		if tx.Commit() != nil {
			controlStorageError(w)
		} else {
			w.WriteHeader(http.StatusNoContent)
		}
		return
	}
	if err != nil {
		controlStorageError(w)
		return
	}
	var encrypted []byte
	if err := tx.QueryRowContext(ctx, "SELECT contract FROM control_workflows WHERE id=? AND version=?",
		task.WorkflowID, task.WorkflowVersion).Scan(&encrypted); err != nil {
		controlStorageError(w)
		return
	}
	contract, err := c.store.unprotect(task.WorkflowID, task.WorkflowVersion, encrypted)
	if err != nil {
		controlStorageError(w)
		return
	}
	if identity.version < contract.MinClient {
		controlError(w, http.StatusUpgradeRequired, "CLIENT_UPDATE_REQUIRED")
		return
	}
	if task.Status == stateQueued {
		if _, err = tx.ExecContext(ctx, "UPDATE control_tasks SET status='RUNNING',claimed_at=?,claim_id=? WHERE id=?",
			now.Unix(), input.RequestID, task.ID); err != nil {
			controlStorageError(w)
			return
		}
		task.Status = stateRunning
	}
	if tx.Commit() != nil {
		controlStorageError(w)
		return
	}
	writeJSON(w, http.StatusOK, struct {
		controlTask
		Input    string           `json:"input"`
		Workflow workflowContract `json:"workflow"`
	}{task, task.input, clientFacingContract(contract)})
}

func (c *controlPlane) changeTaskState(w http.ResponseWriter, r *http.Request, identity controlIdentity) {
	var input struct {
		TaskID string `json:"task_id"`
		Status string `json:"status"`
	}
	if !decodeControl(w, r, 2048, &input) {
		return
	}
	if !workflowIDPattern.MatchString(input.TaskID) || input.Status != stateRunning && input.Status != stateHuman {
		controlError(w, http.StatusBadRequest, "INVALID_TASK_STATE")
		return
	}
	ctx := r.Context()
	_, _ = circuitBreakExpiredHolds(ctx, c.store.db, c.now())
	var owner, cur string
	if err := c.store.db.QueryRowContext(ctx, `SELECT device_id,status FROM control_tasks WHERE id=?`, input.TaskID).Scan(&owner, &cur); err != nil {
		controlError(w, http.StatusConflict, "TASK_NOT_CLAIMED")
		return
	}
	if owner != identity.id || (cur != stateRunning && cur != stateHuman) {
		controlError(w, http.StatusConflict, "TASK_NOT_CLAIMED")
		return
	}
	if input.Status == stateRunning && cur == stateHuman {
		var openHold int
		_ = c.store.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM control_human_holds
 WHERE task_id=? AND resolved_at IS NULL AND circuit_broken=0`, input.TaskID).Scan(&openHold)
		if openHold > 0 {
			if err := resumeNeedHuman(ctx, c.store.db, input.TaskID, c.now()); err != nil {
				controlError(w, http.StatusConflict, "TASK_NOT_CLAIMED")
				return
			}
			writeJSON(w, http.StatusOK, map[string]string{"task_id": input.TaskID, "status": input.Status})
			return
		}
	}
	result, err := c.store.db.ExecContext(ctx, `UPDATE control_tasks SET status=?
		WHERE id=? AND device_id=? AND status IN ('RUNNING','PAUSED_FOR_HUMAN')`, input.Status, input.TaskID, identity.id)
	if err != nil {
		controlStorageError(w)
		return
	}
	if changed, _ := result.RowsAffected(); changed != 1 {
		controlError(w, http.StatusConflict, "TASK_NOT_CLAIMED")
		return
	}
	writeJSON(w, http.StatusOK, map[string]string{"task_id": input.TaskID, "status": input.Status})
}

func (c *controlPlane) taskStatus(w http.ResponseWriter, r *http.Request, identity controlIdentity) {
	taskID := r.URL.Query().Get("task_id")
	if !workflowIDPattern.MatchString(taskID) {
		controlError(w, http.StatusBadRequest, "INVALID_TASK_ID")
		return
	}
	task, err := scanTask(c.store.db.QueryRowContext(r.Context(), "SELECT "+taskFields+" FROM control_tasks WHERE id=? AND (? OR device_id=?)", taskID, identity.owner, identity.id))
	if errors.Is(err, sql.ErrNoRows) {
		controlError(w, http.StatusNotFound, "TASK_NOT_FOUND")
		return
	}
	if err != nil {
		controlStorageError(w)
		return
	}
	writeJSON(w, http.StatusOK, task)
}
