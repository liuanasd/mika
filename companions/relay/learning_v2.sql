-- Separate plan-v2 binding. The authority remains the enrolled hardware key,
-- single-use signed purpose, append-only decision ledger and external witness.
-- A checkbox, control receipt, admin review or successful task is not a grant.
CREATE TABLE IF NOT EXISTS control_plan_learning_grants (
 receipt_id TEXT PRIMARY KEY REFERENCES control_knowledge_consents(receipt_id),
 task_id TEXT NOT NULL, purpose TEXT NOT NULL CHECK(purpose IN('distill','private_reuse')),
 app_signer TEXT NOT NULL CHECK(length(app_signer)=64 AND app_signer NOT GLOB '*[^0-9a-f]*'),
 learning_epoch INTEGER NOT NULL CHECK(learning_epoch>0), revision INTEGER NOT NULL CHECK(revision=1),
 binding_hash TEXT NOT NULL CHECK(length(binding_hash)=64), UNIQUE(task_id,purpose)
) STRICT;
CREATE TRIGGER IF NOT EXISTS plan_learning_no_replace BEFORE INSERT ON control_plan_learning_grants
 WHEN EXISTS(SELECT 1 FROM control_plan_learning_grants WHERE receipt_id=NEW.receipt_id
     OR (task_id=NEW.task_id AND purpose=NEW.purpose))
 BEGIN SELECT RAISE(ABORT,'plan grant conflict'); END;
CREATE TRIGGER IF NOT EXISTS plan_learning_no_update BEFORE UPDATE ON control_plan_learning_grants
 BEGIN SELECT RAISE(ABORT,'plan grant is immutable'); END;
CREATE TRIGGER IF NOT EXISTS plan_learning_no_delete BEFORE DELETE ON control_plan_learning_grants
 BEGIN SELECT RAISE(ABORT,'plan grant is immutable'); END;
CREATE TABLE IF NOT EXISTS control_plan_learning_jobs (
 task_id TEXT PRIMARY KEY, receipt_id TEXT NOT NULL UNIQUE REFERENCES control_plan_learning_grants(receipt_id),
 status TEXT NOT NULL DEFAULT 'pending' CHECK(status IN('pending','distilled','ineligible','failed','withdrawn')),
 attempts INTEGER NOT NULL DEFAULT 0 CHECK(attempts BETWEEN 0 AND 3), retry_at INTEGER NOT NULL DEFAULT 0,
 cause TEXT NOT NULL DEFAULT '' CHECK(length(cause)<=40), queued_at INTEGER NOT NULL DEFAULT(unixepoch())
) STRICT;
CREATE INDEX IF NOT EXISTS plan_learning_pending ON control_plan_learning_jobs(retry_at,queued_at) WHERE status='pending';

-- Stage 1: a compact, non-executable evidence projection, never the supplied
-- request, app labels, model output, values, screenshots or action arguments.
CREATE TABLE IF NOT EXISTS control_plan_learning_samples (
 task_id TEXT PRIMARY KEY, receipt_id TEXT UNIQUE NOT NULL REFERENCES control_plan_learning_grants(receipt_id),
 report_hash TEXT NOT NULL CHECK(length(report_hash)=64),
 app_package TEXT NOT NULL, entry_anchor TEXT NOT NULL, verified_anchor TEXT NOT NULL,
 trace_hash TEXT NOT NULL CHECK(length(trace_hash)=64),
 kind TEXT NOT NULL CHECK(kind IN('workflow_proposal','general_avoidance')),
 body TEXT NOT NULL CHECK(length(body)<=24576 AND json_valid(body) AND json_type(body)='object'),
 created_at INTEGER NOT NULL DEFAULT(unixepoch())
) STRICT;
CREATE TRIGGER IF NOT EXISTS plan_sample_no_update BEFORE UPDATE ON control_plan_learning_samples
 BEGIN SELECT RAISE(ABORT,'plan sample is immutable'); END;
CREATE TRIGGER IF NOT EXISTS plan_sample_no_replace BEFORE INSERT ON control_plan_learning_samples
 WHEN EXISTS(SELECT 1 FROM control_plan_learning_samples WHERE task_id=NEW.task_id OR receipt_id=NEW.receipt_id)
 BEGIN SELECT RAISE(ABORT,'plan sample conflict'); END;
