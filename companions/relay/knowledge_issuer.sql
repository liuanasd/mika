-- The DB only creates an inert genesis. No code or SQL here enrolls a key,
-- primes the external witness, imports existing consent, or publishes a hint.
CREATE TABLE IF NOT EXISTS control_knowledge_head (
 singleton INTEGER PRIMARY KEY CHECK(singleton=1),
 generation INTEGER NOT NULL CHECK(generation BETWEEN 0 AND 9007199254740991),
 marker TEXT NOT NULL CHECK(length(marker)=64 AND marker NOT GLOB '*[^0-9a-f]*'),
 frozen INTEGER NOT NULL DEFAULT 0 CHECK(frozen IN (0,1))
) STRICT;
INSERT INTO control_knowledge_head(singleton,generation,marker)
 SELECT 1,0,lower(hex(randomblob(32))) WHERE NOT EXISTS (SELECT 1 FROM control_knowledge_head);
CREATE TRIGGER IF NOT EXISTS knowledge_head_no_reset BEFORE INSERT ON control_knowledge_head
 WHEN EXISTS(SELECT 1 FROM control_knowledge_head)
 BEGIN SELECT RAISE(ABORT,'knowledge head already exists'); END;
CREATE TRIGGER IF NOT EXISTS knowledge_head_no_delete BEFORE DELETE ON control_knowledge_head
 BEGIN SELECT RAISE(ABORT,'knowledge head is permanent'); END;
CREATE TRIGGER IF NOT EXISTS knowledge_head_monotonic BEFORE UPDATE ON control_knowledge_head
 WHEN OLD.frozen<>0 OR NOT (
  (NEW.generation=OLD.generation+1 AND NEW.marker<>OLD.marker AND NEW.frozen=0) OR
  (NEW.frozen=1 AND NEW.generation=OLD.generation AND NEW.marker=OLD.marker))
 BEGIN SELECT RAISE(ABORT,'knowledge head not monotonic'); END;
-- Failure cannot make a previous permission current. Leave ordinary task
-- cancellation and device revocation operational even with a missing witness.
-- Explicit authorization/review/withdrawal requires a second match before ACK.
CREATE TRIGGER IF NOT EXISTS knowledge_head_guard AFTER UPDATE OF generation ON control_knowledge_head
 WHEN mika_knowledge_rotate(OLD.generation,OLD.marker,NEW.marker) IS NOT 1
 BEGIN UPDATE control_knowledge_head SET frozen=1 WHERE singleton=1; END;

-- No enrollment path is provided here. If a separately authorized trust
-- registrar is later supplied, it cannot silently install a key on an older
-- snapshot, after a service credential change, or reuse an attestation.
CREATE TRIGGER IF NOT EXISTS knowledge_key_registration_guard BEFORE INSERT ON control_knowledge_device_keys
 WHEN NEW.revoked_at IS NOT NULL OR NEW.attested_at>unixepoch() OR NEW.expires_at<=unixepoch()
 OR (SELECT count(*) FROM sqlite_schema WHERE type='trigger' AND name IN ('knowledge_key_independent','stop_key_unique'))<>2
 OR EXISTS(SELECT 1 FROM control_knowledge_device_keys k WHERE k.attestation_digest=NEW.attestation_digest)
 OR NOT EXISTS(SELECT 1 FROM control_knowledge_head h WHERE h.singleton=1 AND h.frozen=0
  AND mika_knowledge_match(h.generation,h.marker)=1)
 OR NOT EXISTS(SELECT 1 FROM control_devices d JOIN control_users u ON u.id=d.user_id AND u.tenant_id=d.tenant_id
  WHERE d.tenant_id=NEW.tenant_id AND d.id=NEW.device_id AND d.user_id=NEW.user_id AND d.revoked=0
  AND mika_knowledge_key_ok(d.tenant_id,d.user_id,d.id,d.token_hash,d.fingerprint_hash,
   NEW.binding_hash,NEW.key_id,NEW.attestation_digest,NEW.spki_der)=1)
 BEGIN SELECT RAISE(ABORT,'knowledge registration unavailable'); END;
CREATE TRIGGER IF NOT EXISTS knowledge_key_registration_head AFTER INSERT ON control_knowledge_device_keys
 BEGIN
 UPDATE control_knowledge_head SET generation=generation+1,marker=lower(hex(randomblob(32))) WHERE singleton=1 AND frozen=0;
 SELECT CASE WHEN NOT EXISTS(SELECT 1 FROM control_knowledge_head h WHERE h.singleton=1 AND h.frozen=0
  AND mika_knowledge_match(h.generation,h.marker)=1) THEN RAISE(ABORT,'knowledge authority unavailable') END;
 END;
