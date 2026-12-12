-- Append-only evidence. Empty by default: neither an
-- authenticated upload, a rating, an administrator review, nor legacy status
-- establishes consent. No prompt, report body or consent document is copied.
CREATE TABLE IF NOT EXISTS control_knowledge_consents (
 receipt_id TEXT PRIMARY KEY NOT NULL CHECK(length(receipt_id)=64 AND receipt_id NOT GLOB '*[^0-9a-f]*'),
 purpose TEXT NOT NULL CHECK(purpose IN ('distill','private_reuse','audit_export')),
 terms_version INTEGER NOT NULL CHECK(terms_version=1),
 task_id TEXT NOT NULL, tenant_id TEXT NOT NULL CHECK(tenant_id NOT IN ('','global')),
 user_id TEXT NOT NULL, device_id TEXT NOT NULL, workflow_id TEXT NOT NULL,
 workflow_version INTEGER NOT NULL CHECK(workflow_version>0), task_key TEXT NOT NULL,
 app_package TEXT NOT NULL, app_version TEXT NOT NULL CHECK(length(app_version) BETWEEN 1 AND 80),
 epoch INTEGER NOT NULL CHECK(epoch>0), issued_at INTEGER NOT NULL CHECK(issued_at>0),
 expires_at INTEGER NOT NULL CHECK(expires_at>issued_at AND expires_at<=issued_at+2592000),
 UNIQUE(task_id,purpose,epoch)
) STRICT;

CREATE TABLE IF NOT EXISTS control_knowledge_lineage (
 candidate_id TEXT PRIMARY KEY NOT NULL, receipt_id TEXT NOT NULL,
 feedback_at INTEGER NOT NULL, report_hash TEXT NOT NULL CHECK(length(report_hash)=64),
 candidate_hash TEXT NOT NULL CHECK(length(candidate_hash)=64),
 created_at INTEGER NOT NULL, expires_at INTEGER NOT NULL CHECK(expires_at>created_at AND expires_at<=created_at+2592000)
) STRICT;
CREATE INDEX IF NOT EXISTS knowledge_consent_lineage ON control_knowledge_lineage(receipt_id);

CREATE TABLE IF NOT EXISTS control_knowledge_reviews (
 seq INTEGER PRIMARY KEY AUTOINCREMENT,
 review_ref TEXT NOT NULL UNIQUE CHECK(length(review_ref)=64 AND review_ref NOT GLOB '*[^0-9a-f]*'),
 asset_type TEXT NOT NULL CHECK(asset_type IN ('golden_trajectories','control_candidates','exception_playbooks','error_taxonomy')),
 asset_id TEXT NOT NULL, asset_version INTEGER NOT NULL CHECK(asset_version>0),
 candidate_id TEXT NOT NULL, receipt_id TEXT NOT NULL,
 stage TEXT NOT NULL CHECK(stage IN ('canary','active')),
 reviewed_at INTEGER NOT NULL, expires_at INTEGER NOT NULL CHECK(expires_at>reviewed_at AND expires_at<=reviewed_at+604800)
) STRICT;
CREATE INDEX IF NOT EXISTS knowledge_latest_review ON control_knowledge_reviews(asset_type,asset_id,seq DESC);
CREATE INDEX IF NOT EXISTS knowledge_source_review ON control_knowledge_reviews(candidate_id);

-- No cascading foreign keys: deleting a source must not delete its revocation.
CREATE TABLE IF NOT EXISTS control_knowledge_revocations (
 revocation_epoch INTEGER PRIMARY KEY AUTOINCREMENT,
 subject_type TEXT NOT NULL CHECK(subject_type IN ('consent','candidate')),
 subject_id TEXT NOT NULL,
 reason TEXT NOT NULL CHECK(reason IN ('operator','withdrawn','source_changed','source_removed','stale','authority_changed')),
 revoked_at INTEGER NOT NULL DEFAULT (unixepoch()),
 UNIQUE(subject_type,subject_id)
) STRICT;

