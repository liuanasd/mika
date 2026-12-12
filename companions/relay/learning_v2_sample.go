package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"slices"
	"strings"
)

// The request thread only coalesces a wake-up. Dispatching and stopping a
// task do not depend on a running model worker, a knowledge match or a grant.
// Recovery scans the durable outbox (max 64 open opt-ins), not this channel.
var planLearningWake = make(chan struct{}, 1)

func planV2Learn(_ context.Context, _ *sql.DB, t planV2Trace) error {
	if t.LearningAllowed && t.State != stateRunning {
		select {
		case planLearningWake <- struct{}{}:
		default:
		}
	}
	return nil
}

const planLearningEnabled = `NOT EXISTS(SELECT 1 FROM control_settings
 WHERE key='plan_learning_paused' AND value<>'0')`

type planSample struct {
	Schema    int                `json:"schema"`
	Revision  int                `json:"revision"`
	GoalClass string             `json:"outcome"`
	Reason    string             `json:"reason,omitempty"`
	Risk      string             `json:"risk"`
	Entry     string             `json:"entry"`
	Anchor    string             `json:"anchor"`
	Actions   []planSampleAction `json:"actions"`
}
type planSampleAction struct {
	Seq      int    `json:"seq"`
	Evidence string `json:"evidence"`
	Before   string `json:"before,omitempty"`
	After    string `json:"after,omitempty"`
	Effect   string `json:"result"`
	Type     string `json:"action"`
	Target   string `json:"target,omitempty"`
	Slot     string `json:"binding,omitempty"`
}

func planLearnAnchor(pkg, resource string) bool {
	return resource != "" && planV2Resource(pkg, resource) == resource &&
		guardAuditResourceName.MatchString(strings.TrimPrefix(resource, pkg+":id/"))
}

// Project only verified structural transitions. Even a well-formed arbitrary
// FAILED receipt is NOT enough to infer what went wrong. A hold, rejected
// action or unresolved write cannot train a way around the guard.
func projectPlanSample(t planV2Trace) (planSample, string) {
	var out planSample
	if t.ExternalSeedEligible {
		return out, "EXTERNAL_SEED_SCOPE"
	}
	for _, step := range t.Steps {
		if step.ExternalSeedRelease != "" {
			return out, "EXTERNAL_SEED_SCOPE"
		}
	}
	if t.Guarded {
		return out, "GUARD_OR_HANDOFF"
	}
	if t.Unresolved != 0 || t.State == planV2Unknown {
		return out, "NEEDS_RECONCILIATION"
	}
	if t.State == stateCancelled || t.State == stateHuman {
		return out, "CANCEL_OR_PAUSE"
	}
	if !t.LearningAllowed || t.LearningEpoch <= 0 || t.Revision != 1 || !validTenantID(t.TenantID) || t.TenantID == "default" ||
		!generalKeySyntax.MatchString(t.TaskKey) || !planV2TaskID.MatchString(t.TaskID) ||
		t.AppPackage != t.EntryPackage || t.AppVersion != t.EntryVersion || t.SigningDigest != t.EntrySigningDigest ||
		t.EntryAnchor != t.EntryPackage || !packagePattern.MatchString(t.AppPackage) || planV2Dashboard(t.AppPackage) ||
		!validDigest(t.SigningDigest) || !planKnowledgeVersion.MatchString(t.AppVersion) ||
		len(t.Steps) < 2 || len(t.Steps) > planV2MaxSteps {
		return out, "INCOMPLETE_SCOPE"
	}
	positive := t.State == stateVerified && t.Confirmed && t.FailureCode == ""
	negative := t.State == stateFailed && !t.Confirmed && t.FailureCode == "STEP_LIMIT"
	if !positive && !negative {
		return out, "UNATTRIBUTED_OR_ENVIRONMENT"
	}
	out = planSample{Schema: 2, Revision: t.Revision, Risk: "navigation", Entry: "entry:plan-v2/" + t.EntryPackage}
	ids := map[string]bool{}
	previous := ""
	for i, s := range t.Steps {
		if s.Number != i+1 || !planV2ActionID.MatchString(s.EvidenceID) || ids[s.EvidenceID] ||
			s.AppPackage != t.AppPackage || !slices.Contains(planV2ActionTypes, s.ActionType) ||
			s.BeforeAnchor != previous || i == 0 && s.ActionType != "open_app" {
			return planSample{}, "INCOMPLETE_CHAIN"
		}
		ids[s.EvidenceID] = true
		for _, resource := range []string{s.BeforeAnchor, s.TargetResource, s.PageAnchor} {
			if resource != "" && !planLearnAnchor(s.AppPackage, resource) {
				return planSample{}, "UNSAFE_RESOURCE"
			}
		}
		a := planSampleAction{Seq: s.Number, Evidence: digest("mika/plan/evidence/v2\x00" + t.TaskID + "\x00" + s.EvidenceID),
			Before: s.BeforeAnchor, After: s.PageAnchor, Target: s.TargetResource, Type: s.ActionType, Effect: s.Result}
		if s.ActionType == "input_text" {
			// A parameter slot, never the original content or a replayable argument.
			out.Risk = "has_input"
			a.Slot = "current_task_only"
		}
		if s.ActionType == "finish" {
			if !positive || i != len(t.Steps)-1 || s.Result != "VERIFIED" || s.TargetResource == "" || s.PageAnchor != s.TargetResource ||
				t.PageAnchor != s.PageAnchor {
				return planSample{}, "NO_CONFIRMED_ANCHOR"
			}
			out.Anchor = s.PageAnchor
		} else if s.Result != "APPLIED" || s.ActionType == "fail" {
			return planSample{}, "UNVERIFIED_ACTION"
		}
		out.Actions = append(out.Actions, a)
		previous = s.PageAnchor
	}
	if positive && out.Anchor != "" {
		out.GoalClass = "workflow_proposal"
		return out, ""
	}
	// Only call a repeated navigation pattern an avoidance case. Do not
	// infer a wrong route from a common toolbar or a repeated list anchor.
	// Require two consecutive complete, identical A -> B -> A cycles with
	// a specific tap resource and a real back navigation at the step cap.
	if negative && len(out.Actions) >= 5 {
		a := out.Actions[len(out.Actions)-4:]
		if a[0].Type == "tap" && a[1].Type == "back" && a[0].Before != "" && a[0].After != "" && a[0].Target != "" &&
			a[0].Before != a[0].After && a[1].After == a[0].Before && a[2].Type == "tap" && a[2].Target == a[0].Target &&
			a[2].After == a[0].After && a[3].Type == "back" && a[3].After == a[0].Before {
			out.GoalClass, out.Anchor, out.Reason = "general_avoidance", a[0].Before, "REPEATED_NAVIGATION_CYCLE"
			return out, ""
		}
	}
	return planSample{}, "INSUFFICIENT_EVIDENCE"
}

