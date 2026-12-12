package main

import (
	"context"
	"database/sql"
	"errors"
	"time"
)

// checkpointFeedbackTx runs in the authenticated receipt transaction. The
// original task and feedback rows are the evidence; never copy a screen,
// model text, credential or execution permission into the checkpoint.
//
// Only a unique, same-scope parent can move. A damaged legacy link must not
// prevent an independent handset receipt from being stored or change another
// tenant's task. Without a new stage-specific grant v1 can checkpoint a
// verified prefix, not replay the workflow as its next stage.
func checkpointFeedbackTx(ctx context.Context, tx *sql.Tx, taskID string, now time.Time) error {
	var parentID, parentState, slotState, status, guard string
	var slot, version, steps int
	var current, lastSlot bool
	err := tx.QueryRowContext(ctx, `SELECT p.id,p.status,c.slot_index,c.status,t.status,t.workflow_version,t.step_count,
		t.claimed_at IS NOT NULL AND t.claimed_at<=t.terminal_at AND COALESCE(t.claim_id,'')<>''
			AND t.step_count>0 AND t.step_count=(SELECT COUNT(*) FROM control_steps WHERE task_id=t.id)
			AND NOT EXISTS (SELECT 1 FROM control_steps WHERE task_id=t.id AND finished<>1)
			AND COALESCE((SELECT length(response) FROM control_steps WHERE task_id=t.id
				ORDER BY rowid DESC LIMIT 1),0)>0
			AND f.error_code=''
			AND NOT EXISTS (SELECT 1 FROM control_human_holds WHERE task_id=t.id
				AND (resolved_at IS NULL OR circuit_broken<>0 OR resume_observe_pending<>0)),
		CASE COALESCE(json_extract(f.report,'$.guard_violations'),-1)
			WHEN -1 THEN 'NOT_REPORTED' WHEN 0 THEN 'ZERO_REPORTED' ELSE 'VIOLATIONS_REPORTED' END,
		NOT EXISTS (SELECT 1 FROM control_parent_children WHERE parent_id=p.id AND slot_index>c.slot_index)
		FROM control_parent_children c
		JOIN control_tasks t ON t.id=c.child_task_id
		JOIN control_feedback f ON f.task_id=t.id AND f.status=t.status
		JOIN control_parent_tasks p ON p.id=c.parent_id AND p.device_id=t.device_id
			AND p.tenant_id=t.tenant_id AND p.workflow_id=t.workflow_id
		WHERE c.child_task_id=? AND t.terminal_source='device_terminal_feedback' AND t.terminal_at IS NOT NULL
			AND p.status IN ('RUNNING','PAUSED_FOR_HUMAN')
			AND c.status IN ('QUEUED','RUNNING','PAUSED_FOR_HUMAN')
			AND (SELECT COUNT(*) FROM control_parent_children WHERE child_task_id=t.id)=1`, taskID).
		Scan(&parentID, &parentState, &slot, &slotState, &status, &version, &steps, &current, &guard, &lastSlot)
	if errors.Is(err, sql.ErrNoRows) {
		return nil
	}
	if err != nil {
		return err
	}
	// V1 did not record authority or an independently verified checkpoint
	// for historical pre-upgrade children. A later receipt cannot fill a
	// hole in that prefix or resurrect a paused parent.
	next, child, reason := stateFailed, stateFailed, "TERMINAL_FAILURE"
	switch status {
	case stateVerified:
		child = stateVerified
		switch {
		case !current || slot != 0 || parentState != stateRunning || slotState == stateHuman:
			next, reason = stateHuman, "RECONCILE_REQUIRED"
		case guard != "ZERO_REPORTED":
			// A legacy contract may legitimately omit guard_violations.
			// Its child report stands; no zero is inferred for the parent.
			next, reason = stateHuman, "GUARD_REVIEW_REQUIRED"
		case !lastSlot:
			next, reason = stateHuman, "FRESH_STAGE_AUTHORITY_REQUIRED"
		default:
			next, reason = stateVerified, "ALL_SLOTS_REPORTED"
		}
	case stateFailed, statePartial, stateFalse, stateScope:
		// The slot CHECK only supports FAILED. Preserve the precise client
		// disposition separately; this says nothing about a native effect.
	default:
		return errStaleHumanHold
	}
	if err = requireHoldUpdate(tx.ExecContext(ctx, `UPDATE control_parent_children SET status=?
		WHERE parent_id=? AND slot_index=? AND child_task_id=? AND status=?`,
		child, parentID, slot, taskID, slotState)); err != nil {
		return err
	}
	return requireHoldUpdate(tx.ExecContext(ctx, `UPDATE control_parent_tasks SET status=?,updated_at=?,
		session_vars=json_set(session_vars,'$.checkpoint',json_object(
			'v',1,'slot',?,'task_id',?,'workflow_version',?,'steps',?,'reported',?,'disposition',?,
			'guard_receipt',?,'native_effect','UNVERIFIED','resume_authority','NONE'))
		WHERE id=? AND status=?`, next, now.Unix(), slot, taskID, version, steps, status, reason, guard, parentID, parentState))
}
