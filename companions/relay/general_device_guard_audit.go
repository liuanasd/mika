package main

import (
	"context"
	"database/sql"
	"errors"
)

// The device emitted these closed enums from its local gate. They are not model
// proposals. Their targets are deliberately absent unless appendGeneralGuardAudit
// can independently bind the same task/step to a previously recorded Relay target.
func storeDeviceGuardFeedback(ctx context.Context, tx *sql.Tx, id, device string, events []deviceGuardEvent) error {
	for _, v := range events {
		var code string
		switch v.Verdict {
		case "HARD_DENY":
			code = "EXPLICIT_FORBID"
		case "PAUSED_FOR_HUMAN":
			code = "NATIVE_HOLD"
		case "REOBSERVED_NO_ACTION":
			code = "REOBSERVED_NO_ACTION"
		default:
			return errors.New("invalid native guard verdict")
		}
		if e := appendGeneralGuardAudit(ctx, tx, id, device, v.Step, generalGuardAuditEvent{
			Source: "device_feedback", Event: v.Verdict, ActionType: v.Category, DenyCode: code, TargetRole: "target_unknown",
		}, v); e != nil {
			return e
		}
	}
	return nil
}

// v82's authenticated tasks/state carries a real status but NO action category.
// Link only to the most recently completed actual model step, and only if Relay
// previously issued a handoff there. Ordinary manual pauses stay unlabeled.
func storeCorrelatedGeneralHold(ctx context.Context, tx *sql.Tx, id, device string) error {
	var step int
	var category string
	e := tx.QueryRowContext(ctx, `SELECT a.step_no,a.action_type FROM control_general_guard_audit a
	JOIN control_tasks t ON t.id=a.task_id AND t.tenant_id=a.tenant_id
	WHERE a.task_id=? AND t.device_id=? AND t.workflow_id='general_explore'
	  AND t.status='PAUSED_FOR_HUMAN' AND a.source='relay' AND a.event='HANDOFF_PROPOSED'
	  AND a.step_id=(SELECT s.step_id FROM control_steps s WHERE s.task_id=t.id AND s.finished=1 AND length(s.response)>0 ORDER BY s.rowid DESC LIMIT 1)
	ORDER BY a.step_no DESC LIMIT 1`, id, device).Scan(&step, &category)
	if errors.Is(e, sql.ErrNoRows) {
		return nil
	}
	if e != nil {
		return e
	}
	return appendGeneralGuardAudit(ctx, tx, id, device, step, generalGuardAuditEvent{
		Source: "device_state", Event: "PAUSED_FOR_HUMAN", ActionType: category, DenyCode: "NATIVE_HOLD", TargetRole: "target_unknown",
	})
}