type planLearningJob struct {
	task, receipt, reportHash, traceHash, tenant, key, pkg, version string
	feedbackAt                                                      int64
	attempts                                                        int
	sample                                                          planSample
	body                                                            string
}

// Reread the same live approval and independently bound event sequence at
// extraction, before every upstream send, and before inserting derivatives.
func (j *planLearningJob) source(ctx context.Context, tx *sql.Tx) (planV2Trace, error) {
	var trace, report string
	var when int64
	e := tx.QueryRowContext(ctx, `SELECT v.trace_json,f.report,f.stored_at
	  FROM control_plan_learning_jobs j JOIN control_plan_learning_live l ON l.task_id=j.task_id
	  AND l.receipt_id=j.receipt_id AND l.purpose='distill'
	  JOIN control_tasks t ON t.id=l.task_id AND t.status IN('VERIFIED_DONE','FAILED')
	  JOIN control_plan_v2 v ON v.task_id=t.id AND v.state=t.status AND COALESCE(v.step_no_v2,v.step_no)=t.step_count
	  JOIN control_feedback f ON f.task_id=t.id AND f.status=t.status AND f.stored_at>=l.issued_at
	   AND f.worker_status='v2_recorded' AND f.package_name=l.app_package AND f.target_app_version=l.app_version
	  JOIN control_general_routes r ON r.task_id=t.id AND r.guard_violations=0 AND r.human_holds=0
	  WHERE j.task_id=? AND j.receipt_id=? AND j.status='pending' AND t.terminal_source='device_terminal_feedback'
	  AND t.step_count BETWEEN 1 AND 30 AND length(f.report)<=4096 AND length(v.trace_json)<=32768
	  AND NOT EXISTS(SELECT 1 FROM control_general_guard_audit WHERE task_id=t.id)
	  AND NOT EXISTS(SELECT 1 FROM control_task_user_ratings WHERE task_id=t.id AND rating='not_as_expected')
	  AND (SELECT count(*) FROM control_steps WHERE task_id=t.id AND finished=1)=t.step_count
	  AND json_array_length(v.trace_json,'$.Steps')=t.step_count
	  AND NOT EXISTS(SELECT 1 FROM json_each(v.trace_json,'$.Steps') s
	   WHERE NOT EXISTS(SELECT 1 FROM control_steps x WHERE x.task_id=t.id AND x.finished=1
	   AND x.step_id=json_extract(s.value,'$.EvidenceID')))
	  AND `+planLearningEnabled, j.task, j.receipt).Scan(&trace, &report, &when)
	if e != nil {
		return planV2Trace{}, e
	}
	var t planV2Trace
	if json.Unmarshal([]byte(trace), &t) != nil || t.TaskID != j.task {
		return t, sql.ErrNoRows
	}
	var f struct {
		TaskID    string            `json:"task_id"`
		Status    string            `json:"status"`
		Package   string            `json:"package_name"`
		Version   string            `json:"target_app_version"`
		Code      string            `json:"error_code"`
		Guards    []json.RawMessage `json:"guard_events"`
		Steps     int               `json:"steps"`
		Confirmed bool              `json:"confirmed"`
	}
	if json.Unmarshal([]byte(report), &f) != nil || f.TaskID != j.task || f.Status != t.State || f.Version != t.AppVersion ||
		f.Package != t.AppPackage || f.Code != t.FailureCode || f.Guards == nil || len(f.Guards) > 0 ||
		f.Steps != len(t.Steps) || f.Confirmed != t.Confirmed {
		return t, sql.ErrNoRows
	}
	if j.traceHash == "" {
		j.traceHash, j.reportHash, j.feedbackAt = digest(trace), digest(report), when
		j.tenant, j.key, j.pkg, j.version = t.TenantID, t.TaskKey, t.AppPackage, t.AppVersion
	} else if when != j.feedbackAt || digest(trace) != j.traceHash || digest(report) != j.reportHash {
		return t, sql.ErrNoRows
	}
	return t, nil
}

