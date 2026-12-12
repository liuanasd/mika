-- No user, owner, telemetry or self-registration API writes these trust roots.
-- Provisioning is intentionally absent: only a separately verified, hardware-
-- backed per-use P-256 user-presence key can be installed by a future ceremony.
-- Store the independent attestation verdict digest, NOT a certificate chain.
CREATE TABLE IF NOT EXISTS control_knowledge_device_keys (
 key_id TEXT PRIMARY KEY NOT NULL CHECK(length(key_id)=64 AND key_id NOT GLOB '*[^0-9a-f]*'),
 tenant_id TEXT NOT NULL CHECK(tenant_id NOT IN ('','global')),
 user_id TEXT NOT NULL, device_id TEXT NOT NULL,
 spki_der BLOB NOT NULL CHECK(length(spki_der)=91),
 binding_hash TEXT NOT NULL CHECK(length(binding_hash)=64 AND binding_hash NOT GLOB '*[^0-9a-f]*'),
 attestation_digest TEXT NOT NULL CHECK(length(attestation_digest)=64 AND attestation_digest NOT GLOB '*[^0-9a-f]*'),
 key_policy TEXT NOT NULL CHECK(key_policy='p256_hw_strong_biometric_per_use_v1'),
 attested_at INTEGER NOT NULL CHECK(attested_at>0),
 expires_at INTEGER NOT NULL CHECK(expires_at>attested_at AND expires_at<=attested_at+7776000),
 revoked_at INTEGER CHECK(revoked_at IS NULL OR revoked_at>0)
) STRICT;
CREATE UNIQUE INDEX IF NOT EXISTS knowledge_one_live_device_key
 ON control_knowledge_device_keys(device_id) WHERE revoked_at IS NULL;
CREATE TRIGGER IF NOT EXISTS knowledge_key_no_replacement BEFORE INSERT ON control_knowledge_device_keys
 WHEN EXISTS(SELECT 1 FROM control_knowledge_device_keys k WHERE k.key_id=NEW.key_id
 OR (k.device_id=NEW.device_id AND k.revoked_at IS NULL))
 BEGIN SELECT RAISE(ABORT,'existing knowledge key'); END;
CREATE TRIGGER IF NOT EXISTS knowledge_key_immutable BEFORE UPDATE OF
 key_id,tenant_id,user_id,device_id,spki_der,binding_hash,attestation_digest,key_policy,attested_at,expires_at
 ON control_knowledge_device_keys BEGIN SELECT RAISE(ABORT,'immutable knowledge key'); END;
CREATE TRIGGER IF NOT EXISTS knowledge_key_revocation_final BEFORE UPDATE OF revoked_at ON control_knowledge_device_keys
 WHEN OLD.revoked_at IS NOT NULL OR NEW.revoked_at IS NULL
 BEGIN SELECT RAISE(ABORT,'permanent knowledge revocation'); END;
CREATE TRIGGER IF NOT EXISTS knowledge_key_no_delete BEFORE DELETE ON control_knowledge_device_keys
 BEGIN SELECT RAISE(ABORT,'permanent knowledge revocation'); END;
CREATE TRIGGER IF NOT EXISTS knowledge_key_device_rotation AFTER UPDATE OF
 token_hash,fingerprint_hash,user_id,tenant_id,revoked ON control_devices
 WHEN OLD.token_hash IS NOT NEW.token_hash OR OLD.fingerprint_hash IS NOT NEW.fingerprint_hash
 OR OLD.user_id IS NOT NEW.user_id OR OLD.tenant_id IS NOT NEW.tenant_id OR OLD.revoked IS NOT NEW.revoked
 BEGIN UPDATE control_knowledge_device_keys SET revoked_at=unixepoch() WHERE device_id=OLD.id AND revoked_at IS NULL; END;
CREATE TRIGGER IF NOT EXISTS knowledge_key_tenant_rotation AFTER UPDATE OF tenant_id ON control_users
 WHEN OLD.tenant_id IS NOT NEW.tenant_id
 BEGIN UPDATE control_knowledge_device_keys SET revoked_at=unixepoch() WHERE user_id=OLD.id AND revoked_at IS NULL; END;
CREATE TRIGGER IF NOT EXISTS knowledge_key_forget_device AFTER DELETE ON control_devices
 BEGIN UPDATE control_knowledge_device_keys SET revoked_at=unixepoch() WHERE device_id=OLD.id AND revoked_at IS NULL; END;