CREATE TRIGGER IF NOT EXISTS knowledge_key_forget_user AFTER DELETE ON control_users
 BEGIN UPDATE control_knowledge_device_keys SET revoked_at=unixepoch() WHERE user_id=OLD.id AND revoked_at IS NULL; END;

-- Only the authenticated signed challenge handler can supply a verified
-- decision. Never store a signature, prompt, biometrics, or raw account data.
-- A task/purpose accepts one grant and at most one permanent withdrawal.
CREATE TABLE IF NOT EXISTS control_knowledge_decisions (
 decision_id TEXT PRIMARY KEY REFERENCES control_knowledge_decision_acks(decision_id)
  CHECK(length(decision_id)=32 AND decision_id NOT GLOB '*[^0-9a-f]*'),
 task_id TEXT NOT NULL, purpose TEXT NOT NULL CHECK(purpose IN ('distill','private_reuse','audit_export')),
 choice TEXT NOT NULL CHECK(choice IN ('grant','revoke')),
 epoch INTEGER NOT NULL CHECK((choice='grant' AND epoch=1) OR (choice='revoke' AND epoch=2)),
 receipt_id TEXT NOT NULL REFERENCES control_knowledge_consents(receipt_id),
 key_id TEXT NOT NULL REFERENCES control_knowledge_device_keys(key_id),
 scope_digest TEXT NOT NULL CHECK(length(scope_digest)=64 AND scope_digest NOT GLOB '*[^0-9a-f]*'),
 proof_digest TEXT NOT NULL UNIQUE CHECK(length(proof_digest)=64 AND proof_digest NOT GLOB '*[^0-9a-f]*'),
 request_hash TEXT NOT NULL CHECK(length(request_hash)=64 AND request_hash NOT GLOB '*[^0-9a-f]*'),
 claim_epoch INTEGER NOT NULL CHECK(claim_epoch>=0),
 decided_at INTEGER NOT NULL CHECK(decided_at>0),
 UNIQUE(task_id,purpose,epoch), UNIQUE(receipt_id,choice)
) STRICT;
CREATE INDEX IF NOT EXISTS knowledge_key_decisions ON control_knowledge_decisions(key_id,choice);
CREATE TABLE IF NOT EXISTS control_knowledge_publications(
 review_ref TEXT PRIMARY KEY REFERENCES control_knowledge_reviews(review_ref)
) STRICT;
CREATE TRIGGER IF NOT EXISTS knowledge_publication_no_replay BEFORE INSERT ON control_knowledge_publications
 WHEN NEW.review_ref IS NULL OR EXISTS(SELECT 1 FROM control_knowledge_publications WHERE review_ref=NEW.review_ref)
 BEGIN SELECT RAISE(ABORT,'review not available for publication'); END;
CREATE TRIGGER IF NOT EXISTS knowledge_sequential_decision BEFORE INSERT ON control_knowledge_decisions
 WHEN EXISTS(SELECT 1 FROM control_knowledge_decisions WHERE decision_id=NEW.decision_id OR proof_digest=NEW.proof_digest)
 OR NOT EXISTS(SELECT 1 FROM control_knowledge_decision_acks a WHERE a.decision_id=NEW.decision_id AND a.key_id=NEW.key_id
  AND a.task_id=NEW.task_id AND a.purpose=NEW.purpose AND a.epoch=NEW.epoch)
 OR NOT EXISTS(SELECT 1 FROM control_knowledge_consents k WHERE k.receipt_id=NEW.receipt_id
  AND k.task_id=NEW.task_id AND k.purpose=NEW.purpose AND k.epoch=1)
 OR NEW.epoch<>COALESCE((SELECT MAX(epoch) FROM control_knowledge_decisions
  WHERE task_id=NEW.task_id AND purpose=NEW.purpose),0)+1
 OR (NEW.choice='revoke' AND NOT EXISTS(SELECT 1 FROM control_knowledge_decisions
  WHERE receipt_id=NEW.receipt_id AND choice='grant'))
 BEGIN SELECT RAISE(ABORT,'knowledge proof conflict'); END;
CREATE TRIGGER IF NOT EXISTS knowledge_decision_head AFTER INSERT ON control_knowledge_decisions
 BEGIN
 INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
 SELECT 'consent',NEW.receipt_id,'withdrawn' WHERE NEW.choice='revoke'
 ON CONFLICT(subject_type,subject_id) DO NOTHING;
 UPDATE control_knowledge_head SET generation=generation+1,marker=lower(hex(randomblob(32))) WHERE singleton=1 AND frozen=0;
 END;
CREATE TRIGGER IF NOT EXISTS knowledge_review_head AFTER INSERT ON control_knowledge_reviews
 BEGIN
 UPDATE control_knowledge_head SET generation=generation+1,marker=lower(hex(randomblob(32))) WHERE singleton=1 AND frozen=0;
 END;
