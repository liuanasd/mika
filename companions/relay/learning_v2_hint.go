package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"unicode/utf8"
)

func planV2Hint(ctx context.Context, db *sql.DB, t planV2Trace) string {
	if !t.ReuseAllowed {
		return ""
	}
	tx, e := db.BeginTx(ctx, nil)
	if e != nil {
		return ""
	}
	defer tx.Rollback()
	return planV2HintTx(ctx, tx, t)
}

// Called again immediately before each upstream attempt. No cache, wildcard,
// cross-device or public fallback. The entry *package* is explicitly bound
// by this run's user-presence signature; the historical final resource is
// never a prerequisite for the first step. A drifted path gets no hint.
func planV2HintTx(ctx context.Context, tx *sql.Tx, t planV2Trace) string {
	if !t.ReuseAllowed || t.LearningEpoch <= 0 || t.State != stateRunning || t.Guarded || t.Unresolved != 0 ||
		t.Revision != 1 || !generalKeySyntax.MatchString(t.TaskKey) || t.EntryPackage != t.EntryAnchor ||
		!validDigest(t.EntrySigningDigest) || !planKnowledgeVersion.MatchString(t.EntryVersion) {
		return ""
	}
	if on, epoch, err := experiencePreference(ctx, tx, t.TenantID, t.DeviceID); err != nil || !on || epoch != 0 {
		return ""
	}
	entry := len(t.Steps) == 0 && planV2Dashboard(t.AppPackage)
	if !entry && (t.AppPackage != t.EntryPackage || t.SigningDigest != t.EntrySigningDigest ||
		t.AppVersion != t.EntryVersion || !planLearnAnchor(t.AppPackage, t.PageAnchor)) {
		return ""
	}
	var payload, body, report, source, traceHash, reportHash, candidateHash, anchor, kind, id string
	// Only the review gate's consumed, latest manual publication is usable.
	// Restrict the consumer to the exact same signed app version / owner.
	err := tx.QueryRowContext(ctx, `SELECT p.payload,s.body,f.report,sv.trace_json,s.trace_hash,l.report_hash,
	     l.candidate_hash,p.page_anchor,p.kind,p.id
	    FROM control_plan_learning_live u
	    JOIN control_tasks t ON t.id=u.task_id AND t.status='RUNNING'
	    JOIN control_plan_v2 cv ON cv.task_id=t.id AND COALESCE(cv.step_no_v2,cv.step_no)=t.step_count
	    JOIN control_candidates p ON p.workflow_id=u.workflow_id AND p.task_key=u.task_key
	       AND p.tenant_id=u.tenant_id AND p.app_package=u.app_package AND p.base_version=u.workflow_version
	    JOIN control_knowledge_lineage l ON l.candidate_id=p.id
	    JOIN control_plan_learning_live d ON d.task_id=p.source_task AND d.receipt_id=l.receipt_id
	       AND d.device_id=u.device_id AND d.user_id=u.user_id AND d.tenant_id=u.tenant_id
	       AND d.purpose='distill' AND d.app_version=u.app_version AND d.app_signer=u.app_signer
	    JOIN control_knowledge_live_reviews a ON a.candidate_id=p.id AND a.stage='active'
	       AND a.tenant_id=p.tenant_id AND a.task_key=p.task_key AND a.app_package=p.app_package
	    JOIN control_plan_learning_samples s ON s.task_id=p.source_task AND s.receipt_id=d.receipt_id
	    JOIN control_plan_v2 sv ON sv.task_id=p.source_task
	    JOIN control_feedback f ON f.task_id=sv.task_id AND f.worker_status='v2_recorded'
	    LEFT JOIN golden_trajectories g ON g.id=a.asset_id AND g.source_cand_id=p.id
	    WHERE u.task_id=? AND u.tenant_id=? AND u.device_id=? AND u.task_key=? AND u.purpose='private_reuse'
	    AND u.app_package=? AND u.app_version=? AND u.app_signer=? AND u.learning_epoch=? AND t.step_count=?
	    AND p.source_task<>u.task_id AND length(p.payload)<=8192 AND length(f.report)<=4096
	    AND json_extract(cv.trace_json,'$.Guarded')=0 AND json_extract(cv.trace_json,'$.Unresolved')=0
	    AND json_extract(cv.trace_json,'$.AppPackage')=? AND json_extract(cv.trace_json,'$.PageAnchor')=?
	    AND ((p.kind='workflow_proposal' AND a.asset_type='golden_trajectories' AND g.status='active'
	          AND g.workflow_id=p.workflow_id AND g.app_package=p.app_package AND g.task_key=p.task_key
	          AND g.tenant_id=p.tenant_id AND g.page_anchor=s.entry_anchor AND g.approved_at=a.reviewed_at
	          AND g.version=a.asset_version AND json_extract(g.trajectory_json,'$.candidate_hash')=l.candidate_hash
	          AND json_extract(g.trajectory_json,'$.verified_result_anchor')=p.page_anchor)
	      OR (p.kind='general_avoidance' AND a.asset_type='control_candidates' AND p.status='active'
	          AND a.asset_id=p.id AND a.asset_version=p.base_version AND a.reviewed_at=p.approved_at AND p.page_anchor=?))
	    AND `+planLearningEnabled+` ORDER BY (p.kind='general_avoidance') DESC,a.reviewed_at DESC,p.id LIMIT 1`,
		t.TaskID, t.TenantID, t.DeviceID, t.TaskKey, t.EntryPackage, t.EntryVersion, t.EntrySigningDigest, t.LearningEpoch,
		len(t.Steps)+1, t.AppPackage, t.PageAnchor, t.PageAnchor).Scan(&payload, &body, &report, &source, &traceHash, &reportHash, &candidateHash, &anchor, &kind, &id)
	if err != nil || ctx.Err() != nil || digest(payload) != candidateHash || digest(report) != reportHash || digest(source) != traceHash {
		return ""
	}
	var prior planV2Trace
	var approved planLessonPayload
	if json.Unmarshal([]byte(source), &prior) != nil || json.Unmarshal([]byte(payload), &approved) != nil ||
		approved.ID != id || approved.TraceHash != traceHash || approved.Tenant != t.TenantID || approved.TaskKey != t.TaskKey ||
		approved.Kind != kind || approved.AppVersion != t.EntryVersion || approved.Package != t.EntryPackage || approved.PageAnchor != anchor {
		return ""
	}
	s, reason := projectPlanSample(prior)
	encoded, e := json.Marshal(s)
	if reason != "" || e != nil || string(encoded) != body || approved.Entry != s.Entry || approved.Risk != s.Risk {
		return ""
	}
	if kind == "workflow_proposal" && !entry {
		// The active run may take a different valid path. Never force it
		// back on course; drop advice if the observed prefix has drifted.
		if len(t.Steps) >= len(s.Actions) || t.PageAnchor == s.Anchor {
			return ""
		}
		for i, step := range t.Steps {
			a := s.Actions[i]
			if step.Result != a.Effect || step.ActionType != a.Type || step.AppPackage != t.EntryPackage ||
				step.PageAnchor != a.After || step.BeforeAnchor != a.Before || step.TargetResource != a.Target {
				return ""
			}
		}
	}
	h := s.render(approved.Lesson)
	if h != approved.Hint || !reviewedHint(h) || scrubUpload(h) != h || utf8.RuneCountInString(h) > 800 || ctx.Err() != nil {
		return ""
	}
	return h
}
