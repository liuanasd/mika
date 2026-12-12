package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"
)

// Strictly informational.  There is deliberately no "ready", resume ticket,
// action cursor or text field. The parent and slot are historical projections;
// in particular a v1 device cancel can leave both saying RUNNING.
type parentInspection struct {
	ParentID        string `json:"parent_id"`
	ChildID         string `json:"child_task_id"`
	RecordedParent  string `json:"recorded_parent_status"`
	RecordedSlot    string `json:"recorded_slot_status"`
	ChildStatus     string `json:"child_status"`
	TerminalSource  string `json:"terminal_source,omitempty"`
	SlotCount       int    `json:"slot_count"`
	Steps           int    `json:"steps"`
	FinishedTurns   int    `json:"finished_model_turns"`
	Guard           string `json:"guard_receipt"`
	Decision        string `json:"review_reason"`
	Checkpoint      string `json:"checkpoint"`
	NativeEffect    string `json:"native_effect"`
	ResumeAuthority string `json:"resume_authority"`
	ReplayPermitted bool   `json:"replay_permitted"`
}

// The existing owner-only parents handler calls this before any dispatch
// logic. Re-authenticate explicitly: no device bearer can request this view.
// Losing the create response is recoverable by original request identity;
// unlike create, a miss here never inserts a task or charges quota.
func (c *controlPlane) inspectParentHTTP(w http.ResponseWriter, r *http.Request, q parentCommand) {
	w.Header().Set("Cache-Control", "no-store")
	if len(r.Header.Values("Authorization")) != 1 || len(r.Header.Values("Origin")) != 0 ||
		bearer(r) == "" || !matches(bearer(r), c.ownerHash) {
		controlError(w, http.StatusForbidden, "OWNER_REQUIRED")
		return
	}
	var op string
	if json.Unmarshal(q.Operation, &op) != nil || op != "inspect_checkpoint" ||
		q.ParentID != "" && !workflowIDPattern.MatchString(q.ParentID) ||
		q.Slots != nil || q.Input != "" || q.WorkflowID == generalID {
		controlError(w, http.StatusBadRequest, "INVALID_PARENT_INSPECTION")
		return
	}
	// Read only via SELECTs on a single transaction snapshot.
	// Never call expireQueued,
	// resumeNeedHuman, the model, a scheduler or a second connection here.
	tx, err := c.store.db.BeginTx(r.Context(), nil)
	if err != nil {
		controlStorageError(w)
		return
	}
	defer tx.Rollback()
	view, err := inspectParentTx(r.Context(), tx, q)
	if errors.Is(err, sql.ErrNoRows) {
		controlError(w, http.StatusNotFound, "PARENT_SCOPE_NOT_AVAILABLE")
		return
	}
	if err != nil || tx.Commit() != nil {
		controlStorageError(w)
		return
	}
	writeJSON(w, http.StatusOK, view)
}

type parentCheckpoint struct {
	Version         int    `json:"v"`
	Slot            *int   `json:"slot"`
	TaskID          string `json:"task_id"`
	WorkflowVersion int    `json:"workflow_version"`
	Steps           *int   `json:"steps"`
	Reported        string `json:"reported"`
	Disposition     string `json:"disposition"`
	Guard           string `json:"guard_receipt"`
	NativeEffect    string `json:"native_effect"`
	ResumeAuthority string `json:"resume_authority"`
}

