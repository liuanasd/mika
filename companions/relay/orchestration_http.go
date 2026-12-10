package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"time"
)

// createParentWithFirstChild creates a VPS parent, the first phone-visible child
// task, and attaches it to the first slot. Used by HTTP and acceptance.
func createParentWithFirstChild(ctx context.Context, store *controlStore, tenantID, deviceID, workflowID, requestID, input string, slots []string, now time.Time) (parentID, childID string, err error) {
	if tenantID == "" {
		tenantID = "default"
	}
	if !validTenantID(tenantID) && tenantID != "default" {
		return "", "", errors.New("invalid tenant")
	}
	if err = validParentSlots(slots); err != nil {
		return "", "", err
	}
	tx, err := store.db.BeginTx(ctx, nil)
	if err != nil {
		return "", "", err
	}
	defer tx.Rollback()
	var version int
	var encrypted []byte
	err = tx.QueryRowContext(ctx, "SELECT version,contract FROM control_workflows WHERE id=? AND active=1", workflowID).Scan(&version, &encrypted)
	if err != nil {
		return "", "", err
	}
	contract, err := store.unprotect(workflowID, version, encrypted)
	if err != nil {
		return "", "", err
	}
	parentID = newOrchestrationID("par_")
	if _, err = tx.ExecContext(ctx, `INSERT INTO control_parent_tasks(id,device_id,workflow_id,status,session_vars,created_at,updated_at,tenant_id)
 VALUES(?,?,?,'QUEUED','{}',?,?,?)`, parentID, deviceID, workflowID, now.Unix(), now.Unix(), tenantID); err != nil {
		return "", "", err
	}
	for i, kind := range slots {
		if _, err = tx.ExecContext(ctx, `INSERT INTO control_parent_children(parent_id,slot_index,slot_kind,status)
 VALUES(?,?,?,'PENDING')`, parentID, i, kind); err != nil {
			return "", "", err
		}
	}
	if err = expireQueued(ctx, tx, deviceID, now); err != nil {
		return "", "", err
	}
	var busy bool
	if err = tx.QueryRowContext(ctx, `SELECT EXISTS (SELECT 1 FROM control_tasks
 WHERE device_id=? AND status IN ('QUEUED','RUNNING','PAUSED_FOR_HUMAN'))`, deviceID).Scan(&busy); err != nil {
		return "", "", err
	}
	if busy {
		return "", "", errors.New("device busy")
	}
	childID = "task_" + secret()[:25]
	reqHash := digest(requestID + ":" + workflowID + ":child0")
	if _, err = tx.ExecContext(ctx, `INSERT INTO control_tasks
 (id,device_id,request_id,request_hash,workflow_id,workflow_version,input,status,created_at,quota_day,tenant_id)
 VALUES(?,?,?,?,?,?,?,?,?,?,?)`,
		childID, deviceID, requestID, reqHash, contract.ID, contract.Version, input, stateQueued, now.Unix(), store.quotaDay(now), tenantID); err != nil {
		return "", "", err
	}
	if _, err = tx.ExecContext(ctx, `UPDATE control_parent_children SET child_task_id=?, status='QUEUED' WHERE parent_id=? AND slot_index=0`,
		childID, parentID); err != nil {
		return "", "", err
	}
	if _, err = tx.ExecContext(ctx, `UPDATE control_parent_tasks SET status='RUNNING', updated_at=? WHERE id=?`, now.Unix(), parentID); err != nil {
		return "", "", err
	}
	if err = tx.Commit(); err != nil {
		return "", "", err
	}
	return parentID, childID, nil
}