-- The authority for each purpose is the latest generation, not the latest
-- *usable* generation. Expiry/revocation can never fall back to an older one.
DROP VIEW IF EXISTS control_knowledge_live_reviews;
DROP VIEW IF EXISTS control_knowledge_eligible_reviews;
DROP VIEW IF EXISTS control_knowledge_reviewable;
DROP VIEW IF EXISTS control_knowledge_current_consent;
DROP VIEW IF EXISTS control_knowledge_issued_consent;
-- Only for a duplicate signed ACK and version binding. This view alone is
-- deliberately insufficient for learning, export, approval or retrieval.
CREATE VIEW control_knowledge_issued_consent AS
 SELECT k.* FROM control_knowledge_consents k
 JOIN control_tasks t ON t.id=k.task_id AND t.tenant_id=k.tenant_id AND t.device_id=k.device_id
  AND t.workflow_id=k.workflow_id AND t.workflow_version=k.workflow_version
 JOIN control_knowledge_decisions proof ON proof.receipt_id=k.receipt_id AND proof.choice='grant'
  AND proof.task_id=k.task_id AND proof.purpose=k.purpose AND proof.epoch=k.epoch
  AND proof.request_hash=t.request_hash AND proof.decided_at=k.issued_at
 JOIN control_knowledge_device_keys auth ON auth.key_id=proof.key_id AND auth.tenant_id=k.tenant_id
  AND auth.user_id=k.user_id AND auth.device_id=k.device_id AND auth.revoked_at IS NULL
  AND auth.attested_at<=k.issued_at AND auth.expires_at>=k.expires_at AND auth.expires_at>unixepoch()
 JOIN control_knowledge_decision_acks ack ON ack.decision_id=proof.decision_id AND ack.task_id=k.task_id
  AND ack.key_id=proof.key_id AND ack.purpose=k.purpose AND ack.epoch=k.epoch AND ack.expires_at=k.expires_at
 JOIN control_devices d ON d.id=k.device_id AND d.tenant_id=k.tenant_id AND d.user_id=k.user_id AND d.revoked=0
 JOIN control_users u ON u.id=d.user_id AND u.tenant_id=k.tenant_id
 WHERE k.issued_at>=t.created_at AND k.issued_at<=unixepoch() AND k.expires_at>unixepoch()
 AND EXISTS(SELECT 1 FROM control_knowledge_head WHERE singleton=1 AND frozen=0 AND mika_knowledge_match(generation,marker)=1)
 AND NOT EXISTS(SELECT 1 FROM control_knowledge_decisions w WHERE w.receipt_id=k.receipt_id AND w.choice='revoke')
 AND k.app_package='com.android.settings' AND k.workflow_id IN ('general_explore','system_device_info')
 AND k.terms_version=1 AND k.expires_at<=k.issued_at+604800
 AND auth.key_policy='p256_hw_strong_biometric_per_use_v1'
 AND mika_knowledge_key_ok(d.tenant_id,d.user_id,d.id,d.token_hash,d.fingerprint_hash,
   auth.binding_hash,auth.key_id,auth.attestation_digest,auth.spki_der)=1
 AND k.epoch=(SELECT MAX(n.epoch) FROM control_knowledge_consents n WHERE n.task_id=k.task_id AND n.purpose=k.purpose)
 AND NOT EXISTS (SELECT 1 FROM control_knowledge_revocations b WHERE b.subject_type='consent' AND b.subject_id=k.receipt_id)
 AND ((t.workflow_id<>'general_explore' AND k.task_key='') OR EXISTS (
  SELECT 1 FROM control_general_routes r WHERE t.workflow_id='general_explore' AND r.task_id=t.id
   AND r.task_key=k.task_key AND r.app_package=k.app_package AND length(k.task_key)>0
   AND r.action='' AND r.anchor=''));