CREATE TRIGGER IF NOT EXISTS plan_learning_withdraw AFTER INSERT ON control_knowledge_revocations
 WHEN NEW.subject_type='consent' AND EXISTS(SELECT 1 FROM control_plan_learning_grants WHERE receipt_id=NEW.subject_id)
 BEGIN
 UPDATE control_plan_learning_jobs SET status='withdrawn',cause='CONSENT_WITHDRAWN' WHERE receipt_id=NEW.subject_id;
 DELETE FROM control_plan_learning_samples WHERE receipt_id=NEW.subject_id;
 END;
CREATE TRIGGER IF NOT EXISTS plan_sample_removed AFTER DELETE ON control_plan_learning_samples
 BEGIN
 INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
 SELECT 'candidate',id,'source_removed' FROM control_candidates WHERE source_task=OLD.task_id
 ON CONFLICT(subject_type,subject_id) DO NOTHING;
 END;
CREATE TRIGGER IF NOT EXISTS plan_evidence_changed AFTER UPDATE OF trace_json,state,invalidated,binding_hash ON control_plan_v2
 WHEN NEW.invalidated<>0 OR NEW.binding_hash IS NOT OLD.binding_hash
 OR (OLD.state IN('VERIFIED_DONE','FAILED','CANCELLED','UNKNOWN') AND
     (OLD.trace_json IS NOT NEW.trace_json OR OLD.state IS NOT NEW.state))
 OR (json_extract(OLD.trace_json,'$.LearningAllowed')=1 AND json_extract(NEW.trace_json,'$.LearningAllowed') IS NOT 1)
 OR (json_extract(OLD.trace_json,'$.ReuseAllowed')=1 AND json_extract(NEW.trace_json,'$.ReuseAllowed') IS NOT 1)
 BEGIN
 INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
 SELECT 'consent',receipt_id,'source_changed' FROM control_plan_learning_grants WHERE task_id=OLD.task_id
 AND (NEW.invalidated<>0 OR NEW.binding_hash IS NOT OLD.binding_hash OR OLD.state IN('VERIFIED_DONE','FAILED','CANCELLED','UNKNOWN')
      OR (purpose='distill' AND json_extract(NEW.trace_json,'$.LearningAllowed') IS NOT 1)
      OR (purpose='private_reuse' AND json_extract(NEW.trace_json,'$.ReuseAllowed') IS NOT 1))
 ON CONFLICT(subject_type,subject_id) DO NOTHING;
 END;
CREATE TRIGGER IF NOT EXISTS plan_evidence_removed AFTER DELETE ON control_plan_v2
 BEGIN
 INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
 SELECT 'consent',receipt_id,'source_removed' FROM control_plan_learning_grants WHERE task_id=OLD.task_id
 ON CONFLICT(subject_type,subject_id) DO NOTHING;
 END;

-- Do not mutate/replace a grant or extend its original lifetime on steering.
CREATE TABLE IF NOT EXISTS control_plan_consent_extensions(
 receipt_id TEXT NOT NULL REFERENCES control_plan_learning_grants(receipt_id),
 revision INTEGER NOT NULL CHECK(revision BETWEEN 2 AND 33),
 proof_hash TEXT NOT NULL UNIQUE CHECK(length(proof_hash)=64 AND proof_hash NOT GLOB '*[^0-9a-f]*'),
 at_time INTEGER NOT NULL CHECK(at_time>0),
 PRIMARY KEY(receipt_id,revision)
) STRICT;
CREATE TRIGGER IF NOT EXISTS consent_extension_once BEFORE INSERT ON control_plan_consent_extensions
 WHEN NEW.revision<>2+(SELECT COUNT(*) FROM control_plan_consent_extensions WHERE receipt_id=NEW.receipt_id)
 OR EXISTS(SELECT 1 FROM control_plan_consent_extensions WHERE proof_hash=NEW.proof_hash)
 BEGIN SELECT RAISE(ABORT,'non-sequential revision'); END;
