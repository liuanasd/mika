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

var (
	errParentPaused    = errors.New("parent dispatch unavailable")
	errParentBusy      = errors.New("parent device busy")
	errParentQuota     = errors.New("parent quota exhausted")
	errParentDuplicate = errors.New("parent request conflict")
)

type parentReceipt struct {
	ParentID     string `json:"parent_id"`
	ChildID      string `json:"child_task_id"`
	Status       string `json:"status"`
	Continuation string `json:"continuation"`
	replayed     bool
}

// Binding includes the exact original input and complete ordered plan. A
// checkpoint inspection re-derives it from the database without sending
// the goal, prompt, operator credential or device fingerprint back out.
func parentRequestDigest(tenantID, deviceID, workflowID, requestID, input string, slots []string) (string, error) {
	wire, err := json.Marshal([]any{"parent-first-v1", tenantID, deviceID, workflowID, requestID, input, slots})
	if err != nil {
		return "", err
	}
	return digest(string(wire)), nil
}

// A v1 owner request authorizes the first named task only. Generic slot names
// are not instructions or grants to run the same task again with empty input.
func createParentWithFirstChild(ctx context.Context, store *controlStore, tenantID, deviceID, workflowID, requestID, input string, slots []string, now time.Time) (parentReceipt, error) {
	var result parentReceipt
	if !validTenantID(tenantID) || tenantID != strings.TrimSpace(tenantID) || workflowID == generalID {
		return result, sql.ErrNoRows
	}
	if err := validParentSlots(slots); err != nil {
		return result, err
	}
	tx, err := store.db.BeginTx(ctx, nil)
	if err != nil {
		return result, err
	}
	defer tx.Rollback()
	// Scope is established by the current device/user binding, never the
	// tenant supplied by the owner in isolation. No expiry of another task
	// here: a timed-out lease is not evidence about the prior native action.
	var quota, used int
	var paused bool
	err = tx.QueryRowContext(ctx, `SELECT u.daily_quota,
		(SELECT COUNT(*) FROM control_tasks WHERE device_id=d.id AND quota_day=?),
		COALESCE((SELECT lower(value) FROM control_settings WHERE key=?),'0') NOT IN ('0','false')
		FROM control_devices d JOIN control_users u ON u.id=d.user_id AND u.tenant_id=d.tenant_id
		WHERE d.id=? AND d.tenant_id=? AND d.revoked=0`, store.quotaDay(now), settingDispatchPaused, deviceID, tenantID).
		Scan(&quota, &used, &paused)
	if err != nil {
		return result, err
	}
	reqHash, err := parentRequestDigest(tenantID, deviceID, workflowID, requestID, input, slots)
	if err != nil {
		return result, err
	}
	result.Continuation = "NONE"
	if len(slots) > 1 {
		result.Continuation = "FRESH_STAGE_AUTHORITY_REQUIRED"
	}
	var previousHash string
	err = tx.QueryRowContext(ctx, `SELECT t.request_hash,t.id,COALESCE(p.id,''),COALESCE(p.status,'')
		FROM control_tasks t
		LEFT JOIN control_parent_children c ON c.child_task_id=t.id AND c.slot_index=0
		LEFT JOIN control_parent_tasks p ON p.id=c.parent_id AND p.device_id=t.device_id
			AND p.tenant_id=t.tenant_id AND p.workflow_id=t.workflow_id
			AND (SELECT COUNT(*) FROM control_parent_children WHERE child_task_id=t.id)=1
		WHERE t.device_id=? AND t.tenant_id=? AND t.request_id=?`, deviceID, tenantID, requestID).
		Scan(&previousHash, &result.ChildID, &result.ParentID, &result.Status)
	if err == nil {
		if previousHash != reqHash || result.ParentID == "" {
			return parentReceipt{}, errParentDuplicate
		}
		result.replayed = true
		return result, nil
	}
	if !errors.Is(err, sql.ErrNoRows) {
		return result, err
	}
	if paused {
		return result, errParentPaused
	}
	var busy bool
	if err = tx.QueryRowContext(ctx, `SELECT EXISTS (SELECT 1 FROM control_tasks
		WHERE device_id=? AND status IN ('QUEUED','RUNNING','PAUSED_FOR_HUMAN'))`, deviceID).Scan(&busy); err != nil {
		return result, err
	}
	if busy {
		return result, errParentBusy
	}
	if used >= quota {
		return result, errParentQuota
	}
	var version int
	var encrypted []byte
	err = tx.QueryRowContext(ctx, "SELECT version,contract FROM control_workflows WHERE id=? AND active=1 AND candidate_id IS NULL", workflowID).Scan(&version, &encrypted)
	if err != nil {
		return result, err
	}
	contract, err := store.unprotect(workflowID, version, encrypted)
	if err != nil {
		return result, err
	}
	if contract.ID != workflowID || contract.Version != version || !v1SettingsRead(contract) || !validWorkflow(&contract) {
		return result, sql.ErrNoRows
	}
	result.ParentID = newOrchestrationID("par_")
	result.ChildID = "task_" + secret()[:25]
	result.Status = stateRunning
	if _, err = tx.ExecContext(ctx, `INSERT INTO control_parent_tasks(id,device_id,workflow_id,status,session_vars,created_at,updated_at,tenant_id)
		VALUES(?,?,?,'RUNNING','{}',?,?,?)`, result.ParentID, deviceID, workflowID, now.Unix(), now.Unix(), tenantID); err != nil {
		return result, err
	}
	if _, err = tx.ExecContext(ctx, `INSERT INTO control_tasks
		(id,device_id,request_id,request_hash,workflow_id,workflow_version,input,status,created_at,quota_day,tenant_id)
		VALUES(?,?,?,?,?,?,?,?,?,?,?)`,
		result.ChildID, deviceID, requestID, reqHash, workflowID, version, input, stateQueued, now.Unix(), store.quotaDay(now), tenantID); err != nil {
		return result, err
	}
	for i, kind := range slots {
		var childID any
		status := "PENDING"
		if i == 0 {
			childID, status = result.ChildID, stateQueued
		}
		if _, err = tx.ExecContext(ctx, `INSERT INTO control_parent_children(parent_id,slot_index,slot_kind,child_task_id,status)
			VALUES(?,?,?,?,?)`, result.ParentID, i, kind, childID, status); err != nil {
			return result, err
		}
	}
	return result, tx.Commit()
}