CREATE VIEW control_knowledge_current_consent AS
 SELECT k.* FROM control_knowledge_issued_consent k
 JOIN control_tasks t ON t.id=k.task_id
 JOIN control_knowledge_native_versions nv ON nv.task_id=t.id AND nv.app_version=k.app_version
 JOIN control_v1_claim_receipts b ON b.task_id=t.id AND b.invalidated=0 AND b.binding_hash=nv.claim_binding
 JOIN control_steps s ON s.task_id=t.id AND s.step_id=nv.first_step_id
 WHERE (t.status='RUNNING' OR (s.finished=1 AND length(s.response)>0))
 AND (t.status<>'RUNNING' OR b.state_epoch=1)
 AND s.rowid=(SELECT MIN(i.rowid) FROM control_steps i WHERE i.task_id=t.id)
 AND s.started_at>=k.issued_at;

-- Use the same view for human publication and live advice. A source needs
-- both a valid processing grant (pinned at inference) and a *separate* reuse
-- grant. The consuming task has its own independent live check in Go.
CREATE VIEW IF NOT EXISTS control_knowledge_reviewable AS
 SELECT p.id AS candidate_id,p.kind,p.source_task,p.page_anchor,p.base_version,p.workflow_id,p.tenant_id,
        p.app_package,p.task_key,d.user_id,d.device_id,d.app_version,k.receipt_id,l.candidate_hash,l.report_hash,
        shape.shape_hash,
        l.created_at,MIN(l.expires_at,d.expires_at,k.expires_at) AS expires_at
 FROM control_candidates p
 JOIN control_knowledge_lineage l ON l.candidate_id=p.id AND l.created_at=p.created_at
 JOIN control_knowledge_current_consent d ON d.receipt_id=l.receipt_id AND d.purpose='distill' AND d.task_id=p.source_task
  AND d.tenant_id=p.tenant_id AND d.workflow_id=p.workflow_id AND d.workflow_version=p.base_version
  AND d.task_key=p.task_key AND d.app_package=p.app_package
 JOIN control_knowledge_current_consent k ON k.task_id=p.source_task AND k.purpose='private_reuse'
  AND k.user_id=d.user_id AND k.app_version=d.app_version AND k.app_package=d.app_package
 JOIN control_tasks t ON t.id=p.source_task
 JOIN control_feedback f ON f.task_id=p.source_task AND f.stored_at=l.feedback_at
  AND f.package_name=p.app_package AND f.target_app_version=d.app_version AND f.worker_status='distilled'
 -- Latest verified observation containing this *specific* anchor, not simply
 -- any prior observation or the last screen label. A positive observed_v2
 -- path must additionally tie back to the confirmed proposal step below.
 JOIN control_knowledge_page_shapes shape ON shape.task_id=p.source_task AND shape.step_id=(
  SELECT x.step_id FROM control_knowledge_page_shapes x JOIN control_steps s
  ON s.task_id=x.task_id AND s.step_id=x.step_id AND s.finished=1 AND length(s.response)>0
  WHERE x.task_id=p.source_task AND EXISTS(SELECT 1 FROM json_each(x.resource_ids) j
   WHERE j.value=mika_knowledge_member(x.task_id,x.step_id,p.page_anchor))
  ORDER BY s.rowid DESC LIMIT 1)
 WHERE p.status IN ('candidate','active') AND l.created_at<=unixepoch() AND l.expires_at>unixepoch()
 AND substr(p.page_anchor,1,length(p.app_package)+4)=p.app_package||':id/'
 AND NOT EXISTS(SELECT 1 FROM control_knowledge_revocations b WHERE b.subject_type='candidate' AND b.subject_id=p.id)
 AND ((p.kind IN ('trajectory_fragment','workflow_proposal') AND t.status='VERIFIED_DONE' AND f.status=t.status
       AND NOT EXISTS(SELECT 1 FROM control_task_user_ratings u WHERE u.task_id=p.source_task AND u.rating='not_as_expected')
       AND (p.workflow_id<>'general_explore' OR EXISTS(
        SELECT 1 FROM control_general_routes r JOIN control_general_result_proposals a ON a.task_id=r.task_id
        WHERE r.task_id=t.id AND r.human_holds=0 AND r.guard_violations=0 AND a.app_package=p.app_package
         AND a.resource_id=p.page_anchor AND a.step_id=shape.step_id AND a.confirmed=1 AND a.stable_reads=3)))
   OR (p.kind IN ('general_avoidance','l2_rule') AND (t.status IN
       ('FAILED','PARTIAL_DONE','FALSE_DONE','OUT_OF_SCOPE','CANCELLED') OR
       (t.status='VERIFIED_DONE' AND EXISTS(SELECT 1 FROM control_task_user_ratings u
        WHERE u.task_id=p.source_task AND u.rating='not_as_expected')))))
 UNION ALL SELECT * FROM control_plan_learning_reviewable;