// A reported failure/cancellation, missing receipt, interrupted inference,
// legacy unbound row, unresolved hold, or phantom parent success are all
// distinguishable. Not one of them releases an execution lock.
func inspectParentTx(ctx context.Context, tx *sql.Tx, q parentCommand) (parentInspection, error) {
	v := parentInspection{NativeEffect: "UNVERIFIED", ResumeAuthority: "NONE",
		Decision: "RECONCILE_REQUIRED", Checkpoint: "UNVERIFIED"}
	var input, requestHash, checkpoint, feedbackStatus, appVersion string
	var version, count int
	var epoch int64
	var currentClaim, held, receipt bool
	err := tx.QueryRowContext(ctx, `SELECT p.id,t.id,p.status,c.status,t.status,COALESCE(t.terminal_source,''),
		t.input,t.request_hash,t.workflow_version,t.step_count,
		COALESCE(json_extract(p.session_vars,'$.checkpoint'),''),
		(SELECT COUNT(*) FROM control_steps WHERE task_id=t.id),
		(SELECT COUNT(*) FROM control_steps WHERE task_id=t.id AND finished=1 AND length(response)>0),
		COALESCE(r.state_epoch,0),COALESCE(r.invalidated=0 AND length(r.binding_hash)=64
			AND t.claimed_at IS NOT NULL AND t.claimed_at>=t.created_at AND COALESCE(t.claim_id,'')<>'',0),
		EXISTS(SELECT 1 FROM control_human_holds WHERE task_id=t.id AND
			(resolved_at IS NULL OR circuit_broken<>0 OR resume_observe_pending<>0)),
		COALESCE(f.status,''),COALESCE(f.target_app_version,''),
		COALESCE(t.terminal_at>=t.claimed_at AND f.stored_at BETWEEN t.claimed_at AND t.terminal_at
			AND f.package_name=? AND f.error_code='' AND json_extract(f.report,'$.task_id')=t.id
			AND json_extract(f.report,'$.status')=t.status AND json_extract(f.report,'$.package_name')=f.package_name
			AND json_extract(f.report,'$.target_app_version')=f.target_app_version,0),
		CASE WHEN json_type(f.report,'$.guard_violations') IS NULL THEN 'NOT_REPORTED'
			WHEN json_type(f.report,'$.guard_violations')='integer' AND json_extract(f.report,'$.guard_violations')=0
			THEN 'ZERO_REPORTED' ELSE 'VIOLATIONS_REPORTED' END
		FROM control_tasks t JOIN control_parent_children c ON c.child_task_id=t.id AND c.slot_index=0
		JOIN control_parent_tasks p ON p.id=c.parent_id AND p.device_id=t.device_id AND p.tenant_id=t.tenant_id
			AND p.workflow_id=t.workflow_id
		JOIN control_devices d ON d.id=t.device_id AND d.tenant_id=t.tenant_id AND d.revoked=0
		JOIN control_users u ON u.id=d.user_id AND u.tenant_id=t.tenant_id
		LEFT JOIN control_v1_claim_receipts r ON r.task_id=t.id
		LEFT JOIN control_feedback f ON f.task_id=t.id
		WHERE t.tenant_id=? AND t.device_id=? AND t.workflow_id=? AND t.request_id=? AND (?='' OR p.id=?)
			AND (SELECT COUNT(*) FROM control_parent_children WHERE child_task_id=t.id)=1
			AND length(CAST(t.input AS BLOB))<=4800 AND length(CAST(p.session_vars AS BLOB))<=4096`,
		settingsPkg, q.TenantID, q.DeviceID, q.WorkflowID, q.RequestID, q.ParentID, q.ParentID).
		Scan(&v.ParentID, &v.ChildID, &v.RecordedParent, &v.RecordedSlot, &v.ChildStatus, &v.TerminalSource,
			&input, &requestHash, &version, &v.Steps, &checkpoint, &count, &v.FinishedTurns, &epoch, &currentClaim,
			&held, &feedbackStatus, &appVersion, &receipt, &v.Guard)
	if err != nil {
		return v, err
	}
	if !workflowIDPattern.MatchString(v.ParentID) || !workflowIDPattern.MatchString(v.ChildID) ||
		!boundedText(input, 1200) || version <= 0 || v.Steps < 0 {
		return v, sql.ErrNoRows
	}
	rows, err := tx.QueryContext(ctx, `SELECT slot_index,slot_kind,
		(slot_index=0 OR (status='PENDING' AND child_task_id IS NULL))
		FROM control_parent_children WHERE parent_id=? ORDER BY slot_index LIMIT ?`, v.ParentID, len(allowedParentSlots)+1)
	if err != nil {
		return v, err
	}
	defer rows.Close()
	var slots []string
	for rows.Next() {
		var slot int
		var kind string
		var original bool
		if err = rows.Scan(&slot, &kind, &original); err != nil {
			return v, err
		}
		// V1 authorizes slot zero only. Do not project a hand-attached
		// child, or allow a historical slot gap to be interpreted as fresh.
		if slot != len(slots) || !original {
			return v, sql.ErrNoRows
		}
		slots = append(slots, kind)
	}
	if err = rows.Err(); err != nil {
		return v, err
	}
	if err = rows.Close(); err != nil {
		return v, err
	}
	hash, err := parentRequestDigest(q.TenantID, q.DeviceID, q.WorkflowID, q.RequestID, input, slots)
	if err != nil {
		return v, err
	}
	if validParentSlots(slots) != nil || hash != requestHash {
		return v, sql.ErrNoRows
	}
	v.SlotCount = len(slots)
	switch v.ChildStatus {
	case stateQueued, stateRunning, stateHuman, stateVerified, statePartial, stateFalse, stateScope, stateFailed, stateCancelled:
	default:
		return v, sql.ErrNoRows
	}
	switch v.TerminalSource {
	case "authenticated_device_state":
		if v.ChildStatus == stateCancelled {
			v.Decision = "RELAY_CANCEL_ONLY"
		}
		return v, nil
	case "relay_queue_expiry", "relay_claim_expiry", "relay_hold_timeout":
		if v.ChildStatus == stateFailed {
			v.Decision = "RELAY_EXPIRY_ONLY"
		}
		return v, nil
	case "":
		switch {
		case v.ChildStatus == stateHuman || held:
			v.Decision = "HOLD_REVIEW_REQUIRED"
		case v.ChildStatus == stateQueued && count == 0 && v.Steps == 0 && epoch == 0:
			v.Decision = "AWAIT_CLAIM"
		case v.ChildStatus == stateRunning && currentClaim && epoch > 0:
			if count != v.Steps || v.FinishedTurns != count {
				v.Decision = "UNRESOLVED_MODEL_TURN"
			} else {
				v.Decision = "AWAIT_DEVICE_RECEIPT"
			}
		}
		return v, nil
	case "device_terminal_feedback":
	default:
		return v, sql.ErrNoRows
	}
	var cp parentCheckpoint
	if checkpoint == "" || json.Unmarshal([]byte(checkpoint), &cp) != nil || cp.Version != 1 ||
		cp.Slot == nil || *cp.Slot != 0 || cp.TaskID != v.ChildID || cp.WorkflowVersion != version ||
		cp.Steps == nil || *cp.Steps != v.Steps || cp.Reported != v.ChildStatus || feedbackStatus != v.ChildStatus ||
		cp.Guard != v.Guard || cp.NativeEffect != v.NativeEffect || cp.ResumeAuthority != v.ResumeAuthority {
		return v, nil
	}
	switch v.ChildStatus {
	case stateFailed, statePartial, stateScope, stateFalse:
		if v.RecordedParent == stateFailed && v.RecordedSlot == stateFailed && cp.Disposition == "TERMINAL_FAILURE" {
			v.Checkpoint, v.Decision = "NEGATIVE_RECEIPT", "TERMINAL_FAILURE"
		}
	case stateVerified:
		if held || !currentClaim || epoch < 2 || !receipt || !safeVersion(appVersion) || count == 0 ||
			count != v.Steps || v.FinishedTurns != count || v.RecordedSlot != stateVerified {
			return v, nil
		}
		// Terminal state transition advanced the server state epoch once.
		// Do not infer that the device executed a native effect from issuance.
		if err = requireLegacyIssueTx(ctx, tx, v.ChildID, appVersion, epoch-1); err != nil {
			if errors.Is(err, errObservedMismatch) {
				return v, nil
			}
			return v, err
		}
		wantParent, reason := stateHuman, "GUARD_REVIEW_REQUIRED"
		if v.Guard == "ZERO_REPORTED" {
			if v.SlotCount == 1 {
				wantParent, reason = stateVerified, "ALL_SLOTS_REPORTED"
			} else {
				reason = "FRESH_STAGE_AUTHORITY_REQUIRED"
			}
		} else if v.Guard != "NOT_REPORTED" {
			return v, nil
		}
		if v.RecordedParent == wantParent && cp.Disposition == reason {
			v.Checkpoint, v.Decision = "DEVICE_RECEIPT_ONLY", reason
		}
	}
	return v, nil
}