CREATE TRIGGER IF NOT EXISTS consent_extension_fix BEFORE UPDATE ON control_plan_consent_extensions
 BEGIN SELECT RAISE(ABORT,'immutable revision'); END;
CREATE TRIGGER IF NOT EXISTS consent_extension_keep BEFORE DELETE ON control_plan_consent_extensions
 BEGIN SELECT RAISE(ABORT,'immutable revision'); END;
CREATE TRIGGER IF NOT EXISTS consent_extension_head AFTER INSERT ON control_plan_consent_extensions
 BEGIN
 UPDATE control_knowledge_head SET generation=generation+1,marker=lower(hex(randomblob(32))) WHERE singleton=1 AND frozen=0;
 SELECT CASE WHEN NOT EXISTS(SELECT 1 FROM control_knowledge_head h WHERE h.singleton=1 AND h.frozen=0
  AND mika_knowledge_match(h.generation,h.marker)=1) THEN RAISE(ABORT,'knowledge authority unavailable') END;
 END;
DROP VIEW IF EXISTS control_plan_learning_reviewable;
DROP VIEW IF EXISTS control_plan_learning_live;
CREATE VIEW control_plan_learning_live AS
 SELECT k.*,g.app_signer,g.learning_epoch,json_extract(v.trace_json,'$.Revision') AS revision FROM control_plan_learning_grants g
 JOIN control_knowledge_consents k ON k.receipt_id=g.receipt_id AND k.task_id=g.task_id AND k.purpose=g.purpose
 JOIN control_tasks t ON t.id=k.task_id AND t.tenant_id=k.tenant_id AND t.device_id=k.device_id
  AND t.workflow_id=k.workflow_id AND t.workflow_version=k.workflow_version AND t.claim_id=t.id
 JOIN control_general_routes r ON r.task_id=t.id AND r.action='native_plan_v2' AND r.app_package=k.app_package AND r.task_key=k.task_key
 JOIN control_plan_v2 v ON v.task_id=t.id AND v.invalidated=0 AND v.binding_hash=g.binding_hash AND v.state=t.status
 JOIN control_knowledge_decisions proof ON proof.receipt_id=g.receipt_id AND proof.choice='grant' AND proof.epoch=1
  AND proof.task_id=t.id AND proof.request_hash=t.request_hash AND proof.decided_at=k.issued_at AND proof.purpose=k.purpose
 JOIN control_knowledge_decision_acks a ON a.decision_id=proof.decision_id AND a.task_id=t.id
  AND a.key_id=proof.key_id AND a.epoch=k.epoch AND a.purpose=k.purpose AND a.expires_at=k.expires_at
 JOIN control_knowledge_device_keys auth ON auth.key_id=proof.key_id AND auth.tenant_id=k.tenant_id
  AND auth.user_id=k.user_id AND auth.device_id=k.device_id AND auth.revoked_at IS NULL
  AND auth.attested_at<=k.issued_at AND auth.expires_at>=k.expires_at
 JOIN control_devices d ON d.id=k.device_id AND d.tenant_id=k.tenant_id AND d.user_id=k.user_id AND d.revoked=0
 JOIN control_users u ON u.id=d.user_id AND u.tenant_id=d.tenant_id
 WHERE k.tenant_id NOT IN ('','global','default') AND k.workflow_id='general_explore' AND k.workflow_version=2
 AND k.epoch=1 AND k.terms_version=1 AND k.issued_at>=t.created_at AND k.issued_at<=unixepoch()
 AND k.expires_at<=k.issued_at+604800 AND k.expires_at>unixepoch()
 AND length(v.trace_json)<=32768 AND json_extract(v.trace_json,'$.Revision')=g.revision+
 (SELECT count(*) FROM control_plan_consent_extensions ext WHERE ext.receipt_id=g.receipt_id
  AND ext.at_time>=k.issued_at AND ext.at_time<k.expires_at AND ext.revision<=json_extract(v.trace_json,'$.Revision'))
 AND json_extract(v.trace_json,'$.EntrySigningDigest')=g.app_signer AND json_extract(v.trace_json,'$.EntryVersion')=k.app_version
 AND json_extract(v.trace_json,'$.EntryPackage')=k.app_package AND json_extract(v.trace_json,'$.EntryAnchor')=k.app_package
 AND json_extract(v.trace_json,'$.TaskKey')=k.task_key AND json_extract(v.trace_json,'$.TaskID')=t.id
 AND json_extract(v.trace_json,'$.TenantID')=k.tenant_id AND json_extract(v.trace_json,'$.DeviceID')=k.device_id
 AND json_extract(v.trace_json,'$.LearningEpoch')=g.learning_epoch
 AND ((g.purpose='distill' AND json_extract(v.trace_json,'$.LearningAllowed')=1)
      OR (g.purpose='private_reuse' AND json_extract(v.trace_json,'$.ReuseAllowed')=1))
 AND auth.key_policy='p256_hw_strong_biometric_per_use_v1'
 AND mika_knowledge_key_ok(d.tenant_id,d.user_id,d.id,d.token_hash,d.fingerprint_hash,
   auth.binding_hash,auth.key_id,auth.attestation_digest,auth.spki_der)=1
 AND EXISTS(SELECT 1 FROM control_knowledge_head WHERE singleton=1 AND frozen=0 AND mika_knowledge_match(generation,marker)=1)
 AND NOT EXISTS(SELECT 1 FROM control_knowledge_decisions w WHERE w.receipt_id=k.receipt_id AND w.choice='revoke')
 AND NOT EXISTS(SELECT 1 FROM control_knowledge_revocations b WHERE b.subject_type='consent' AND b.subject_id=k.receipt_id);