CREATE VIEW control_knowledge_eligible_reviews AS
 SELECT v.*,a.asset_type,a.asset_id,a.asset_version,a.stage,a.reviewed_at,a.review_ref
 FROM control_knowledge_reviews a JOIN control_knowledge_reviewable v
 ON v.candidate_id=a.candidate_id AND v.receipt_id=a.receipt_id
 WHERE a.reviewed_at>=v.created_at AND a.reviewed_at<=unixepoch() AND a.expires_at>unixepoch()
 AND a.expires_at<=v.expires_at
 AND a.seq=(SELECT MAX(n.seq) FROM control_knowledge_reviews n WHERE n.asset_type=a.asset_type AND n.asset_id=a.asset_id);

CREATE VIEW control_knowledge_live_reviews AS
 SELECT v.* FROM control_knowledge_eligible_reviews v JOIN control_knowledge_publications p ON p.review_ref=v.review_ref;

-- Replacing a consent (even INSERT OR REPLACE) is not a new permission.
CREATE TRIGGER IF NOT EXISTS knowledge_no_consent_replace BEFORE INSERT ON control_knowledge_consents
 WHEN EXISTS(SELECT 1 FROM control_knowledge_consents c WHERE c.receipt_id=NEW.receipt_id)
 OR EXISTS(SELECT 1 FROM control_knowledge_consents c WHERE c.task_id=NEW.task_id AND c.purpose=NEW.purpose AND c.epoch>=NEW.epoch)
 BEGIN SELECT RAISE(ABORT,'knowledge receipt conflict'); END;
CREATE TRIGGER IF NOT EXISTS knowledge_no_lineage_replace BEFORE INSERT ON control_knowledge_lineage
 WHEN EXISTS(SELECT 1 FROM control_knowledge_lineage l WHERE l.candidate_id=NEW.candidate_id)
 BEGIN SELECT RAISE(ABORT,'knowledge lineage conflict'); END;
CREATE TRIGGER IF NOT EXISTS knowledge_no_review_replace BEFORE INSERT ON control_knowledge_reviews
 WHEN EXISTS(SELECT 1 FROM control_knowledge_reviews a WHERE a.review_ref=NEW.review_ref OR a.seq=NEW.seq)
 BEGIN SELECT RAISE(ABORT,'knowledge review conflict'); END;
CREATE TRIGGER IF NOT EXISTS knowledge_no_tombstone_replace BEFORE INSERT ON control_knowledge_revocations
 WHEN EXISTS(SELECT 1 FROM control_knowledge_revocations b WHERE b.revocation_epoch=NEW.revocation_epoch)
 BEGIN SELECT RAISE(ABORT,'knowledge revocation conflict'); END;

