package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"sort"
	"strings"
)

// A decision is not a mutable preference. The only transitions for one
// task+purpose are absent -> signed grant -> permanent withdrawal. Independent
// grants on other purposes never inherit its scope, epoch or expiry.
func knowledgeDecisionEpochTx(ctx context.Context, tx *sql.Tx, taskID, purpose string) (int64, error) {
	var n int64
	err := tx.QueryRowContext(ctx, `SELECT COALESCE(MAX(epoch),0) FROM control_knowledge_decisions
      WHERE task_id=? AND purpose=?`, taskID, purpose).Scan(&n)
	return n, err
}

// A user may withdraw after the task ends or the original permission expires.
// Do not require a current grant, running claim or the old software version
// to withdraw. M2 authenticates the current owner and binds this original PM
// version into the new, single-purpose signed withdrawal.
func knowledgeDecisionTargetVersionTx(ctx context.Context, tx *sql.Tx, taskID, purpose string) (string, error) {
	var version string
	err := tx.QueryRowContext(ctx, `SELECT k.app_version FROM control_knowledge_consents k
      JOIN control_knowledge_decisions d ON d.receipt_id=k.receipt_id AND d.choice='grant'
      WHERE d.task_id=? AND d.purpose=? AND k.task_id=d.task_id AND k.purpose=d.purpose`,
		taskID, purpose).Scan(&version)
	return version, err
}