// advanceParentAfterChild creates and queues the next PENDING child when the
// previous child verified-done and the parent is still RUNNING.
func advanceParentAfterChild(ctx context.Context, store *controlStore, childTaskID string, now time.Time) (nextChildID string, err error) {
	tx, err := store.db.BeginTx(ctx, nil)
	if err != nil {
		return "", err
	}
	defer tx.Rollback()
	var parentID, parentStatus, deviceID, workflowID, tenantID string
	err = tx.QueryRowContext(ctx, `SELECT p.id,p.status,p.device_id,p.workflow_id,p.tenant_id
 FROM control_parent_children c JOIN control_parent_tasks p ON p.id=c.parent_id
 WHERE c.child_task_id=?`, childTaskID).Scan(&parentID, &parentStatus, &deviceID, &workflowID, &tenantID)
	if errors.Is(err, sql.ErrNoRows) {
		return "", nil
	}
	if err != nil {
		return "", err
	}
	if parentStatus != "RUNNING" {
		return "", nil
	}
	var slotIndex int
	var slotKind string
	err = tx.QueryRowContext(ctx, `SELECT slot_index,slot_kind FROM control_parent_children
 WHERE parent_id=? AND status='PENDING' ORDER BY slot_index LIMIT 1`, parentID).Scan(&slotIndex, &slotKind)
	if errors.Is(err, sql.ErrNoRows) {
		return "", nil
	}
	if err != nil {
		return "", err
	}
	var version int
	err = tx.QueryRowContext(ctx, "SELECT version FROM control_workflows WHERE id=? AND active=1", workflowID).Scan(&version)
	if err != nil {
		return "", err
	}
	nextChildID = "task_" + secret()[:25]
	reqID := "child_" + slotKind + "_" + newOrchestrationID("")
	reqHash := digest(reqID)
	if _, err = tx.ExecContext(ctx, `INSERT INTO control_tasks
 (id,device_id,request_id,request_hash,workflow_id,workflow_version,input,status,created_at,quota_day,tenant_id)
 VALUES(?,?,?,?,?,?,?,?,?,?,?)`,
		nextChildID, deviceID, reqID, reqHash, workflowID, version, "{}", stateQueued, now.Unix(), store.quotaDay(now), tenantID); err != nil {
		return "", err
	}
	if _, err = tx.ExecContext(ctx, `UPDATE control_parent_children SET child_task_id=?, status='QUEUED' WHERE parent_id=? AND slot_index=?`,
		nextChildID, parentID, slotIndex); err != nil {
		return "", err
	}
	if err = tx.Commit(); err != nil {
		return "", err
	}
	return nextChildID, nil
}

func (c *controlPlane) createParentTaskHTTP(w http.ResponseWriter, r *http.Request) {
	var input struct {
		DeviceID   string   `json:"device_id"`
		WorkflowID string   `json:"workflow_id"`
		RequestID  string   `json:"request_id"`
		Input      string   `json:"input"`
		Slots      []string `json:"slots"`
		TenantID   string   `json:"tenant_id"`
	}
	if !decodeControl(w, r, 8192, &input) {
		return
	}
	if !workflowIDPattern.MatchString(input.DeviceID) || !workflowIDPattern.MatchString(input.WorkflowID) ||
		!workflowIDPattern.MatchString(input.RequestID) || !boundedText(input.Input, 1200) {
		controlError(w, http.StatusBadRequest, "INVALID_PARENT_REQUEST")
		return
	}
	if input.TenantID == "" {
		input.TenantID = "default"
	}
	if dispatchPaused(r.Context(), c.store.db) {
		controlError(w, http.StatusServiceUnavailable, "DISPATCH_PAUSED")
		return
	}
	parentID, childID, err := createParentWithFirstChild(r.Context(), c.store, input.TenantID, input.DeviceID, input.WorkflowID, input.RequestID, input.Input, input.Slots, c.now())
	if err != nil {
		if strings.Contains(err.Error(), "slot") || strings.Contains(err.Error(), "parent") {
			controlError(w, http.StatusBadRequest, "INVALID_PARENT_SLOTS")
			return
		}
		if strings.Contains(err.Error(), "device busy") {
			controlError(w, http.StatusConflict, "DEVICE_BUSY")
			return
		}
		if errors.Is(err, sql.ErrNoRows) {
			controlError(w, http.StatusNotFound, "WORKFLOW_NOT_AVAILABLE")
			return
		}
		controlStorageError(w)
		return
	}
	writeJSON(w, http.StatusCreated, map[string]any{
		"parent_id": parentID, "child_task_id": childID, "status": "RUNNING",
	})
}

func (c *controlPlane) setDispatchPauseHTTP(w http.ResponseWriter, r *http.Request) {
	var input struct {
		Paused bool `json:"paused"`
	}
	if !decodeControl(w, r, 1024, &input) {
		return
	}
	val := "0"
	if input.Paused {
		val = "1"
	}
	if err := setControlSetting(r.Context(), c.store.db, settingDispatchPaused, val); err != nil {
		controlStorageError(w)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"dispatch_paused": input.Paused})
}