-- Negative feedback and terminal changes must survive later policy rollback.
CREATE TRIGGER IF NOT EXISTS knowledge_invalidate_rating AFTER INSERT ON control_task_user_ratings
 WHEN NEW.rating='not_as_expected'
 BEGIN
 INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
 SELECT 'candidate',id,'stale' FROM control_candidates WHERE source_task=NEW.task_id
 AND kind IN ('trajectory_fragment','workflow_proposal')
 ON CONFLICT(subject_type,subject_id) DO NOTHING;
 END;
CREATE TRIGGER IF NOT EXISTS knowledge_invalidate_feedback AFTER UPDATE OF task_id,status,package_name,target_app_version,error_code,report,stored_at ON control_feedback
 BEGIN
 INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
 SELECT 'candidate',id,'source_changed' FROM control_candidates WHERE source_task=OLD.task_id
 ON CONFLICT(subject_type,subject_id) DO NOTHING;
 END;
CREATE TRIGGER IF NOT EXISTS knowledge_remove_feedback AFTER DELETE ON control_feedback
 BEGIN
 INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
 SELECT 'candidate',id,'source_removed' FROM control_candidates WHERE source_task=OLD.task_id
 ON CONFLICT(subject_type,subject_id) DO NOTHING;
 END;
CREATE TRIGGER IF NOT EXISTS knowledge_replaced_feedback AFTER INSERT ON control_feedback
 BEGIN
 INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
 SELECT 'candidate',id,'source_changed' FROM control_candidates WHERE source_task=NEW.task_id
 ON CONFLICT(subject_type,subject_id) DO NOTHING;
 END;

CREATE TRIGGER IF NOT EXISTS knowledge_invalidate_device AFTER UPDATE OF revoked,tenant_id,user_id ON control_devices
 WHEN NEW.revoked<>0 OR OLD.user_id<>NEW.user_id OR OLD.tenant_id<>NEW.tenant_id
 BEGIN
 INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
 SELECT 'consent',receipt_id,'authority_changed' FROM control_knowledge_consents WHERE device_id=OLD.id
 ON CONFLICT(subject_type,subject_id) DO NOTHING;
 END;
CREATE TRIGGER IF NOT EXISTS knowledge_remove_grant AFTER DELETE ON control_general_app_grants
 BEGIN
 INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
 SELECT 'consent',receipt_id,'authority_changed' FROM control_knowledge_consents WHERE tenant_id=OLD.tenant_id
 AND device_id=OLD.device_id AND app_package=OLD.app_package
 ON CONFLICT(subject_type,subject_id) DO NOTHING;
 END;
CREATE TRIGGER IF NOT EXISTS knowledge_change_grant AFTER UPDATE ON control_general_app_grants
 WHEN OLD.signer_sha256<>NEW.signer_sha256 OR OLD.device_id<>NEW.device_id OR OLD.tenant_id<>NEW.tenant_id OR OLD.app_package<>NEW.app_package
 BEGIN
 INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
 SELECT 'consent',receipt_id,'authority_changed' FROM control_knowledge_consents WHERE tenant_id=OLD.tenant_id
 AND device_id=OLD.device_id AND app_package=OLD.app_package
 ON CONFLICT(subject_type,subject_id) DO NOTHING;
 END;
CREATE INDEX IF NOT EXISTS knowledge_device_consent ON control_knowledge_consents(device_id,tenant_id,app_package);
CREATE INDEX IF NOT EXISTS knowledge_pending_feedback ON control_feedback(stored_at) WHERE worker_status='pending';
CREATE TRIGGER IF NOT EXISTS knowledge_cascade_withdrawal AFTER INSERT ON control_knowledge_revocations
 WHEN NEW.subject_type='consent'
 BEGIN
 INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
 SELECT 'candidate',p.id,'authority_changed' FROM control_knowledge_consents k
 JOIN control_candidates p ON p.source_task=k.task_id AND p.tenant_id=k.tenant_id
 WHERE k.receipt_id=NEW.subject_id AND k.purpose IN ('distill','private_reuse')
 ON CONFLICT(subject_type,subject_id) DO NOTHING;
 END;