-- Includes operator and implicit withdrawals, not just Android decisions.
-- Skip cascade copies when the owning permission or key is already being
-- invalidated: a key rotation must not fsync once per historical source.
CREATE TRIGGER IF NOT EXISTS knowledge_withdrawal_head AFTER INSERT ON control_knowledge_revocations
 WHEN (NEW.subject_type='consent' AND NEW.reason<>'withdrawn' AND EXISTS(SELECT 1 FROM control_knowledge_decisions d
  JOIN control_knowledge_device_keys k ON k.key_id=d.key_id AND k.revoked_at IS NULL
  WHERE d.receipt_id=NEW.subject_id AND d.choice='grant'))
 OR (NEW.subject_type='candidate' AND NEW.reason<>'authority_changed' AND EXISTS(SELECT 1 FROM control_knowledge_lineage l
  JOIN control_knowledge_decisions d ON d.receipt_id=l.receipt_id AND d.choice='grant' WHERE l.candidate_id=NEW.subject_id))
 BEGIN
 UPDATE control_knowledge_head SET generation=generation+1,marker=lower(hex(randomblob(32))) WHERE singleton=1 AND frozen=0;
 END;
CREATE TRIGGER IF NOT EXISTS knowledge_withdraw_key AFTER UPDATE OF revoked_at ON control_knowledge_device_keys
 WHEN NEW.revoked_at IS NOT NULL AND OLD.revoked_at IS NULL
 BEGIN
 INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
 SELECT 'consent',receipt_id,'authority_changed' FROM control_knowledge_decisions WHERE key_id=OLD.key_id AND choice='grant'
 ON CONFLICT(subject_type,subject_id) DO NOTHING;
 UPDATE control_knowledge_head SET generation=generation+1,marker=lower(hex(randomblob(32))) WHERE singleton=1 AND frozen=0;
 END;

-- First native step must independently agree with the version signed in the
-- opt-in, on the same authenticated claim. Never guess from Android build,
-- previous feedback, prompt, app display name, or another tenant/device.
CREATE TABLE IF NOT EXISTS control_knowledge_native_versions(
 task_id TEXT PRIMARY KEY, first_step_id TEXT NOT NULL,
 claim_binding TEXT NOT NULL CHECK(length(claim_binding)=64),
 app_version TEXT NOT NULL CHECK(length(app_version) BETWEEN 1 AND 80)
) STRICT;
CREATE TRIGGER IF NOT EXISTS knowledge_native_no_replace BEFORE INSERT ON control_knowledge_native_versions
 WHEN EXISTS(SELECT 1 FROM control_knowledge_native_versions WHERE task_id=NEW.task_id)
 BEGIN SELECT RAISE(ABORT,'native version evidence already exists'); END;

-- A bounded, purpose-gated structural projection of an existing real read.
-- Historical column name retained; new rows carry only scope-bound member
-- digests. No labels, field values, image, account, URL or UI coordinates.
CREATE TABLE IF NOT EXISTS control_knowledge_page_shapes(
 task_id TEXT NOT NULL,step_id TEXT NOT NULL,
 shape_hash TEXT NOT NULL CHECK(length(shape_hash)=64 AND shape_hash NOT GLOB '*[^0-9a-f]*'),
 resource_ids TEXT NOT NULL CHECK(length(resource_ids)<=4608 AND json_valid(resource_ids)
  AND json_type(resource_ids)='array' AND json_array_length(resource_ids) BETWEEN 1 AND 48),
 PRIMARY KEY(task_id,step_id),
 FOREIGN KEY(task_id,step_id) REFERENCES control_steps(task_id,step_id) ON DELETE CASCADE
) STRICT;
CREATE TRIGGER IF NOT EXISTS knowledge_no_page_replace BEFORE INSERT ON control_knowledge_page_shapes
 WHEN EXISTS(SELECT 1 FROM control_knowledge_page_shapes WHERE task_id=NEW.task_id AND step_id=NEW.step_id)
 BEGIN SELECT RAISE(ABORT,'page record sealed'); END;
CREATE TRIGGER IF NOT EXISTS knowledge_no_page_change BEFORE UPDATE ON control_knowledge_page_shapes
 BEGIN SELECT RAISE(ABORT,'page record sealed'); END;
