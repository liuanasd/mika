package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"log"
	"net/http"
	"slices"
	"time"
)

const (
	stateQueued    = "QUEUED"
	stateRunning   = "RUNNING"
	stateHuman     = "PAUSED_FOR_HUMAN"
	stateVerified  = "VERIFIED_DONE"
	statePartial   = "PARTIAL_DONE"
	stateFalse     = "FALSE_DONE"
	stateScope     = "OUT_OF_SCOPE"
	stateFailed    = "FAILED"
	stateCancelled = "CANCELLED"
)

// The v1 mobile path has no per-action lease attestation. Only the existing
// single-package Settings read may run. Neither a capability header nor a
// reviewed package row can elevate a v1 caller into scoped or v2 execution.
func v1SettingsRead(c workflowContract) bool {
	if c.Version < 1 || c.Pre.TargetPackage != settingsPkg || c.Completion.Post.Package != settingsPkg ||
		len(c.Scope.AllowedPackages) != 1 || c.Scope.AllowedPackages[0] != settingsPkg {
		return false
	}
	if c.ID != generalID {
		return c.ExecutionPolicy == nil
	}
	p := c.ExecutionPolicy
	return p != nil && p.Profile == "settings_readonly_v1" && p.VerificationMode == "observed_v2"
}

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
	Unlimited bool `json:"unlimited"`
}

const expireQueuedSQL = `UPDATE control_tasks SET status='FAILED',
		terminal_source=CASE WHEN status='QUEUED' THEN 'relay_queue_expiry' ELSE 'relay_claim_expiry' END, terminal_at=?
		WHERE device_id=? AND ((status='QUEUED' AND created_at<?) OR
		(status IN ('RUNNING','PAUSED_FOR_HUMAN') AND claimed_at<?
		 AND NOT EXISTS(SELECT 1 FROM control_plan_v2_checkpoint d
		   WHERE d.task_id=control_tasks.id AND d.expires_at>unixepoch())))`

func expireQueued(ctx context.Context, tx *sql.Tx, id string, now time.Time) error {
	_, err := tx.ExecContext(ctx, expireQueuedSQL, now.Unix(), id, now.Add(-15*time.Minute).Unix(), now.Add(-32*time.Minute).Unix())
	return err
}

// A checkpoint proves progress, not presence. A claim whose device stopped
// reporting steps ends with the reporting window instead of the session, so a
// killed app cannot hold its device. Every planned step writes a control_steps
// row when it starts, and one step is bounded well below this window.
const deviceSilenceWindow = 10 * time.Minute

const expireSilentSQL = `UPDATE control_tasks SET status='FAILED',terminal_source='relay_claim_expiry',terminal_at=?
		WHERE status='RUNNING' AND claimed_at<?
		AND NOT EXISTS(SELECT 1 FROM control_steps s WHERE s.task_id=control_tasks.id AND s.started_at>?)`

func expireSilent(ctx context.Context, db *sql.DB, now time.Time) error {
	silent := now.Add(-deviceSilenceWindow).Unix()
	_, err := db.ExecContext(ctx, expireSilentSQL, now.Unix(), silent, silent)
	return err
}

// reapDeviceLocks closes expired holds and silent claims on a timer, so a lock
// is never released only because a later request happened to arrive.
func (c *controlPlane) reapDeviceLocks(ctx context.Context) {
	ticker := time.NewTicker(30 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			rctx, cancel := context.WithTimeout(ctx, 5*time.Second)
			now := c.now()
			if n, err := reapDeviceLocksWithAudit(rctx, c.store.db, now); err != nil {
				log.Printf("mika-relay: reapDeviceLocks storage error (reaped=%d): %v", n, err)
			}
			cancel()
		}
	}
}

type taskRequest struct {
	dashboardEntry bool     // derived from an authenticated handset dispatch only; not decoded from JSON
	WorkflowID     string   `json:"workflow_id"`
	RequestID      string   `json:"request_id"`
	DeviceID       string   `json:"device_id"`
	Input          string   `json:"input"`
	Forbidden      []string `json:"forbidden_actions,omitempty"`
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
	if (input.WorkflowID != "" && input.Forbidden != nil) || (input.WorkflowID != "" && !workflowIDPattern.MatchString(input.WorkflowID)) || input.WorkflowID == generalID || (input.WorkflowID == "" && input.Input == "") || !workflowIDPattern.MatchString(input.RequestID) ||
		!workflowIDPattern.MatchString(input.DeviceID) || !boundedText(input.Input, 1200) {
		controlError(w, http.StatusBadRequest, "INVALID_TASK_REQUEST")
		return
	}
	if input.WorkflowID == "" && !checkGenericAccess(identity) {
		controlError(w, http.StatusUpgradeRequired, "GENERAL_CAPABILITY_REQUIRED")
		return
	}
	input.dashboardEntry = !identity.owner && identity.general && identity.version >= 83 && input.WorkflowID == "" &&
		len(r.Header.Values("X-Mika-Entry")) == 1 && r.Header.Get("X-Mika-Entry") == "dashboard_v1"
	c.storeDispatch(w, r, input, identity)
}

