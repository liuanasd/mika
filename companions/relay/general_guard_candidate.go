package main

import (
	"context"
	"database/sql"
	"errors"
	"strings"
)

// A dashboard-originated, button-bound NATIVE interception is a useful negative
// lesson even if the user cancelled the task afterwards. Plain cancellation,
// model suggestions, category-only events, challenges and network faults are
// never promoted to data. A protected write is not evidence that a write occurred.
func observedGuardLesson(ctx context.Context, q interface {
	QueryRowContext(context.Context, string, ...any) *sql.Row
}, task, pkg string, evs []deviceGuardEvent) (string, string, error) {
	if !packagePattern.MatchString(pkg) {
		return "", "", nil
	}
	for i := len(evs) - 1; i >= 0; i-- {
		ev := evs[i]
		if ev.Verdict != "HARD_DENY" && ev.Verdict != "PAUSED_FOR_HUMAN" || !guardCategory(ev.Category) {
			continue
		}
		var resource string
		e := q.QueryRowContext(ctx, `SELECT a.target_resource FROM control_general_guard_audit a
    JOIN control_tasks t ON t.id=a.task_id AND t.tenant_id=a.tenant_id AND t.workflow_id='general_explore'
    JOIN control_general_dispatch_entries d ON d.task_id=t.id AND d.tenant_id=t.tenant_id
    JOIN control_general_routes r ON r.task_id=t.id AND r.task_key=d.task_key AND r.app_package=d.app_package
    WHERE t.id=? AND r.app_package=? AND d.entry_anchor=? AND a.source='device_feedback'
    AND a.event=? AND a.action_type=? AND a.step_no=? AND a.target_resource<>'' AND t.status<>'VERIFIED_DONE'
    ORDER BY a.created_at DESC LIMIT 1`, task, pkg, generalDashboardAnchor, ev.Verdict, ev.Category, ev.Step).Scan(&resource)
		if errors.Is(e, sql.ErrNoRows) {
			continue
		}
		if e != nil {
			return "", "", e
		}
		suffix := strings.TrimPrefix(resource, pkg+":id/")
		if !safeResource(resource, pkg) || !guardAuditResourceName.MatchString(suffix) || privateObservationAnchor.MatchString(suffix) {
			continue
		}
		if ev.Verdict == "HARD_DENY" {
			return resource, "EXPLICIT_HARD_DENY", nil
		}
		return resource, "HUMAN_HANDOFF_NO_ACTION", nil
	}
	return "", "", nil
}

func (c *controlPlane) archiveCancelledGuardFeedback(ctx context.Context, tx *sql.Tx, task string, r feedbackReport, raw string) error {
	if r.Status == stateVerified || r.ObservedEvidence != nil || !safeVersion(r.Version) {
		return nil
	}
	anchor, _, e := observedGuardLesson(ctx, tx, task, r.Package, r.GuardEvents)
	if e != nil || anchor == "" {
		return e
	}
	// The true task terminal remains CANCELLED; the report is a bounded, authenticated
	// terminal packet. Queue it once for negative classification, never for success.
	_, e = tx.ExecContext(ctx, `INSERT INTO control_feedback(task_id,status,package_name,target_app_version,error_code,report,stored_at,worker_status)
  VALUES(?,?,?,?,?,?,?,'pending') ON CONFLICT(task_id) DO NOTHING`, task, r.Status, r.Package, r.Version, r.Code, raw, c.now().Unix())
	return e
}