-- Same output contract as the previous reviewable view, but only native-plan
-- facts. The old transport does not become authority for a new execution.
CREATE VIEW control_plan_learning_reviewable AS
 SELECT p.id AS candidate_id,p.kind,p.source_task,p.page_anchor,p.base_version,p.workflow_id,p.tenant_id,
        p.app_package,p.task_key,d.user_id,d.device_id,d.app_version,k.receipt_id,l.candidate_hash,l.report_hash,
        s.trace_hash AS shape_hash,l.created_at,MIN(l.expires_at,d.expires_at,k.expires_at) AS expires_at
 FROM control_candidates p JOIN control_knowledge_lineage l ON l.candidate_id=p.id AND l.created_at=p.created_at
 JOIN control_plan_learning_live d ON d.task_id=p.source_task AND d.receipt_id=l.receipt_id AND d.purpose='distill'
  AND d.tenant_id=p.tenant_id AND d.task_key=p.task_key AND d.app_package=p.app_package
  AND d.workflow_id=p.workflow_id AND d.workflow_version=p.base_version
 JOIN control_plan_learning_live k ON k.task_id=d.task_id AND k.purpose='private_reuse'
  AND k.user_id=d.user_id AND k.app_signer=d.app_signer AND k.app_version=d.app_version AND k.learning_epoch=d.learning_epoch
 JOIN control_plan_learning_jobs j ON j.task_id=d.task_id AND j.receipt_id=d.receipt_id AND j.status='distilled'
 JOIN control_plan_learning_samples s ON s.task_id=j.task_id AND s.receipt_id=j.receipt_id AND s.kind=p.kind
  AND s.verified_anchor=p.page_anchor AND s.app_package=p.app_package AND s.report_hash=l.report_hash
 JOIN control_feedback f ON f.task_id=d.task_id AND f.stored_at=l.feedback_at AND f.package_name=p.app_package
  AND f.target_app_version=d.app_version AND f.worker_status='v2_recorded'
 JOIN control_tasks t ON t.id=d.task_id AND t.status=f.status
 WHERE p.status IN('candidate','active') AND l.created_at<=unixepoch() AND l.expires_at>unixepoch()
 AND substr(p.page_anchor,1,length(p.app_package)+4)=p.app_package||':id/'
 AND NOT EXISTS(SELECT 1 FROM control_knowledge_revocations b WHERE b.subject_type='candidate' AND b.subject_id=p.id)
 AND NOT EXISTS(SELECT 1 FROM control_task_user_ratings u WHERE u.task_id=t.id AND u.rating='not_as_expected')
 AND ((p.kind='workflow_proposal' AND t.status='VERIFIED_DONE') OR (p.kind='general_avoidance' AND t.status='FAILED'));
