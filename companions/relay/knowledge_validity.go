package main

import (
	"context"
	"database/sql"
	_ "embed"
	"errors"
	"fmt"
	"strings"
)

//go:embed knowledge_validity.sql
var knowledgeValiditySchema string

//go:embed learning_v2.sql
var planLearningSchema string

//go:embed knowledge_issuer.sql
var knowledgeIssuerSchema string

// Install after the tenant and scoped-app migrations. All identifiers below
// are source constants, never client-selected names. No grandfathering, no
// mutation of an existing approval and no changes to the operating workflow.
func ensureKnowledgeSchema(ctx context.Context, db *sql.DB) error {
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	// M2's authenticated challenge and registered key schema first. Views
	// must be replaced, not silently retained from a pre-proof migration.
	if _, err = tx.ExecContext(ctx, knowledgeDecisionSchema+"\n"+knowledgeValiditySchema+"\n"+knowledgeIssuerSchema+"\n"+planLearningSchema); err != nil {
		return err
	}
	for _, table := range []string{"consents", "lineage", "reviews", "revocations", "decisions", "native_versions", "publications"} {
		for _, verb := range []string{"UPDATE", "DELETE"} {
			if _, err = tx.ExecContext(ctx, fmt.Sprintf(`CREATE TRIGGER IF NOT EXISTS knowledge_immutable_%[1]s_%[2]s
   BEFORE %[2]s ON control_knowledge_%[1]s BEGIN SELECT RAISE(ABORT,'immutable knowledge record'); END;`, table, verb)); err != nil {
				return err
			}
		}
	}
	// Old table statuses are presentation, not authority. Even an old approval
	// utility cannot publish without the exact, current manual review. A changed
	// body, replacement, deletion or stale source invalidates its whole lineage.
	for _, asset := range []struct{ table, source, version, columns string }{
		{"control_candidates", "id", "base_version", "base_version,kind,payload,signature,source_task,task_key"},
		{"golden_trajectories", "source_cand_id", "version", "source_cand_id,task_key,trajectory_json,version"},
		{"error_taxonomy", "source_cand_id", "version", "source_cand_id,error_code,category,fingerprint_json,action_policy,hint_text,version"},
		{"exception_playbooks", "source_cand_id", "version", "source_cand_id,exception_type,fingerprint_json,recovery_action,recovery_hint,priority,version"},
	} {
		query := fmt.Sprintf(`
 CREATE TRIGGER IF NOT EXISTS knowledge_%[1]s_insert BEFORE INSERT ON %[1]s
 WHEN NEW.status IN ('canary','active')
 OR EXISTS(SELECT 1 FROM control_knowledge_lineage l WHERE l.candidate_id=NEW.%[2]s)
 BEGIN SELECT RAISE(ABORT,'knowledge must originate as a fresh candidate'); END;
 DROP TRIGGER IF EXISTS knowledge_%[1]s_approve;
 CREATE TRIGGER knowledge_%[1]s_approve BEFORE UPDATE OF status,approved_at ON %[1]s
 WHEN NEW.status IN ('canary','active') AND NOT EXISTS(
  SELECT 1 FROM control_knowledge_eligible_reviews a WHERE a.asset_type='%[1]s' AND a.asset_id=NEW.id
   AND a.candidate_id=NEW.%[2]s AND a.asset_version=NEW.%[3]s AND a.stage=NEW.status
   AND a.tenant_id=NEW.tenant_id AND a.reviewed_at=NEW.approved_at)
 BEGIN SELECT RAISE(ABORT,'current scoped review required'); END;
 CREATE TRIGGER IF NOT EXISTS knowledge_%[1]s_publish_once AFTER UPDATE OF status,approved_at ON %[1]s
 WHEN NEW.status IN ('canary','active')
 BEGIN
 INSERT INTO control_knowledge_publications(review_ref)
 VALUES((SELECT r.review_ref FROM control_knowledge_reviews r
 WHERE r.asset_type='%[1]s' AND r.asset_id=NEW.id AND r.stage=NEW.status
 AND r.reviewed_at=NEW.approved_at AND r.candidate_id=NEW.%[2]s AND r.asset_version=NEW.%[3]s
 ORDER BY r.seq DESC LIMIT 1));
 END;
 CREATE TRIGGER IF NOT EXISTS knowledge_%[1]s_update BEFORE UPDATE OF id,tenant_id,workflow_id,app_package,page_anchor,created_at,%[4]s ON %[1]s
 WHEN EXISTS(SELECT 1 FROM control_knowledge_lineage l WHERE l.candidate_id IN (OLD.%[2]s,NEW.%[2]s))
 BEGIN SELECT RAISE(ABORT,'sealed knowledge is immutable; revoke and recollect'); END;
 CREATE TRIGGER IF NOT EXISTS knowledge_%[1]s_remove AFTER DELETE ON %[1]s
 BEGIN
 INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
 SELECT 'candidate',candidate_id,'source_removed' FROM control_knowledge_lineage WHERE candidate_id=OLD.%[2]s
 ON CONFLICT(subject_type,subject_id) DO NOTHING;
 END;
 CREATE TRIGGER IF NOT EXISTS knowledge_%[1]s_stale AFTER UPDATE OF status ON %[1]s
 WHEN NEW.status IN ('stale','revoked','quarantined','archived','superseded','rolled_back')
 BEGIN
 INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
 SELECT 'candidate',candidate_id,'stale' FROM control_knowledge_lineage WHERE candidate_id=OLD.%[2]s
 ON CONFLICT(subject_type,subject_id) DO NOTHING;
 END;`, asset.table, asset.source, asset.version, asset.columns)
		if _, err = tx.ExecContext(ctx, query); err != nil {
			return err
		}
	}
	return tx.Commit()
}