func (j *planLearningJob) current(ctx context.Context, tx *sql.Tx) bool {
	if _, e := j.source(ctx, tx); e != nil {
		return false
	}
	var matches bool
	return tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM control_plan_learning_samples
	 WHERE task_id=? AND receipt_id=? AND report_hash=? AND trace_hash=? AND body=?)`, j.task, j.receipt, j.reportHash, j.traceHash, j.body).Scan(&matches) == nil && matches
}

func (c *controlPlane) nextPlanSample(ctx context.Context) (*planLearningJob, error) {
	tx, e := c.store.db.BeginTx(ctx, nil)
	if e != nil {
		return nil, e
	}
	defer tx.Rollback()
	j := &planLearningJob{}
	e = tx.QueryRowContext(ctx, `SELECT j.task_id,j.receipt_id,j.attempts FROM control_plan_learning_jobs j
	  LEFT JOIN control_tasks t ON t.id=j.task_id
	  WHERE j.status='pending' AND j.retry_at<=unixepoch()
	  AND (t.status IS NULL OR t.status NOT IN('QUEUED','RUNNING','PAUSED_FOR_HUMAN') OR j.queued_at<unixepoch()-900)
	  AND `+planLearningEnabled+` ORDER BY j.queued_at,j.task_id LIMIT 1`).Scan(&j.task, &j.receipt, &j.attempts)
	if errors.Is(e, sql.ErrNoRows) {
		return nil, nil
	}
	if e != nil {
		return nil, e
	}
	// Loss of the independent witness freezes learning. It must not be
	// interpreted as rejection of an otherwise valid historical source.
	if !c.store.knowledgeCurrentTx(ctx, tx) {
		return nil, nil
	}
	t, e := j.source(ctx, tx)
	why := "MISSING_LIVE_PROOF"
	if e == nil {
		j.sample, why = projectPlanSample(t)
	} else if !errors.Is(e, sql.ErrNoRows) {
		return nil, e
	}
	if why != "" {
		if _, e = tx.ExecContext(ctx, `UPDATE control_plan_learning_jobs SET status='ineligible',cause=?
		  WHERE task_id=? AND receipt_id=? AND status='pending'`, why, j.task, j.receipt); e != nil {
			return nil, e
		}
		return nil, tx.Commit()
	}
	body, e := json.Marshal(j.sample)
	if e != nil {
		return nil, e
	}
	j.body = string(body)
	// Never overwrite a receipt on retries. Re-read and compare the entire
	// compact projection if a matching key already exists.
	var previous string
	err := tx.QueryRowContext(ctx, `SELECT body FROM control_plan_learning_samples WHERE task_id=?`, j.task).Scan(&previous)
	if errors.Is(err, sql.ErrNoRows) {
		_, e = tx.ExecContext(ctx, `INSERT INTO control_plan_learning_samples
		   (task_id,receipt_id,report_hash,app_package,entry_anchor,verified_anchor,trace_hash,kind,body)
		   VALUES(?,?,?,?,?,?,?,?,?)`, j.task, j.receipt, j.reportHash, j.pkg, j.sample.Entry, j.sample.Anchor, j.traceHash, j.sample.GoalClass, j.body)
		if e != nil {
			return nil, e
		}
	} else if err != nil {
		return nil, err
	} else if previous != j.body || !j.current(ctx, tx) {
		if _, e = tx.ExecContext(ctx, `UPDATE control_plan_learning_jobs SET status='ineligible',cause='EVIDENCE_CONFLICT'
		 WHERE task_id=? AND receipt_id=? AND status='pending'`, j.task, j.receipt); e != nil {
			return nil, e
		}
		return nil, tx.Commit()
	}
	if e = tx.Commit(); e != nil {
		return nil, e
	}
	return j, nil
}