CREATE TRIGGER IF NOT EXISTS knowledge_only_private_shape BEFORE INSERT ON control_knowledge_page_shapes
 WHEN NOT EXISTS(SELECT 1 FROM control_knowledge_current_consent k JOIN control_steps s
  ON s.task_id=k.task_id AND s.step_id=NEW.step_id AND s.finished=0
  WHERE k.task_id=NEW.task_id AND k.purpose='private_reuse')
 OR EXISTS(SELECT 1 FROM json_each(NEW.resource_ids) j WHERE j.type<>'text'
  OR length(j.value)<>64 OR j.value GLOB '*[^0-9a-f]*')
 BEGIN SELECT RAISE(IGNORE); END;
-- Remove only this purpose's optional structural projection. Do not touch
-- the real task receipt, independent export permission or denial tombstones.
CREATE TRIGGER IF NOT EXISTS knowledge_erase_private_shape AFTER INSERT ON control_knowledge_revocations
 WHEN NEW.subject_type='consent'
 BEGIN
 DELETE FROM control_knowledge_page_shapes WHERE task_id=(
  SELECT task_id FROM control_knowledge_consents WHERE receipt_id=NEW.subject_id AND purpose='private_reuse');
 END;
DROP TRIGGER IF EXISTS knowledge_remove_page;
CREATE TRIGGER IF NOT EXISTS knowledge_remove_page AFTER DELETE ON control_knowledge_page_shapes
 BEGIN
 INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
 SELECT 'consent',k.receipt_id,'source_removed' FROM control_knowledge_consents k
 WHERE k.task_id=OLD.task_id AND k.purpose='private_reuse' AND NOT EXISTS(
  SELECT 1 FROM control_knowledge_revocations b WHERE b.subject_type='consent' AND b.subject_id=k.receipt_id)
 ON CONFLICT(subject_type,subject_id) DO NOTHING;
 END;

-- Scope edits cannot turn an older decision into a fresh grant.
CREATE TRIGGER IF NOT EXISTS knowledge_invalidate_task AFTER UPDATE OF device_id,tenant_id,workflow_id,workflow_version,request_hash,input ON control_tasks
 WHEN OLD.device_id IS NOT NEW.device_id OR OLD.tenant_id IS NOT NEW.tenant_id OR OLD.workflow_id IS NOT NEW.workflow_id
 OR OLD.workflow_version IS NOT NEW.workflow_version OR OLD.request_hash IS NOT NEW.request_hash OR OLD.input IS NOT NEW.input
 BEGIN
 INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
 SELECT 'consent',receipt_id,'source_changed' FROM control_knowledge_consents WHERE task_id=OLD.id
 ON CONFLICT(subject_type,subject_id) DO NOTHING;
 END;
CREATE TRIGGER IF NOT EXISTS knowledge_invalidate_route AFTER UPDATE OF task_key,app_package,action,anchor,forbid_json ON control_general_routes
 WHEN OLD.task_key IS NOT NEW.task_key OR OLD.app_package IS NOT NEW.app_package OR OLD.action IS NOT NEW.action
 OR OLD.anchor IS NOT NEW.anchor OR OLD.forbid_json IS NOT NEW.forbid_json
 BEGIN
 INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
 SELECT 'consent',receipt_id,'source_changed' FROM control_knowledge_consents WHERE task_id=OLD.task_id
 ON CONFLICT(subject_type,subject_id) DO NOTHING;
 END;
CREATE TRIGGER IF NOT EXISTS knowledge_invalidate_claim AFTER UPDATE OF invalidated,binding_hash ON control_v1_claim_receipts
 WHEN NEW.invalidated<>0 OR OLD.binding_hash IS NOT NEW.binding_hash
 BEGIN
 INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
 SELECT 'consent',receipt_id,'authority_changed' FROM control_knowledge_consents WHERE task_id=OLD.task_id
 ON CONFLICT(subject_type,subject_id) DO NOTHING;
 END;
CREATE TRIGGER IF NOT EXISTS knowledge_remove_claim AFTER DELETE ON control_v1_claim_receipts
 BEGIN
 INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
 SELECT 'consent',receipt_id,'authority_changed' FROM control_knowledge_consents WHERE task_id=OLD.task_id
 ON CONFLICT(subject_type,subject_id) DO NOTHING;
 END;
CREATE TRIGGER IF NOT EXISTS knowledge_remove_route AFTER DELETE ON control_general_routes
 BEGIN
 INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
 SELECT 'consent',receipt_id,'source_removed' FROM control_knowledge_consents WHERE task_id=OLD.task_id
 ON CONFLICT(subject_type,subject_id) DO NOTHING;
 END;
CREATE TRIGGER IF NOT EXISTS knowledge_remove_task AFTER DELETE ON control_tasks
 BEGIN
 INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
 SELECT 'consent',receipt_id,'source_removed' FROM control_knowledge_consents WHERE task_id=OLD.id
 ON CONFLICT(subject_type,subject_id) DO NOTHING;
 END;