// A missing version is never a wildcard. Protocol strings such as "unknown"
// and "unavailable" are not evidence of app compatibility.
func knowledgeVersion(v string) bool {
	if !safeVersion(v) || strings.Trim(v, "0.") == "" {
		return false
	}
	return strings.ContainsAny(v, "123456789")
}

// Advice is selected in the caller's step transaction. No process cache or
// public fallback. Both source and consumer must permit this exact purpose,
// user, tenant, live task, app version and contract generation. Resolving to
// nothing leaves the normal safe inference path intact.
func knowledgeRead(table string) string {
	var alias, source, version string
	switch table {
	case "control_candidates":
		alias, source, version = "p", "id", "base_version"
	case "golden_trajectories":
		alias, source, version = "g", "source_cand_id", "version"
	case "error_taxonomy", "exception_playbooks":
		alias, source, version = table, "source_cand_id", "version"
	default:
		panic("invalid internal knowledge table")
	}
	return fmt.Sprintf(`EXISTS(
 SELECT 1 FROM control_knowledge_live_reviews a JOIN control_knowledge_current_consent live
 ON live.task_id=? AND live.purpose='private_reuse' AND live.app_version=? AND live.app_version=a.app_version
 AND live.user_id=a.user_id AND live.device_id=a.device_id AND live.tenant_id=a.tenant_id AND live.app_package=a.app_package
 AND live.task_key=a.task_key AND live.workflow_id=a.workflow_id AND live.workflow_version=a.base_version
 JOIN control_tasks run ON run.id=live.task_id AND run.status='RUNNING'
 WHERE a.asset_type='%[1]s' AND a.asset_id=%[2]s.id AND a.candidate_id=%[2]s.%[3]s
 AND a.stage=%[2]s.status AND a.asset_version=%[2]s.%[4]s AND a.reviewed_at=%[2]s.approved_at
 AND a.tenant_id=%[2]s.tenant_id AND a.workflow_id=%[2]s.workflow_id AND a.app_package=%[2]s.app_package
 AND ((a.page_anchor=%[2]s.page_anchor AND EXISTS (
       SELECT 1 FROM control_knowledge_page_shapes curr JOIN control_steps s ON s.task_id=curr.task_id AND s.step_id=curr.step_id
       WHERE curr.task_id=live.task_id AND s.finished=0 AND curr.shape_hash=a.shape_hash
        AND s.rowid=(SELECT MAX(last.rowid) FROM control_steps last WHERE last.task_id=live.task_id)
        AND EXISTS(SELECT 1 FROM json_each(curr.resource_ids) j
         WHERE j.value=mika_knowledge_member(curr.task_id,curr.step_id,a.page_anchor))))
  OR (a.workflow_id='general_explore' AND a.asset_type='golden_trajectories' AND run.step_count=1
      AND %[2]s.page_anchor='entry:com.wangzan101.mika/dashboard_v1')))`, table, alias, source, version)
}

type knowledgeOrigin struct {
	receipt, tenant, reportHash string
	feedbackAt                  int64
}

type knowledgeQuery interface {
	QueryRowContext(context.Context, string, ...any) *sql.Row
}

// Recheck just before planner egress and once more in the candidate commit.
// The digest prevents a changed feedback packet from inheriting an earlier
// result. A superseding grant cannot retroactively authorize in-flight work.
func (o knowledgeOrigin) current(ctx context.Context, q knowledgeQuery, task string) (bool, error) {
	var raw string
	err := q.QueryRowContext(ctx, `SELECT f.report FROM control_feedback f
 JOIN control_knowledge_current_consent k ON k.task_id=f.task_id AND k.purpose='distill'
 AND k.app_package=f.package_name AND k.app_version=f.target_app_version
 JOIN control_tasks t ON t.id=f.task_id AND t.status IN ('VERIFIED_DONE','PARTIAL_DONE','FALSE_DONE','FAILED','OUT_OF_SCOPE','CANCELLED')
 WHERE f.task_id=? AND k.receipt_id=? AND f.stored_at=? AND f.worker_status='pending'`, task, o.receipt, o.feedbackAt).Scan(&raw)
	if errors.Is(err, sql.ErrNoRows) {
		return false, nil
	}
	return err == nil && digest(raw) == o.reportHash, err
}

func (o knowledgeOrigin) seal(ctx context.Context, tx *sql.Tx, sourceID string, payload []byte) error {
	result, err := tx.ExecContext(ctx, `INSERT INTO control_knowledge_lineage
 (candidate_id,receipt_id,feedback_at,report_hash,candidate_hash,created_at,expires_at)
 SELECT p.id,k.receipt_id,?,?,?,p.created_at,MIN(k.expires_at,p.created_at+2592000)
 FROM control_candidates p JOIN control_knowledge_current_consent k ON k.task_id=p.source_task AND k.purpose='distill'
 AND k.tenant_id=p.tenant_id AND k.app_package=p.app_package AND k.task_key=p.task_key
 AND k.workflow_id=p.workflow_id AND k.workflow_version=p.base_version
 WHERE p.id=? AND k.receipt_id=? AND p.status='candidate' AND p.created_at>=k.issued_at AND p.created_at<k.expires_at`,
		o.feedbackAt, o.reportHash, digest(string(payload)), sourceID, o.receipt)
	if err != nil {
		return err
	}
	if n, e := result.RowsAffected(); e != nil || n != 1 {
		return errors.New("knowledge provenance changed")
	}
	return nil
}