// Called ONLY by the verified challenge consumer. Challenge consumption,
// immutable retry ACK, proof projection, consent or tombstone and head update
// all share the same SQLite write transaction. A client-provided hash,
// admin action, old approval or a completed rating cannot reach this issuer.
func (s *controlStore) applyKnowledgeDecisionTx(ctx context.Context, tx *sql.Tx, v verifiedKnowledgeDecision) (int64, int64, error) {
	deny := errKnowledgeDecisionDenied
	if !s.knowledgeCurrentTx(ctx, tx) || !knowledgeDecisionID.MatchString(v.DecisionID) ||
		!validDigest(v.ProofDigest) || !validDigest(v.ScopeDigest) || !validDigest(v.KeyID) ||
		!validTenantID(v.Tenant) || v.User == "" || v.Device == "" || v.Now < 1 || v.TermsVersion != 1 ||
		!knowledgeVersion(v.TargetVersion) || !workflowIDPattern.MatchString(v.TaskID) ||
		(v.Purpose != "distill" && v.Purpose != "private_reuse" && v.Purpose != "audit_export") ||
		v.ProofDigest == strings.Repeat("0", 64) || v.ScopeDigest == strings.Repeat("0", 64) {
		return 0, 0, deny
	}
	prior, err := knowledgeDecisionEpochTx(ctx, tx, v.TaskID, v.Purpose)
	if err != nil || prior != v.PriorEpoch {
		return 0, 0, deny
	}
	next := prior + 1
	var task controlTask
	// Require the actual, uncommitted M2 ACK and key. Never infer a tenant,
	// binding, intent or package from the HTTP JSON. The ACK alone is NOT
	// sufficient to build knowledge: the verified decision must also commit.
	err = tx.QueryRowContext(ctx, `SELECT t.id,t.status,t.workflow_id,t.workflow_version,t.request_hash
      FROM control_tasks t JOIN control_devices d ON d.id=t.device_id AND d.tenant_id=t.tenant_id AND d.revoked=0
      JOIN control_users u ON u.id=d.user_id AND u.tenant_id=t.tenant_id
      JOIN control_knowledge_device_keys k ON k.device_id=d.id AND k.user_id=u.id AND k.tenant_id=t.tenant_id
      JOIN control_knowledge_decision_acks a ON a.key_id=k.key_id AND a.task_id=t.id
      WHERE t.id=? AND d.id=? AND t.tenant_id=? AND u.id=? AND k.key_id=? AND k.revoked_at IS NULL
      AND k.attested_at<=? AND k.expires_at>unixepoch() AND k.expires_at>=a.expires_at
      AND a.decision_id=? AND a.purpose=? AND a.epoch=? AND a.expires_at=?
      AND NOT EXISTS(SELECT 1 FROM control_knowledge_challenges c WHERE c.decision_id=a.decision_id)`,
		v.TaskID, v.Device, v.Tenant, v.User, v.KeyID, v.Now, v.DecisionID, v.Purpose, next, v.ExpiresAt).
		Scan(&task.ID, &task.Status, &task.WorkflowID, &task.WorkflowVersion, &task.requestHash)
	if err != nil || !validDigest(task.requestHash) {
		return 0, 0, deny
	}
	var receipt string
	switch v.Choice {
	case "grant":
		if prior != 0 || v.ExpiresAt <= v.Now || v.ExpiresAt > v.Now+knowledgeApprovalSeconds ||
			(task.WorkflowID != generalID && task.WorkflowID != "system_device_info") {
			return 0, 0, deny
		}
		wf, e := loadTaskContract(ctx, tx, s, task)
		if e != nil || !v1SettingsRead(wf) || wf.ID != task.WorkflowID || wf.Version != task.WorkflowVersion ||
			(wf.ID == generalID && !generalKeySyntax.MatchString(wf.TaskKey)) || (wf.ID != generalID && wf.TaskKey != "") {
			return 0, 0, deny
		}
		body, e := json.Marshal([]any{"mika/knowledge/receipt/v1", v.DecisionID, v.KeyID, v.ScopeDigest,
			v.ProofDigest, v.TaskID, v.Purpose, next, v.ExpiresAt})
		if e != nil {
			return 0, 0, deny
		}
		receipt = digest(string(body))
		res, e := tx.ExecContext(ctx, `INSERT INTO control_knowledge_consents
          (receipt_id,purpose,terms_version,task_id,tenant_id,user_id,device_id,workflow_id,workflow_version,
           task_key,app_package,app_version,epoch,issued_at,expires_at)
          SELECT ?,?,?,t.id,t.tenant_id,d.user_id,d.id,t.workflow_id,t.workflow_version,?,?,?,?,?,?
          FROM control_tasks t JOIN control_devices d ON d.id=t.device_id AND d.tenant_id=t.tenant_id
          LEFT JOIN control_v1_claim_receipts b ON b.task_id=t.id
          WHERE t.id=? AND t.step_count=0 AND t.created_at<=? AND t.terminal_at IS NULL
          AND ((t.status='QUEUED' AND t.claim_id IS NULL AND t.claimed_at IS NULL AND b.task_id IS NULL AND ?=0)
           OR (t.status='RUNNING' AND t.claimed_at IS NOT NULL AND t.claim_id IS NOT NULL
            AND b.invalidated=0 AND b.state_epoch=1 AND b.state_epoch=?))
          AND NOT EXISTS(SELECT 1 FROM control_feedback f WHERE f.task_id=t.id)
          AND NOT EXISTS(SELECT 1 FROM control_steps s WHERE s.task_id=t.id)
          AND NOT EXISTS(SELECT 1 FROM control_knowledge_consents p WHERE p.task_id=t.id AND p.app_version<>?)`,
			receipt, v.Purpose, v.TermsVersion, wf.TaskKey, wf.Pre.TargetPackage, v.TargetVersion, next, v.Now, v.ExpiresAt,
			task.ID, v.Now, v.ClaimEpoch, v.ClaimEpoch, v.TargetVersion)
		if e != nil {
			return 0, 0, e
		}
		if n, e := res.RowsAffected(); e != nil || n != 1 {
			return 0, 0, deny
		}
	case "revoke":
		if prior != 1 || v.ExpiresAt != 0 || v.ClaimEpoch != 0 {
			return 0, 0, deny
		}
		err = tx.QueryRowContext(ctx, `SELECT k.receipt_id FROM control_knowledge_consents k
          JOIN control_knowledge_decisions d ON d.receipt_id=k.receipt_id AND d.choice='grant'
          WHERE k.task_id=? AND k.purpose=? AND k.tenant_id=? AND k.user_id=? AND k.device_id=?
          AND k.app_version=? AND k.epoch=?`, v.TaskID, v.Purpose, v.Tenant, v.User, v.Device, v.TargetVersion, prior).Scan(&receipt)
		if err != nil {
			return 0, 0, deny
		}
	default:
		return 0, 0, deny
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO control_knowledge_decisions
      (decision_id,task_id,purpose,choice,epoch,receipt_id,key_id,scope_digest,proof_digest,request_hash,claim_epoch,decided_at)
      VALUES(?,?,?,?,?,?,?,?,?,?,?,?)`,
		v.DecisionID, v.TaskID, v.Purpose, v.Choice, next, receipt, v.KeyID, v.ScopeDigest, v.ProofDigest, task.requestHash, v.ClaimEpoch, v.Now)
	if err != nil {
		return 0, 0, err
	}
	var issued, tombstone bool
	if !s.knowledgeCurrentTx(ctx, tx) || tx.QueryRowContext(ctx, `SELECT
      EXISTS(SELECT 1 FROM control_knowledge_issued_consent WHERE receipt_id=?),
      EXISTS(SELECT 1 FROM control_knowledge_revocations WHERE subject_type='consent' AND subject_id=?)`,
		receipt, receipt).Scan(&issued, &tombstone) != nil || issued != (v.Choice == "grant") || tombstone != (v.Choice == "revoke") {
		return 0, 0, deny
	}
	return next, v.ExpiresAt, nil
}

// Only the actual authenticated Settings step can confirm the opt-in version.
// Missing authorization is normal, does not prevent ordinary execution and
// never creates history. A mismatched or missing native version on a granted
// task permanently invalidates that task's knowledge, even if it later reverts.
func (s *controlStore) bindKnowledgeVersionTx(ctx context.Context, tx *sql.Tx, in stepInput, epoch int64) error {
	if epoch < 1 || !s.knowledgeCurrentTx(ctx, tx) {
		return nil
	}
	var exists bool
	err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM control_knowledge_consents WHERE task_id=?)`, in.TaskID).Scan(&exists)
	if err != nil || !exists {
		return err
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
      SELECT 'consent',receipt_id,'source_changed' FROM control_knowledge_consents
      WHERE task_id=? AND app_version<>? ON CONFLICT(subject_type,subject_id) DO NOTHING`, in.TaskID, in.AppVersion)
	if err != nil || !knowledgeVersion(in.AppVersion) || epoch != 1 {
		return err
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO control_knowledge_native_versions(task_id,first_step_id,claim_binding,app_version)
      SELECT t.id,x.step_id,b.binding_hash,? FROM control_tasks t
      JOIN control_steps x ON x.task_id=t.id AND x.step_id=? AND x.finished=0
      JOIN control_v1_claim_receipts b ON b.task_id=t.id AND b.state_epoch=? AND b.invalidated=0
      WHERE t.id=? AND t.status='RUNNING' AND t.step_count=1
      AND EXISTS(SELECT 1 FROM control_knowledge_issued_consent k WHERE k.task_id=t.id AND k.app_version=?)
      AND NOT EXISTS(SELECT 1 FROM control_knowledge_native_versions v WHERE v.task_id=t.id)`,
		in.AppVersion, in.StepID, epoch, in.TaskID, in.AppVersion)
	if err != nil || len(in.Messages) < 2 {
		return err
	}
	return s.bindKnowledgeShapeTx(ctx, tx, in)
}