type parentCommand struct {
	Operation  json.RawMessage `json:"operation"`
	ParentID   string          `json:"parent_id"`
	DeviceID   string          `json:"device_id"`
	WorkflowID string          `json:"workflow_id"`
	RequestID  string          `json:"request_id"`
	Input      string          `json:"input"`
	Slots      []string        `json:"slots"`
	TenantID   string          `json:"tenant_id"`
}

func (c *controlPlane) createParentTaskHTTP(w http.ResponseWriter, r *http.Request) {
	var input parentCommand
	if !decodeControl(w, r, 8192, &input) {
		return
	}
	if !workflowIDPattern.MatchString(input.DeviceID) || !workflowIDPattern.MatchString(input.WorkflowID) ||
		!workflowIDPattern.MatchString(input.RequestID) || !boundedText(input.Input, 1200) {
		controlError(w, http.StatusBadRequest, "INVALID_PARENT_REQUEST")
		return
	}
	if !validTenantID(input.TenantID) || strings.TrimSpace(input.TenantID) != input.TenantID {
		controlError(w, http.StatusBadRequest, "INVALID_PARENT_TENANT")
		return
	}
	// This endpoint is owner-only. A recovery operation (including an
	// explicitly null or unknown operation) must never fall through to create.
	if input.Operation != nil || input.ParentID != "" {
		c.inspectParentHTTP(w, r, input)
		return
	}
	if err := validParentSlots(input.Slots); err != nil {
		controlError(w, http.StatusBadRequest, "INVALID_PARENT_SLOTS")
		return
	}
	receipt, err := createParentWithFirstChild(r.Context(), c.store, input.TenantID, input.DeviceID, input.WorkflowID, input.RequestID, input.Input, input.Slots, c.now())
	switch {
	case errors.Is(err, errParentPaused):
		controlError(w, http.StatusServiceUnavailable, "DISPATCH_PAUSED")
	case errors.Is(err, errParentBusy):
		controlError(w, http.StatusConflict, "DEVICE_BUSY")
	case errors.Is(err, errParentQuota):
		controlError(w, http.StatusTooManyRequests, "DAILY_QUOTA_EXHAUSTED")
	case errors.Is(err, errParentDuplicate):
		controlError(w, http.StatusConflict, "REQUEST_ID_CONFLICT")
	case errors.Is(err, sql.ErrNoRows):
		controlError(w, http.StatusNotFound, "PARENT_SCOPE_NOT_AVAILABLE")
	case err != nil:
		controlStorageError(w)
	case receipt.replayed:
		writeJSON(w, http.StatusOK, receipt)
	default:
		writeJSON(w, http.StatusCreated, receipt)
	}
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

// The legacy tenant store is not an opt-in for learning. It must never
// fall back to the shared default tenant if a binding disappears.
func (c *controlPlane) boundL3Tx(w http.ResponseWriter, r *http.Request, identity controlIdentity) *sql.Tx {
	if !validTenantID(identity.tenant) || !hasControlDeviceBindingHeaders(r, identity) {
		controlError(w, http.StatusUnauthorized, "AUTHENTICATION_REQUIRED")
		return nil
	}
	tx, err := c.store.db.BeginTx(r.Context(), nil)
	if err != nil {
		controlStorageError(w)
		return nil
	}
	bound, err := liveControlDeviceBinding(r.Context(), tx, r, identity)
	if err != nil || !bound {
		_ = tx.Rollback()
		if err != nil {
			controlStorageError(w)
		} else {
			controlError(w, http.StatusUnauthorized, "AUTHENTICATION_REQUIRED")
		}
		return nil
	}
	return tx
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
	tx := c.boundL3Tx(w, r, identity)
	if tx == nil {
		return
	}
	defer tx.Rollback()
	tenant := identity.tenant
	now := c.now().Unix()
	id := newOrchestrationID("l3_")
	_, err := tx.ExecContext(r.Context(), `INSERT INTO l3_tenant_memories(id,tenant_id,memory_key,memory_value,created_at,updated_at)
 VALUES(?,?,?,?,?,?)
 ON CONFLICT(tenant_id,memory_key) DO UPDATE SET memory_value=excluded.memory_value, updated_at=excluded.updated_at`,
		id, tenant, input.Key, string(input.Value), now, now)
	if err != nil || tx.Commit() != nil {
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
	tx := c.boundL3Tx(w, r, identity)
	if tx == nil {
		return
	}
	defer tx.Rollback()
	tenant := identity.tenant
	var value string
	err := tx.QueryRowContext(r.Context(), `SELECT memory_value FROM l3_tenant_memories WHERE tenant_id=? AND memory_key=?`,
		tenant, key).Scan(&value)
	if errors.Is(err, sql.ErrNoRows) {
		controlError(w, http.StatusNotFound, "L3_NOT_FOUND")
		return
	}
	if err != nil || tx.Commit() != nil {
		controlStorageError(w)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"tenant_id": tenant, "memory_key": key, "memory_value": json.RawMessage(value)})
}

// applyFeedbackOrchestration handles only terminal feedback after commit.
// NEED_HUMAN is recorded atomically by the authenticated feedback writer.
func applyFeedbackOrchestration(ctx context.Context, store *controlStore, report feedbackReport, workflowID, app, anchor string, now time.Time) {
	if report.Status != stateFailed && report.Status != stateFalse && report.Status != statePartial && report.Status != stateVerified {
		return
	}
	// Legacy checkpoints cannot identify a general_explore task key, a
	// global rule grant or a specific inferred page. Never use fallback
	// "feedback" text to change another task's rule health.
	if workflowID == generalID || app == "" || report.Version == "" || len(report.Checkpoints) == 0 || anchor != report.Checkpoints[0] {
		return
	}
	threshold := driftFailureThreshold(ctx, store.db)
	tx, err := store.db.BeginTx(ctx, nil)
	if err != nil {
		return
	}
	defer tx.Rollback()
	var tenant string
	err = tx.QueryRowContext(ctx, `SELECT t.tenant_id FROM control_tasks t
		JOIN control_feedback f ON f.task_id=t.id AND f.status=t.status
		JOIN control_devices d ON d.id=t.device_id AND d.tenant_id=t.tenant_id AND d.revoked=0
		JOIN control_users u ON u.id=d.user_id AND u.tenant_id=t.tenant_id
		WHERE t.id=? AND t.status=? AND t.terminal_source='device_terminal_feedback'
			AND t.workflow_id=? AND f.package_name=?`, report.TaskID, report.Status, workflowID, app).Scan(&tenant)
	if err != nil || !validTenantID(tenant) {
		return
	}
	// Health is best-effort and separate from a committed device receipt.
	// On ambiguous scope or overflow, abandon the whole update. Never hold
	// a read cursor while opening another connection to this single DB.
	for _, table := range []string{"error_taxonomy", "exception_playbooks", "golden_trajectories"} {
		// M4's current grants/reviews are mandatory even for demotion.
		// If the views or a grant are missing, no history is mutated.
		rows, err := tx.QueryContext(ctx, `SELECT r.id FROM `+table+` r
			WHERE r.tenant_id=? AND r.workflow_id=? AND r.app_package=? AND r.page_anchor=?
				AND r.status IN ('active','canary') AND EXISTS (
					SELECT 1 FROM control_knowledge_live_reviews a
					JOIN control_knowledge_current_consent g ON g.task_id=? AND g.purpose='private_reuse'
						AND g.app_version=? AND g.app_version=a.app_version AND g.user_id=a.user_id AND g.device_id=a.device_id
						AND g.task_key=a.task_key AND g.workflow_id=a.workflow_id AND g.workflow_version=a.base_version
						AND g.app_package=a.app_package AND g.tenant_id=a.tenant_id
					WHERE a.asset_type=? AND a.asset_id=r.id AND a.candidate_id=r.source_cand_id
						AND a.asset_version=r.version AND a.stage=r.status AND a.reviewed_at=r.approved_at
						AND a.workflow_id=r.workflow_id AND a.page_anchor=r.page_anchor
						AND a.app_package=r.app_package AND a.tenant_id=r.tenant_id
				) LIMIT 9`, tenant, workflowID, app, anchor, report.TaskID, report.Version, table)
		if err != nil {
			return
		}
		var ids []string
		for rows.Next() {
			var id string
			if rows.Scan(&id) != nil {
				rows.Close()
				return
			}
			ids = append(ids, id)
		}
		if rows.Close() != nil || rows.Err() != nil || len(ids) > 8 {
			return
		}
		for _, id := range ids {
			if report.Status == stateVerified {
				err = recordRuleSuccess(ctx, tx, table, id, now)
			} else {
				_, err = recordRuleFailureTx(ctx, tx, table, id, workflowID, app, anchor, threshold, now)
			}
			if err != nil {
				return
			}
		}
	}
	_ = tx.Commit()
}