func (c *controlPlane) putL3MemoryHTTP(w http.ResponseWriter, r *http.Request, identity controlIdentity) {
	var input struct {
		Key   string          `json:"memory_key"`
		Value json.RawMessage `json:"memory_value"`
	}
	if !decodeControl(w, r, 8192, &input) {
		return
	}
	if !workflowIDPattern.MatchString(input.Key) || !objectJSON(input.Value, 4096) {
		controlError(w, http.StatusBadRequest, "INVALID_L3_MEMORY")
		return
	}
	tenant := identity.tenant
	if tenant == "" {
		tenant = "default"
	}
	now := c.now().Unix()
	id := newOrchestrationID("l3_")
	_, err := c.store.db.ExecContext(r.Context(), `INSERT INTO l3_tenant_memories(id,tenant_id,memory_key,memory_value,created_at,updated_at)
 VALUES(?,?,?,?,?,?)
 ON CONFLICT(tenant_id,memory_key) DO UPDATE SET memory_value=excluded.memory_value, updated_at=excluded.updated_at`,
		id, tenant, input.Key, string(input.Value), now, now)
	if err != nil {
		controlStorageError(w)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"tenant_id": tenant, "memory_key": input.Key})
}

func (c *controlPlane) getL3MemoryHTTP(w http.ResponseWriter, r *http.Request, identity controlIdentity) {
	key := r.URL.Query().Get("memory_key")
	if !workflowIDPattern.MatchString(key) {
		controlError(w, http.StatusBadRequest, "INVALID_L3_MEMORY")
		return
	}
	tenant := identity.tenant
	if tenant == "" {
		tenant = "default"
	}
	var value string
	err := c.store.db.QueryRowContext(r.Context(), `SELECT memory_value FROM l3_tenant_memories WHERE tenant_id=? AND memory_key=?`,
		tenant, key).Scan(&value)
	if errors.Is(err, sql.ErrNoRows) {
		controlError(w, http.StatusNotFound, "L3_NOT_FOUND")
		return
	}
	if err != nil {
		controlStorageError(w)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"tenant_id": tenant, "memory_key": key, "memory_value": json.RawMessage(value)})
}

// applyFeedbackOrchestration runs after a feedback row is committed: NEED_HUMAN
// auto-suspend, parent advance, and drift demotion. Does not relax gates.
func applyFeedbackOrchestration(ctx context.Context, store *controlStore, report feedbackReport, workflowID, app, anchor string, now time.Time) {
	if reason, ok := needHumanReason(report.Code); ok && report.Status != stateVerified {
		_ = suspendNeedHuman(ctx, store.db, report.TaskID, reason, "", now, defaultHumanHoldTimeout)
		return
	}
	vars := sessionVars{}
	if report.Status == stateVerified {
		vars["last_verified_package"] = report.Package
	}
	_ = onChildTerminal(ctx, store.db, report.TaskID, report.Status, vars, now)
	if report.Status == stateVerified {
		_, _ = advanceParentAfterChild(ctx, store, report.TaskID, now)
	}
	if report.Status == stateFailed || report.Status == stateFalse || report.Status == statePartial {
		threshold := driftFailureThreshold(ctx, store.db)
		applyDriftOnFailure(ctx, store.db, workflowID, app, anchor, threshold, now)
	} else if report.Status == stateVerified {
		applyDriftOnSuccess(ctx, store.db, workflowID, app, anchor, now)
	}
}

func applyDriftOnFailure(ctx context.Context, db *sql.DB, workflowID, app, anchor string, threshold int, now time.Time) {
	tables := []string{"error_taxonomy", "exception_playbooks", "golden_trajectories"}
	for _, table := range tables {
		rows, err := db.QueryContext(ctx, `SELECT id FROM `+table+`
 WHERE workflow_id=? AND app_package=? AND page_anchor=? AND status IN ('active','canary')`,
			workflowID, app, anchor)
		if err != nil {
			continue
		}
		var ids []string
		for rows.Next() {
			var id string
			if rows.Scan(&id) == nil {
				ids = append(ids, id)
			}
		}
		rows.Close()
		for _, id := range ids {
			_, _ = recordRuleFailure(ctx, db, table, id, workflowID, app, anchor, threshold, now)
		}
	}
}

func applyDriftOnSuccess(ctx context.Context, db *sql.DB, workflowID, app, anchor string, now time.Time) {
	tables := []string{"error_taxonomy", "exception_playbooks", "golden_trajectories"}
	for _, table := range tables {
		rows, err := db.QueryContext(ctx, `SELECT id FROM `+table+`
 WHERE workflow_id=? AND app_package=? AND page_anchor=? AND status IN ('active','canary')`,
			workflowID, app, anchor)
		if err != nil {
			continue
		}
		// Collect IDs first, then write. Holding the SELECT cursor open while
		// recordRuleSuccess begins a write transaction deadlocks SQLite.
		var ids []string
		for rows.Next() {
			var id string
			if rows.Scan(&id) == nil {
				ids = append(ids, id)
			}
		}
		rows.Close()
		for _, id := range ids {
			_ = recordRuleSuccess(ctx, db, table, id, now)
		}
	}
}