// Reuse never guesses the current screen from a routing intent, a returned
// answer, a prior step or an arbitrary device-supplied page digest. Compare
// only the bounded set of unambiguous non-sensitive structural IDs & roles in
// an immediate, stable tool acknowledgement of a sealed observation.
func (s *controlStore) bindKnowledgeShapeTx(ctx context.Context, tx *sql.Tx, in stepInput) error {
	var allow bool
	err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM control_knowledge_current_consent
      WHERE task_id=? AND purpose='private_reuse' AND app_version=? AND app_package=?)`,
		in.TaskID, in.AppVersion, settingsPkg).Scan(&allow)
	if err != nil || !allow {
		return err
	}
	echo, tool := in.Messages[len(in.Messages)-2], in.Messages[len(in.Messages)-1]
	if echo.Role != "assistant" || len(echo.ToolCalls) != 1 || tool.Role != "tool" ||
		tool.ToolCallID == "" || tool.ToolCallID != echo.ToolCalls[0].ID {
		return nil
	}
	name := echo.ToolCalls[0].Function.Name
	if name != "phone_observe" && name != "phone_list_elements" {
		return nil
	}
	var raw string
	var outer observed
	if json.Unmarshal(tool.Content, &raw) != nil || len(raw) > 96<<10 || json.Unmarshal([]byte(raw), &outer) != nil ||
		outer.Switched != "" || realJSON(outer.Covered) || realJSON(outer.Chooser) || outer.Settled != nil && !*outer.Settled ||
		outer.Current != "" && outer.Current != settingsPkg || outer.Screen != nil && outer.Screen.Switched != "" {
		return nil
	}
	f, nav, err := guardPreviousFrame(ctx, tx, s, in, settingsPkg)
	if err != nil || nav || f.snap == "" || len(f.ids) == 0 || len(f.ids) > 48 {
		return nil
	}
	ids := make([]string, 0, len(f.ids))
	for id, item := range f.ids {
		if !safeGuardResourceFor(id, settingsPkg) || item.role == "edit" {
			return nil
		}
		ids = append(ids, id)
	}
	sort.Strings(ids)
	data := []string{"mika/knowledge/page/v2", settingsPkg, in.AppVersion}
	members := make([]string, 0, len(ids))
	for _, id := range ids {
		member := knowledgeMember(in.TaskID, in.StepID, id)
		if member == "" {
			return nil
		}
		members = append(members, member)
		data = append(data, id, f.ids[id].role)
	}
	b, e := json.Marshal(members)
	if e != nil || len(b) > 4608 {
		return nil
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO control_knowledge_page_shapes(task_id,step_id,shape_hash,resource_ids)
      VALUES(?,?,?,?)`, in.TaskID, in.StepID, digest(strings.Join(data, "\x00")), string(b))
	return err
}