-- An unconsumed challenge grants no authority. An opaque random salt is not
-- the nonce; the signed nonce is derived with a separate keyed domain.
CREATE TABLE IF NOT EXISTS control_knowledge_challenges (
 decision_id TEXT PRIMARY KEY NOT NULL CHECK(length(decision_id)=32 AND decision_id NOT GLOB '*[^0-9a-f]*'),
 key_id TEXT NOT NULL REFERENCES control_knowledge_device_keys(key_id),
 task_id TEXT NOT NULL, purpose TEXT NOT NULL CHECK(purpose IN ('distill','private_reuse','audit_export')),
 choice TEXT NOT NULL CHECK(choice IN ('grant','revoke')),
 app_version TEXT NOT NULL CHECK(length(app_version) BETWEEN 1 AND 80),
 prior_epoch INTEGER NOT NULL CHECK(prior_epoch>=0),
 scope_digest TEXT NOT NULL CHECK(length(scope_digest)=64),
 salt TEXT NOT NULL CHECK(length(salt)=64),
 issued_at INTEGER NOT NULL CHECK(issued_at>0),
 expires_at INTEGER NOT NULL CHECK(expires_at=issued_at+90),
 UNIQUE(key_id,task_id,purpose)
) STRICT;
CREATE INDEX IF NOT EXISTS knowledge_challenge_deadline ON control_knowledge_challenges(expires_at);
CREATE TRIGGER IF NOT EXISTS knowledge_challenge_no_rewrite BEFORE UPDATE ON control_knowledge_challenges
 BEGIN SELECT RAISE(ABORT,'immutable knowledge challenge'); END;
CREATE TRIGGER IF NOT EXISTS knowledge_key_revoke_pending AFTER UPDATE OF revoked_at ON control_knowledge_device_keys
 BEGIN DELETE FROM control_knowledge_challenges WHERE key_id=OLD.key_id; END;
-- A task or contract change invalidates a pending opt-in, even if a later
-- change restores the old values. Never prevent a pending withdrawal.
CREATE INDEX IF NOT EXISTS knowledge_challenge_task ON control_knowledge_challenges(task_id);
CREATE TRIGGER IF NOT EXISTS knowledge_challenge_task_changed AFTER UPDATE OF
 device_id,tenant_id,workflow_id,workflow_version,request_hash,input,status,claim_id,claimed_at ON control_tasks
 WHEN OLD.device_id IS NOT NEW.device_id OR OLD.tenant_id IS NOT NEW.tenant_id
 OR OLD.workflow_id IS NOT NEW.workflow_id OR OLD.workflow_version IS NOT NEW.workflow_version
 OR OLD.request_hash IS NOT NEW.request_hash OR OLD.input IS NOT NEW.input OR OLD.status IS NOT NEW.status
 OR OLD.claim_id IS NOT NEW.claim_id OR OLD.claimed_at IS NOT NEW.claimed_at
 BEGIN DELETE FROM control_knowledge_challenges WHERE task_id=OLD.id AND choice='grant'; END;
CREATE TRIGGER IF NOT EXISTS knowledge_challenge_route_changed AFTER UPDATE OF
 task_key,app_package,action,anchor,forbid_json ON control_general_routes
 WHEN OLD.task_key IS NOT NEW.task_key OR OLD.app_package IS NOT NEW.app_package
 OR OLD.action IS NOT NEW.action OR OLD.anchor IS NOT NEW.anchor OR OLD.forbid_json IS NOT NEW.forbid_json
 BEGIN DELETE FROM control_knowledge_challenges WHERE task_id=OLD.task_id AND choice='grant'; END;

-- Hash-only idempotency projection. No signature, live nonce, token, page,
-- prompt or secret; the authority ledger belongs to the consent issuer.
CREATE TABLE IF NOT EXISTS control_knowledge_decision_acks (
 decision_id TEXT PRIMARY KEY NOT NULL CHECK(length(decision_id)=32),
 key_id TEXT NOT NULL REFERENCES control_knowledge_device_keys(key_id),
 request_digest TEXT NOT NULL CHECK(length(request_digest)=64),
 task_id TEXT NOT NULL, purpose TEXT NOT NULL,
 epoch INTEGER NOT NULL CHECK(epoch>0), expires_at INTEGER NOT NULL CHECK(expires_at>=0),
 UNIQUE(task_id,purpose,epoch)
) STRICT;
CREATE TRIGGER IF NOT EXISTS knowledge_ack_no_replace BEFORE INSERT ON control_knowledge_decision_acks
 WHEN EXISTS (SELECT 1 FROM control_knowledge_decision_acks a WHERE a.decision_id=NEW.decision_id
 OR (a.task_id=NEW.task_id AND a.purpose=NEW.purpose AND a.epoch=NEW.epoch))
 BEGIN SELECT RAISE(ABORT,'duplicate knowledge decision'); END;
CREATE TRIGGER IF NOT EXISTS knowledge_ack_no_update BEFORE UPDATE ON control_knowledge_decision_acks
 BEGIN SELECT RAISE(ABORT,'immutable knowledge decision'); END;
CREATE TRIGGER IF NOT EXISTS knowledge_ack_no_delete BEFORE DELETE ON control_knowledge_decision_acks
 BEGIN SELECT RAISE(ABORT,'immutable knowledge decision'); END;