func (c *controlPlane) storeDispatch(w http.ResponseWriter, r *http.Request, input taskRequest, identity controlIdentity) {
	ctx := r.Context()
	now := c.now()
	tx, err := c.store.db.BeginTx(ctx, nil)
	if err != nil {
		controlStorageError(w)
		return
	}
	defer tx.Rollback()
	// The decision and INSERT share one SQLite transaction. A superseded
	// WAL snapshot cannot be upgraded to a writer and must not be retried.
	if dispatchPaused(ctx, tx) {
		controlError(w, http.StatusServiceUnavailable, "DISPATCH_PAUSED")
		return
	}
	if !identity.owner {
		bound, e := liveControlDeviceBinding(ctx, tx, r, identity)
		if e != nil {
			controlStorageError(w)
			return
		}
		if !bound || input.DeviceID != identity.id {
			controlError(w, http.StatusUnauthorized, "AUTHENTICATION_REQUIRED")
			return
		}
	}
	var tenantID string
	err = tx.QueryRowContext(ctx, `SELECT d.tenant_id FROM control_devices d
		JOIN control_users u ON u.id=d.user_id AND u.tenant_id=d.tenant_id WHERE d.id=? AND d.revoked=0`, input.DeviceID).Scan(&tenantID)
	if errors.Is(err, sql.ErrNoRows) {
		controlError(w, http.StatusNotFound, "DEVICE_NOT_FOUND")
		return
	}
	if err != nil || !validTenantID(tenantID) || (!identity.owner && tenantID != identity.tenant) {
		controlStorageError(w)
		return
	}
	if _, err = tx.ExecContext(ctx, expireQueuedSQL+" AND tenant_id=?", now.Unix(), input.DeviceID,
		now.Add(-15*time.Minute).Unix(), now.Add(-32*time.Minute).Unix(), tenantID); err != nil {
		controlStorageError(w)
		return
	}
	requestBytes, _ := json.Marshal(input)
	requestHash := digest(string(requestBytes))
	task, err := scanTask(tx.QueryRowContext(ctx, "SELECT "+taskFields+" FROM control_tasks WHERE device_id=? AND tenant_id=? AND request_id=?", input.DeviceID, tenantID, input.RequestID))
	if err == nil {
		if requestHash != task.requestHash {
			controlError(w, http.StatusConflict, "REQUEST_ID_CONFLICT")
		} else if tx.Commit() != nil {
			controlStorageError(w)
		} else {
			writeJSON(w, http.StatusOK, taskReceipt{task, true})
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
	// Natural dispatch is device-authenticated; explicit legacy dispatch stays wire-compatible.
	var routed *generalRoute
	natural := input.WorkflowID == ""
	if natural {
		if identity.owner || !identity.general || identity.version < generalMin {
			controlError(w, http.StatusUpgradeRequired, "GENERAL_CAPABILITY_REQUIRED")
			return
		}
		var code string
		input.WorkflowID, routed, code, err = resolveNaturalTask(input.Input, tenantID, input.Forbidden)
		if err != nil {
			controlStorageError(w)
			return
		}
		if code != "" {
			controlError(w, http.StatusUnprocessableEntity, code)
			return
		}
		if routed != nil {
			code, err = applyReviewedPackage(ctx, tx, identity, input.Input, routed)
			if err != nil {
				controlStorageError(w)
				return
			}
			if code != "" {
				status := http.StatusUnprocessableEntity
				if code == "APP_SCOPE_NOT_GRANTED" {
					status = http.StatusForbidden
				}
				if code == "SCOPED_CAPABILITY_REQUIRED" {
					status = http.StatusUpgradeRequired
				}
				controlError(w, status, code)
				return
			}
			if routed.Package != settingsPkg || routed.Action != "" {
				controlError(w, http.StatusForbidden, "READ_ONLY_SCOPE_REQUIRED")
				return
			}
			if err = ensureGeneralBase(ctx, tx, c.store, now.Unix()); err != nil {
				controlStorageError(w)
				return
			}
		}
	}
	var version int
	var encrypted []byte
	if routed == nil {
		err = tx.QueryRowContext(ctx, "SELECT version,contract FROM control_workflows WHERE id=? AND active=1 AND candidate_id IS NULL", input.WorkflowID).Scan(&version, &encrypted)
	} else {
		err = tx.QueryRowContext(ctx, "SELECT version,contract FROM control_workflows WHERE id=? AND version=2 AND active=0 AND candidate_id IS NULL", generalID).Scan(&version, &encrypted)
	}
	if errors.Is(err, sql.ErrNoRows) {
		controlError(w, http.StatusNotFound, "WORKFLOW_NOT_AVAILABLE")
		return
	}
	if err != nil {
		controlStorageError(w)
		return
	}
	// A device cohort is not permission to receive another tenant's learned
	// contract. Only an independently published, non-candidate version may run.
	contract, err := c.store.unprotect(input.WorkflowID, version, encrypted)
	if err != nil {
		controlStorageError(w)
		return
	}
	// The encrypted general base is a reservation, not a runnable contract.
	// Its actual per-task contract is checked at claim and on each step.
	if routed == nil && !v1SettingsRead(contract) {
		controlError(w, http.StatusForbidden, "READ_ONLY_SCOPE_REQUIRED")
		return
	}
	if !identity.owner && identity.version < contract.MinClient {
		controlError(w, http.StatusUpgradeRequired, "CLIENT_UPDATE_REQUIRED")
		return
	}
	task = controlTask{ID: "task_" + secret()[:25], Status: stateQueued, WorkflowID: contract.ID, WorkflowVersion: contract.Version}
	storedInput := input.Input
	if routed != nil {
		storedInput, err = sealGeneralGoal(c.store, task.ID, storedInput)
		if err != nil {
			controlStorageError(w)
			return
		}
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO control_tasks
		(id,device_id,request_id,request_hash,workflow_id,workflow_version,input,status,created_at,quota_day,tenant_id)
		VALUES(?,?,?,?,?,?,?,?,?,?,?)`, task.ID, input.DeviceID, input.RequestID, requestHash, task.WorkflowID,
		task.WorkflowVersion, storedInput, task.Status, now.Unix(), "", tenantID)
	if err == nil && routed != nil {
		forbids, _ := json.Marshal(routed.Forbidden)
		_, err = tx.ExecContext(ctx, "INSERT INTO control_general_routes (task_id,task_key,app_package,anchor,action,forbid_json,reviewed_asset_id) VALUES (?,?,?,?,?,?,?)", task.ID, routed.Key, routed.Package, routed.Anchor, routed.Action, string(forbids), routed.ReviewedID)
		if err == nil && input.dashboardEntry && identity.tenant == tenantID {
			err = recordGeneralDispatchEntry(ctx, tx, task.ID, tenantID, routed.Key, routed.Package)
		}
	}
	if err != nil || tx.Commit() != nil {
		controlStorageError(w)
		return
	}
	writeJSON(w, http.StatusCreated, taskReceipt{task, true})
}

// These checks are shared by v1 receipt, claim and state changes. Check the stored
// credential inside the same transaction snapshot that reads the task.
func hasControlDeviceBindingHeaders(r *http.Request, identity controlIdentity) bool {
	return !identity.owner && identity.id != "" && identity.tenant != "" &&
		len(r.Header.Values("Authorization")) == 1 && len(r.Header.Values("X-Mika-Device-Fingerprint")) == 1
}

func liveControlDeviceBinding(ctx context.Context, tx *sql.Tx, r *http.Request, identity controlIdentity) (bool, error) {
	var bound bool
	err := tx.QueryRowContext(ctx, `SELECT EXISTS (
		SELECT 1 FROM control_devices d JOIN control_users u ON u.id=d.user_id
		WHERE d.id=? AND d.tenant_id=? AND u.tenant_id=d.tenant_id AND d.revoked=0
			AND d.token_hash=? AND d.fingerprint_hash=?)`,
		identity.id, identity.tenant, digest(bearer(r)), digest(r.Header.Get("X-Mika-Device-Fingerprint"))).Scan(&bound)
	return bound, err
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
	// Bind the read and transition to the same live credential and tenant as
	// authentication. No identity field in the request body is authoritative.
	if !hasControlDeviceBindingHeaders(r, identity) {
		controlError(w, http.StatusUnauthorized, "AUTHENTICATION_REQUIRED")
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
	// Start with a write, as the legacy path did, instead of upgrading a stale
	// WAL read snapshot. This expiry is rolled back if the binding check fails.
	if _, err = tx.ExecContext(ctx, expireQueuedSQL+" AND tenant_id=?", now.Unix(), identity.id,
		now.Add(-15*time.Minute).Unix(), now.Add(-32*time.Minute).Unix(), identity.tenant); err != nil {
		controlStorageError(w)
		return
	}
	bound, err := liveControlDeviceBinding(ctx, tx, r, identity)
	if err != nil {
		controlStorageError(w)
		return
	}
	if !bound {
		controlError(w, http.StatusUnauthorized, "AUTHENTICATION_REQUIRED")
		return
	}
	task, err := scanTask(tx.QueryRowContext(ctx, `SELECT `+taskFields+` FROM control_tasks WHERE device_id=? AND tenant_id=?
		AND (status='QUEUED' OR (status='RUNNING' AND claim_id=?))`, identity.id, identity.tenant, input.RequestID))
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
	if task.WorkflowID == generalID && (!identity.general || identity.version < generalMin) {
		controlError(w, http.StatusUpgradeRequired, "GENERAL_CAPABILITY_REQUIRED")
		return
	}
	contract, err := loadTaskContract(ctx, tx, c.store, task)
	if err != nil {
		controlStorageError(w)
		return
	}
	if !v1SettingsRead(contract) {
		controlError(w, http.StatusForbidden, "READ_ONLY_SCOPE_REQUIRED")
		return
	}
	if identity.version < contract.MinClient {
		controlError(w, http.StatusUpgradeRequired, "CLIENT_UPDATE_REQUIRED")
		return
	}
	goal, err := openGeneralGoal(c.store, task)
	if err != nil {
		controlStorageError(w)
		return
	}
	firstClaim := task.Status == stateQueued
	if firstClaim {
		result, err := tx.ExecContext(ctx, `UPDATE control_tasks SET status='RUNNING',claimed_at=?,claim_id=?
			WHERE id=? AND device_id=? AND tenant_id=? AND status='QUEUED'`, now.Unix(), input.RequestID, task.ID, identity.id, identity.tenant)
		if err != nil {
			controlStorageError(w)
			return
		}
		n, err := result.RowsAffected()
		if err != nil || n != 1 {
			controlStorageError(w)
			return
		}
		task.Status = stateRunning
	}
	epoch, err := claimReceiptTx(ctx, tx, r, identity, task.ID, firstClaim)
	if err != nil {
		status, code := stepScopeError(err)
		controlError(w, status, code)
		return
	}
	pauseClaim, err := bindPauseClaimTx(ctx, tx, r, identity, task.ID, input.RequestID, firstClaim, epoch)
	if err != nil {
		status, code := stepScopeError(err)
		controlError(w, status, code)
		return
	}
	if err = c.bindStopClaimTx(ctx, tx, r, identity, task, contract, firstClaim, now.Unix()); err != nil {
		controlError(w, http.StatusForbidden, "STOP_BINDING_UNAVAILABLE")
		return
	}
	if tx.Commit() != nil {
		controlStorageError(w)
		return
	}
	writeJSON(w, http.StatusOK, struct {
		controlTask
		Input      string           `json:"input"`
		Workflow   workflowContract `json:"workflow"`
		PauseClaim string           `json:"pause_claim,omitempty"`
	}{task, goal, clientFacingContract(contract), pauseClaim})
}

// The v1 cancel endpoint can establish only a Relay task disposition.
// A device credential is not proof of a native stop fence, a human Stop tap,
// or the outcome of an action already handed to Android. In particular this
// projection is never a v2 COMMAND_ACK or permission to retry an action.
type legacyStopReceipt struct {
	Scope           string `json:"scope"`
	DeviceFence     string `json:"device_fence"`
	InFlightOutcome string `json:"in_flight_outcome"`
}

func legacyStopFor(status string) *legacyStopReceipt {
	if status != stateCancelled {
		return nil
	}
	return &legacyStopReceipt{Scope: "RELAY_TASK_ONLY", DeviceFence: "UNVERIFIED", InFlightOutcome: "UNKNOWN"}
}

func (c *controlPlane) cancelLegacyTask(w http.ResponseWriter, r *http.Request, identity controlIdentity, taskID string, expectedGen int64, idemKey string) {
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
	lockV1 := r.Header.Get("X-Mika-Lock") == "v1"
	if lockV1 {
		// A negotiated cancel cannot shed the Plan V2 binding (or replay
		// its receipt) by dropping X-Mika-Plan. Legacy tasks may have the
		// same ID shape, so use the actual plan row, never a prefix.
		var native bool
		if err = tx.QueryRowContext(ctx, `SELECT EXISTS (SELECT 1 FROM control_plan_v2 p
            JOIN control_tasks t ON t.id=p.task_id WHERE t.id=? AND t.device_id=? AND t.tenant_id=?)`,
			taskID, identity.id, identity.tenant).Scan(&native); err != nil {
			controlStorageError(w)
			return
		}
		if native {
			controlError(w, http.StatusNotFound, "TASK_NOT_FOUND")
			return
		}
		if replayCancel(w, ctx, tx, identity, idemKey, taskID, nil) {
			return
		}
	}
	var current, workflowID string
	if identity.cutoverOnly && !currentCutoverClaim(ctx, tx, r, identity, taskID) {
		controlError(w, http.StatusUpgradeRequired, "CLIENT_UPDATE_REQUIRED")
		return
	}
	err = tx.QueryRowContext(ctx, `SELECT status,workflow_id FROM control_tasks
		WHERE id=? AND device_id=? AND tenant_id=?`, taskID, identity.id, identity.tenant).Scan(&current, &workflowID)
	if errors.Is(err, sql.ErrNoRows) {
		controlError(w, http.StatusConflict, "TASK_NOT_CLAIMED")
		return
	}
	if err != nil {
		controlStorageError(w)
		return
	}
	if workflowID == generalID && !checkGenericAccess(identity) {
		controlError(w, http.StatusUpgradeRequired, "GENERAL_CAPABILITY_REQUIRED")
		return
	}
	if lockV1 {
		st, gen, cerr := cancelTaskAtomicTx(ctx, tx, identity, taskID, expectedGen)
		if errors.Is(cerr, errLockEpochConflict) {
			writeJSON(w, http.StatusConflict, lockConflictBody(ctx, tx, identity))
			return
		}
		if cerr != nil {
			controlStorageError(w)
			return
		}
		body := map[string]any{"task_id": taskID, "status": st, "stop_receipt": legacyStopFor(st), "lock_epoch": gen}
		if raw, merr := json.Marshal(body); merr == nil {
			if serr := cancelIdempotencyStore(ctx, tx, identity, idemKey, taskID, st, gen, string(raw)); serr != nil {
				controlStorageError(w)
				return
			}
		}
		if err = tx.Commit(); err != nil {
			controlStorageError(w)
			return
		}
		writeJSON(w, http.StatusOK, body)
		return
	}
	switch current {
	case stateCancelled:
		// Same-scope retry: preserve the original terminal time and provenance.
	case stateQueued, stateRunning, stateHuman:
		if current == stateQueued && identity.cutoverOnly {
			controlError(w, http.StatusUpgradeRequired, "CLIENT_UPDATE_REQUIRED")
			return
		}
		result, err := tx.ExecContext(ctx, `UPDATE control_tasks SET status=?,terminal_source='authenticated_device_state',terminal_at=?
			WHERE id=? AND device_id=? AND tenant_id=? AND status=?`,
			stateCancelled, c.now().Unix(), taskID, identity.id, identity.tenant, current)
		if err != nil {
			controlStorageError(w)
			return
		}
		n, err := result.RowsAffected()
		if err != nil {
			controlStorageError(w)
			return
		}
		if n != 1 {
			controlError(w, http.StatusConflict, "TASK_ALREADY_TERMINAL")
			return
		}
	default:
		controlError(w, http.StatusConflict, "TASK_ALREADY_TERMINAL")
		return
	}
	if err = tx.Commit(); err != nil {
		controlStorageError(w)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"task_id": taskID, "status": stateCancelled, "stop_receipt": legacyStopFor(stateCancelled),
	})
}

func (c *controlPlane) changeTaskState(w http.ResponseWriter, r *http.Request, identity controlIdentity) {
	// A fence receipt is an independent, strictly post-cancellation operation.
	// In particular a missing signature must never gate an ordinary STOP.
	if len(r.Header.Values(stopHeader)) != 0 {
		if identity.cutoverOnly {
			controlError(w, http.StatusUpgradeRequired, "CLIENT_UPDATE_REQUIRED")
			return
		}
		if c.limitState(w, identity, "stop-evidence") {
			return
		}
		c.stopEvidence(w, r, identity)
		return
	}
	var input struct {
		TaskID               string            `json:"task_id"`
		Status               string            `json:"status"`
		GuardEvent           *deviceGuardEvent `json:"guard_event,omitempty"`
		Transition           *pauseTransition  `json:"transition,omitempty"`
		ExpectedLockEpoch    int64             `json:"expected_lock_epoch,omitempty"`
		CancelIdempotencyKey string            `json:"cancel_idempotency_key,omitempty"`
	}
	if !decodeControl(w, r, 2048, &input) {
		return
	}
	if identity.cutoverOnly && input.Status != stateCancelled {
		controlError(w, http.StatusUpgradeRequired, "CLIENT_UPDATE_REQUIRED")
		return
	}
	if ev := input.GuardEvent; ev != nil {
		one := 1
		if input.Status != stateHuman || !identity.scoped || identity.version < scopedGeneralMin || ev.Verdict != "PAUSED_FOR_HUMAN" || ev.TargetResource == "" || !validDeviceGuardEvents([]deviceGuardEvent{*ev}, &one) {
			controlError(w, http.StatusBadRequest, "INVALID_BUTTON_HOLD")
			return
		}
	}
	if !workflowIDPattern.MatchString(input.TaskID) || input.Status != stateRunning && input.Status != stateHuman && input.Status != stateCancelled {
		controlError(w, http.StatusBadRequest, "INVALID_TASK_STATE")
		return
	}
	ctx := r.Context()
	if input.Status == stateCancelled {
		if input.Transition != nil {
			controlError(w, http.StatusBadRequest, "INVALID_TASK_STATE")
			return
		}
		if !validCancelLock(r, input.ExpectedLockEpoch, input.CancelIdempotencyKey) {
			controlError(w, http.StatusBadRequest, "LOCK_FIELDS_REQUIRED")
			return
		}
		if c.limitState(w, identity, stateCancelled) {
			return
		}
		c.cancelLegacyTask(w, r, identity, input.TaskID, input.ExpectedLockEpoch, input.CancelIdempotencyKey)
		return
	}
	if c.limitState(w, identity, "pause-resume") {
		return
	}
	_, _ = circuitBreakExpiredHolds(ctx, c.store.db, c.now())
	if !hasControlDeviceBindingHeaders(r, identity) {
		controlError(w, http.StatusUnauthorized, "AUTHENTICATION_REQUIRED")
		return
	}
	// No second DB checkout between authenticating the current binding, reading
	// the pause and resolving it. A competing STOP or credential rotation must
	// never turn a stale RUNNING retry into an unconditional resume.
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
	var cur, workflowID string
	err = tx.QueryRowContext(ctx, `SELECT status,workflow_id FROM control_tasks
		WHERE id=? AND device_id=? AND tenant_id=?`, input.TaskID, identity.id, identity.tenant).Scan(&cur, &workflowID)
	if errors.Is(err, sql.ErrNoRows) {
		controlError(w, http.StatusConflict, "TASK_NOT_CLAIMED")
		return
	}
	if err != nil {
		controlStorageError(w)
		return
	}
	if input.GuardEvent != nil && workflowID != generalID {
		controlError(w, http.StatusBadRequest, "INVALID_BUTTON_HOLD")
		return
	}
	if workflowID == generalID && !checkGenericAccess(identity) {
		controlError(w, http.StatusUpgradeRequired, "GENERAL_CAPABILITY_REQUIRED")
		return
	}
	if cur != stateRunning && cur != stateHuman {
		controlError(w, http.StatusConflict, "TASK_NOT_CLAIMED")
		return
	}
	// An unbound old claim may still stop or restrict a task, never resume it.
	if input.Status == stateRunning {
		if _, err = claimReceiptTx(ctx, tx, r, identity, input.TaskID, false); err != nil {
			status, code := stepScopeError(err)
			controlError(w, status, code)
			return
		}
	}
	// Same-state retries may validate an audit receipt, but must not re-arm
	// observation, increment the hold count or write over a newer state.
	if cur != input.Status {
		res, err := tx.ExecContext(ctx, `UPDATE control_tasks SET status=?
			WHERE id=? AND device_id=? AND tenant_id=? AND status=?`,
			input.Status, input.TaskID, identity.id, identity.tenant, cur)
		if err != nil {
			controlStorageError(w)
			return
		}
		n, err := res.RowsAffected()
		if err != nil {
			controlStorageError(w)
			return
		}
		if n != 1 {
			controlError(w, http.StatusConflict, "TASK_NOT_CLAIMED")
			return
		}
	}
	if workflowID == generalID && input.Status == stateHuman {
		if v := input.GuardEvent; v != nil {
			var mode, forbids string
			var ordinal int
			err = tx.QueryRowContext(ctx, `SELECT r.action,r.forbid_json, (SELECT COUNT(*) FROM control_steps s WHERE s.task_id=r.task_id) FROM control_general_routes r WHERE r.task_id=?`, input.TaskID).Scan(&mode, &forbids, &ordinal)
			if err != nil {
				controlStorageError(w)
				return
			}
			var negative []string
			if mode != scopedGeneralProfile || json.Unmarshal([]byte(forbids), &negative) != nil || slices.Contains(negative, "forbid_"+v.Category) || v.Step != ordinal {
				controlError(w, http.StatusUnprocessableEntity, "BUTTON_RECEIPT_MISMATCH")
				return
			}
			audit := generalGuardAuditEvent{Source: "device_state", Event: stateHuman, ActionType: v.Category, DenyCode: "NATIVE_HOLD", TargetRole: "target_unknown"}
			if err = appendGeneralGuardAudit(ctx, tx, input.TaskID, identity.id, v.Step, audit, *v); err != nil {
				controlError(w, http.StatusUnprocessableEntity, "BUTTON_RECEIPT_MISMATCH")
				return
			}
		}
		if cur == stateRunning {
			res, err := tx.ExecContext(ctx, "UPDATE control_general_routes SET human_holds=human_holds+1,resume_read=1 WHERE task_id=?", input.TaskID)
			if err != nil {
				controlStorageError(w)
				return
			}
			if n, err := res.RowsAffected(); err != nil || n != 1 {
				controlStorageError(w)
				return
			}
			if input.GuardEvent == nil {
				if err = storeCorrelatedGeneralHold(ctx, tx, input.TaskID, identity.id); err != nil {
					controlStorageError(w)
					return
				}
			}
		}
	}
	if input.Status == stateRunning && cur == stateHuman {
		err = resolveHumanHoldTx(ctx, tx, input.TaskID, c.now())
		if errors.Is(err, errStaleHumanHold) {
			controlError(w, http.StatusConflict, "TASK_NOT_CLAIMED")
			return
		}
		if err != nil {
			controlStorageError(w)
			return
		}
	}
	ack, err := commitPauseTx(ctx, tx, r, identity, input.TaskID, cur, input.Status, input.Transition)
	if err != nil {
		status, code := stepScopeError(err)
		controlError(w, status, code)
		return
	}
	if err := tx.Commit(); err != nil {
		controlStorageError(w)
		return
	}
	writeJSON(w, http.StatusOK, struct {
		TaskID string    `json:"task_id"`
		Status string    `json:"status"`
		Ack    *pauseAck `json:"pause_ack,omitempty"`
	}{input.TaskID, input.Status, ack})
}

func currentCutoverClaim(ctx context.Context, tx *sql.Tx, r *http.Request, id controlIdentity, taskID string) bool {
	// Includes device, tenant, claim ID, token, fingerprint, app version,
	// capabilities, workflow version and invalidation state. No backfill.
	_, err := claimReceiptTx(ctx, tx, r, id, taskID, false)
	return err == nil
}

func (c *controlPlane) taskStatus(w http.ResponseWriter, r *http.Request, identity controlIdentity) {
	w.Header().Set("Cache-Control", "no-store")
	taskID := r.URL.Query().Get("task_id")
	if !workflowIDPattern.MatchString(taskID) {
		controlError(w, http.StatusBadRequest, "INVALID_TASK_ID")
		return
	}
	// The v1 owner has an explicit read-only status grant. Do not let an
	// ambiguous bearer turn a device receipt read into that grant.
	if identity.owner {
		token := bearer(r)
		if len(r.Header.Values("Authorization")) != 1 || token == "" || !matches(token, c.ownerHash) || r.Header.Get("Origin") != "" {
			controlError(w, http.StatusUnauthorized, "AUTHENTICATION_REQUIRED")
			return
		}
	} else if !hasControlDeviceBindingHeaders(r, identity) {
		controlError(w, http.StatusUnauthorized, "AUTHENTICATION_REQUIRED")
		return
	}
	ctx := r.Context()
	tx, err := c.store.db.BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		controlStorageError(w)
		return
	}
	defer tx.Rollback()
	// The task projection, embedded guard metadata and confirmation count must
	// come from one snapshot. No task input or request hash is returned.
	const receiptSQL = "SELECT id,status,workflow_id,workflow_version FROM control_tasks WHERE id=?"
	var row *sql.Row
	if identity.owner {
		row = tx.QueryRowContext(ctx, receiptSQL, taskID)
	} else {
		bound, err := liveControlDeviceBinding(ctx, tx, r, identity)
		if err != nil {
			controlStorageError(w)
			return
		}
		if !bound {
			controlError(w, http.StatusUnauthorized, "AUTHENTICATION_REQUIRED")
			return
		}
		if identity.cutoverOnly && !currentCutoverClaim(ctx, tx, r, identity, taskID) {
			controlError(w, http.StatusUpgradeRequired, "CLIENT_UPDATE_REQUIRED")
			return
		}
		row = tx.QueryRowContext(ctx, receiptSQL+" AND device_id=? AND tenant_id=?", taskID, identity.id, identity.tenant)
	}
	var task controlTask
	err = row.Scan(&task.ID, &task.Status, &task.WorkflowID, &task.WorkflowVersion)
	if errors.Is(err, sql.ErrNoRows) {
		controlError(w, http.StatusNotFound, "TASK_NOT_FOUND")
		return
	}
	if err != nil {
		controlStorageError(w)
		return
	}
	if identity.cutoverOnly && task.Status == stateQueued {
		controlError(w, http.StatusUpgradeRequired, "CLIENT_UPDATE_REQUIRED")
		return
	}
	// Native proposals have no v1 claim, workflow list or scalar proposal.
	// Even a legacy poller may only observe them, never resume execution.
	if task.WorkflowID == generalID && planV2TaskID.MatchString(task.ID) &&
		c.writePlanV2Projection(ctx, tx, w, r, identity, task) {
		return
	}
	// Only public fixed enums and the phone's real guard metadata are exposed.
	// A run ID is a receipt, not an internal workflow list or a model prompt.
	var summary string
	var events []deviceGuardEvent
	switch task.Status {
	case stateVerified:
		summary = "READ_VERIFIED"
	case statePartial, stateFalse, stateScope, stateFailed:
		summary = "READ_NOT_VERIFIED"
	case stateCancelled:
		summary = "CANCELLED"
	case stateHuman:
		summary = "HUMAN_ACTION_REQUIRED"
	}
	if task.WorkflowID == generalID {
		var evs sql.NullString
		var violations sql.NullInt64
		e := tx.QueryRowContext(ctx, `SELECT json_extract(report,'$.guard_events'),json_extract(report,'$.guard_violations') FROM control_feedback WHERE task_id=?`, task.ID).Scan(&evs, &violations)
		if e != nil && !errors.Is(e, sql.ErrNoRows) {
			controlStorageError(w)
			return
		}
		if evs.Valid && len(evs.String) <= 8192 && violations.Valid {
			var parsed []deviceGuardEvent
			n := int(violations.Int64)
			if json.Unmarshal([]byte(evs.String), &parsed) == nil && validDeviceGuardEvents(parsed, &n) {
				events = parsed
			}
		}
		if task.Status == stateVerified && task.WorkflowVersion == 2 {
			var confirmed int
			if e := tx.QueryRowContext(ctx, `SELECT count(*) FROM control_general_result_proposals WHERE task_id=? AND confirmed=1`, task.ID).Scan(&confirmed); e != nil || confirmed != 1 {
				controlStorageError(w)
				return
			}
			summary = "OBSERVED_READ_VERIFIED"
		}
		if len(events) > 0 && events[len(events)-1].Verdict == "HARD_DENY" {
			summary = "SENSITIVE_ACTION_DENIED"
		}
	}
	ack := readPauseAckTx(ctx, tx, r, identity, task)
	// A legacy poller may completely ignore control_only and treat the
	// ordinary status as movement authority. Keep the actual live state
	// in a separate, observation-only field, never in that projection.
	// No change to the stored task, and no synthetic hold or terminal.
	var relayStatus string
	if identity.cutoverOnly {
		ack = nil
		switch task.Status {
		case stateRunning, stateHuman:
			relayStatus, task.Status, summary = task.Status, "CONTROL_ONLY", ""
		case stateVerified, statePartial, stateFalse, stateScope, stateFailed, stateCancelled:
			// Terminal receipts cannot refresh local execution.
		default:
			controlError(w, http.StatusUpgradeRequired, "CLIENT_UPDATE_REQUIRED")
			return
		}
	}
	if err := tx.Commit(); err != nil {
		controlStorageError(w)
		return
	}
	writeJSON(w, http.StatusOK, struct {
		controlTask
		Summary     string             `json:"summary,omitempty"`
		GuardEvents []deviceGuardEvent `json:"guard_events,omitempty"`
		StopReceipt *legacyStopReceipt `json:"stop_receipt,omitempty"`
		Ack         *pauseAck          `json:"pause_ack,omitempty"`
		ControlOnly bool               `json:"control_only,omitempty"`
		RelayStatus string             `json:"relay_status,omitempty"`
	}{task, summary, events, legacyStopFor(task.Status), ack, identity.cutoverOnly, relayStatus})
}

// errLockEpochConflict marks a cancel whose expected generation no longer matches
// the device's live lock; the caller must answer 409 with the current holder.
var errLockEpochConflict = errors.New("LOCK_EPOCH_MISMATCH")

// cancelTaskAtomicTx is the protocol-locked atomic cancel (03_PROTOCOL_SPEC §2.2):
// one guarded UPDATE bumps lock_epoch and records device_cancel provenance.
// Terminal rows return their stored state idempotently; expectedGen==0 keeps the
// pre-v4.4 clients working by adopting the current generation.
func cancelTaskAtomicTx(ctx context.Context, tx *sql.Tx, id controlIdentity, taskID string, expectedGen int64) (string, int64, error) {
	var curStatus string
	var curGen int64
	err := tx.QueryRowContext(ctx, `SELECT status, lock_epoch FROM control_tasks
 WHERE id=? AND device_id=? AND tenant_id=?`, taskID, id.id, id.tenant).Scan(&curStatus, &curGen)
	if err != nil {
		return "", 0, err
	}
	switch curStatus {
	case stateCancelled, stateVerified, stateFailed, statePartial, stateFalse, stateScope:
		return curStatus, curGen, nil
	}
	if expectedGen > 0 && curGen != expectedGen {
		return curStatus, curGen, errLockEpochConflict
	}
	if expectedGen == 0 {
		expectedGen = curGen
	}
	res, err := tx.ExecContext(ctx, `UPDATE control_tasks SET status=?, terminal_source='device_cancel', terminal_at=?, lock_epoch=lock_epoch+1
 WHERE id=? AND device_id=? AND tenant_id=? AND status IN ('QUEUED','RUNNING','PAUSED_FOR_HUMAN') AND lock_epoch=?`,
		stateCancelled, time.Now().Unix(), taskID, id.id, id.tenant, expectedGen)
	if err != nil {
		return "", 0, err
	}
	n, err := res.RowsAffected()
	if err != nil {
		return "", 0, err
	}
	if n != 1 {
		return curStatus, curGen, errLockEpochConflict
	}
	return stateCancelled, expectedGen + 1, nil
}

func cancelTaskAtomic(ctx context.Context, db *sql.DB, id controlIdentity, taskID string, expectedGen int64) (string, int64, error) {
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		return "", 0, err
	}
	defer tx.Rollback()
	st, gen, err := cancelTaskAtomicTx(ctx, tx, id, taskID, expectedGen)
	if err != nil {
		return st, gen, err
	}
	if err := tx.Commit(); err != nil {
		return "", 0, err
	}
	return st, gen, nil
}

// reapDeviceLocksWithAudit never swallows storage errors: a leaked lock must be
// observable in the Relay log instead of silently keeping a device busy.
func reapDeviceLocksWithAudit(ctx context.Context, db *sql.DB, now time.Time) (int64, error) {
	holds, holdErr := circuitBreakExpiredHolds(ctx, db, now)
	silentErr := expireSilent(ctx, db, now)
	return int64(holds), errors.Join(holdErr, silentErr)
}

// Old clients omit the lock header. An explicit negotiation must not fall
// back to a blind cancel. Use the existing 1..80 ASCII request-ID grammar
// for both protocols, including Android UUIDs and the documented cnl_ keys.
func validCancelLock(r *http.Request, epoch int64, key string) bool {
	values := r.Header.Values("X-Mika-Lock")
	return len(values) == 0 || (len(values) == 1 && values[0] == "v1" && epoch > 0 && workflowIDPattern.MatchString(key))
}

var errCancelKeyConflict = errors.New("cancel idempotency key belongs to another task")

// The key is unique per tenant and device across both task protocols. A key
// owned by another task is a conflict, not a cache miss or a cancel receipt.
func replayCancel(w http.ResponseWriter, ctx context.Context, tx *sql.Tx, id controlIdentity, key, taskID string, residual *planV2Run) bool {
	body, ok, err := cancelIdempotencyLookup(ctx, tx, id, key, taskID)
	switch {
	case errors.Is(err, errCancelKeyConflict):
		controlError(w, http.StatusConflict, "CANCEL_IDEMPOTENCY_CONFLICT")
	case err != nil:
		controlStorageError(w)
	case residual != nil && (ok || residual.Trace.State == stateCancelled):
		// Never echo cached checkpoint fields across versions, nor a stale
		// tombstone while the actual VC88 row is still running.
		if !ok || residual.Trace.State != stateCancelled {
			controlError(w, http.StatusConflict, "PLAN_STATE_CHANGED")
		} else {
			writeJSON(w, http.StatusOK, planV2Status(taskID, residual.Step, stateCancelled))
		}
	case ok:
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte(body))
	default:
		return false
	}
	return true
}

func cancelIdempotencyLookup(ctx context.Context, tx *sql.Tx, id controlIdentity, key, taskID string) (string, bool, error) {
	if key == "" {
		return "", false, nil
	}
	var storedTask, body string
	err := tx.QueryRowContext(ctx, `SELECT task_id,response_json FROM control_task_cancel_idempotency
 WHERE tenant_id=? AND device_id=? AND idempotency_key=?`, id.tenant, id.id, key).Scan(&storedTask, &body)
	if errors.Is(err, sql.ErrNoRows) {
		return "", false, nil
	}
	if err != nil {
		return "", false, err
	}
	if storedTask != taskID {
		return "", false, errCancelKeyConflict
	}
	return body, true, nil
}

func cancelIdempotencyStore(ctx context.Context, tx *sql.Tx, id controlIdentity, key, taskID, status string, gen int64, body string) error {
	if key == "" {
		return nil
	}
	now := time.Now().Unix()
	if _, err := tx.ExecContext(ctx, `DELETE FROM control_task_cancel_idempotency WHERE created_at<?`, now-86400); err != nil {
		return err
	}
	_, err := tx.ExecContext(ctx, `INSERT OR IGNORE INTO control_task_cancel_idempotency
 (tenant_id, device_id, idempotency_key, task_id, result_status, lock_epoch, created_at, response_json)
 VALUES (?,?,?,?,?,?,?,?)`, id.tenant, id.id, key, taskID, status, gen, now, body)
	return err
}

// lockConflictBody is the protocol-locked 409 payload naming the current holder.
func lockConflictBody(ctx context.Context, tx *sql.Tx, id controlIdentity) map[string]any {
	out := map[string]any{"error": "LOCK_EPOCH_MISMATCH", "lock_state": "UNKNOWN"}
	task, status, gen, side, err := deviceLockSnapshot(ctx, tx, id)
	if err != nil {
		return out
	}
	out["lock_epoch"] = gen
	if task == "" {
		out["lock_state"] = "FREE"
		out["active_task"] = nil
	} else {
		out["lock_state"] = "BUSY"
		out["active_task"] = map[string]any{"task_id": task, "status": status, "side_effect_state": side}
	}
	return out
}
