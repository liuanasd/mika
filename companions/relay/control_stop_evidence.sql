-- Separate, empty trust domain. No claim, token, account registration,
-- knowledge key, update or ordinary admin route can provision a STOP key.
-- Future enrollment needs its own independent hardware attestation verdict.
CREATE TABLE IF NOT EXISTS control_v1_stop_keys (
 key_id TEXT PRIMARY KEY NOT NULL CHECK(length(key_id)=64 AND key_id NOT GLOB '*[^0-9a-f]*'),
 tenant_id TEXT NOT NULL CHECK(tenant_id NOT IN ('','global','default')),
 user_id TEXT NOT NULL, device_id TEXT NOT NULL,
 spki_der BLOB NOT NULL CHECK(length(spki_der)=91),
 binding_hash TEXT NOT NULL CHECK(length(binding_hash)=64 AND binding_hash NOT GLOB '*[^0-9a-f]*'),
 attestation_digest TEXT NOT NULL CHECK(length(attestation_digest)=64 AND attestation_digest NOT GLOB '*[^0-9a-f]*'),
 key_policy TEXT NOT NULL CHECK(key_policy='p256_hw_own_device_stop_v1'),
 attested_at INTEGER NOT NULL CHECK(attested_at>0),
 expires_at INTEGER NOT NULL CHECK(expires_at>attested_at AND expires_at<=attested_at+7776000),
 revoked_at INTEGER CHECK(revoked_at IS NULL OR revoked_at>0)
) STRICT;
CREATE UNIQUE INDEX IF NOT EXISTS one_unrevoked_stop_key ON control_v1_stop_keys(device_id) WHERE revoked_at IS NULL;
CREATE INDEX IF NOT EXISTS enrolled_stop_device ON control_v1_stop_keys(device_id);
CREATE TRIGGER IF NOT EXISTS stop_key_unique BEFORE INSERT ON control_v1_stop_keys
 WHEN EXISTS(SELECT 1 FROM control_v1_stop_keys WHERE key_id=NEW.key_id OR (device_id=NEW.device_id AND revoked_at IS NULL))
 OR EXISTS(SELECT 1 FROM control_knowledge_device_keys WHERE key_id=NEW.key_id)
 BEGIN SELECT RAISE(ABORT,'STOP key not independent'); END;
CREATE TRIGGER IF NOT EXISTS knowledge_key_independent BEFORE INSERT ON control_knowledge_device_keys
 WHEN EXISTS(SELECT 1 FROM control_v1_stop_keys WHERE key_id=NEW.key_id)
 BEGIN SELECT RAISE(ABORT,'knowledge key not independent'); END;
CREATE TRIGGER IF NOT EXISTS stop_key_immutable BEFORE UPDATE OF key_id,tenant_id,user_id,device_id,spki_der,
 binding_hash,attestation_digest,key_policy,attested_at,expires_at ON control_v1_stop_keys
 BEGIN SELECT RAISE(ABORT,'immutable STOP key'); END;
CREATE TRIGGER IF NOT EXISTS stop_key_final BEFORE UPDATE OF revoked_at ON control_v1_stop_keys
 WHEN OLD.revoked_at IS NOT NULL OR NEW.revoked_at IS NULL
 BEGIN SELECT RAISE(ABORT,'permanent STOP key revocation'); END;
CREATE TRIGGER IF NOT EXISTS stop_key_no_delete BEFORE DELETE ON control_v1_stop_keys
 BEGIN SELECT RAISE(ABORT,'permanent STOP key revocation'); END;
CREATE TRIGGER IF NOT EXISTS stop_key_rotation AFTER UPDATE OF token_hash,fingerprint_hash,user_id,tenant_id,revoked ON control_devices
 WHEN OLD.token_hash IS NOT NEW.token_hash OR OLD.fingerprint_hash IS NOT NEW.fingerprint_hash OR OLD.user_id IS NOT NEW.user_id
 OR OLD.tenant_id IS NOT NEW.tenant_id OR OLD.revoked IS NOT NEW.revoked
 BEGIN UPDATE control_v1_stop_keys SET revoked_at=unixepoch() WHERE device_id=OLD.id AND revoked_at IS NULL; END;
CREATE TRIGGER IF NOT EXISTS stop_key_owner_rotation AFTER UPDATE OF tenant_id ON control_users
 WHEN OLD.tenant_id IS NOT NEW.tenant_id
 BEGIN UPDATE control_v1_stop_keys SET revoked_at=unixepoch() WHERE user_id=OLD.id AND revoked_at IS NULL; END;
CREATE TRIGGER IF NOT EXISTS stop_key_owner_deleted AFTER DELETE ON control_users
 BEGIN UPDATE control_v1_stop_keys SET revoked_at=unixepoch() WHERE user_id=OLD.id AND revoked_at IS NULL; END;
CREATE TRIGGER IF NOT EXISTS stop_key_device_deleted AFTER DELETE ON control_devices
 BEGIN UPDATE control_v1_stop_keys SET revoked_at=unixepoch() WHERE device_id=OLD.id AND revoked_at IS NULL; END;

-- Only a fresh first claim binds an incarnation. Pending proof is not a
-- successful receipt. The ordinary STOP path never depends on these writes.
CREATE TABLE IF NOT EXISTS control_v1_stop_bindings (
 task_id TEXT PRIMARY KEY NOT NULL REFERENCES control_v1_claim_receipts(task_id),
 key_id TEXT NOT NULL REFERENCES control_v1_stop_keys(key_id),
 service_id TEXT NOT NULL CHECK(length(service_id)=32),
 binding_digest TEXT NOT NULL CHECK(length(binding_digest)=64),
 claimed_at INTEGER NOT NULL CHECK(claimed_at>0)
) STRICT;
CREATE TABLE IF NOT EXISTS control_v1_stop_leases (
 lease_epoch INTEGER PRIMARY KEY AUTOINCREMENT CHECK(lease_epoch BETWEEN 1 AND 9007199254740991),
 task_id TEXT NOT NULL UNIQUE REFERENCES control_v1_stop_bindings(task_id),
 stop_epoch INTEGER NOT NULL CHECK(stop_epoch BETWEEN 2 AND 9007199254740991),
 scope_digest TEXT NOT NULL CHECK(length(scope_digest)=64),
 salt TEXT NOT NULL CHECK(length(salt)=64),
 issued_ms INTEGER NOT NULL CHECK(issued_ms>=0),
 issued_at INTEGER NOT NULL CHECK(issued_at>0),
 expires_at INTEGER NOT NULL CHECK(expires_at=issued_at+30)
) STRICT;
CREATE TABLE IF NOT EXISTS control_v1_stop_proofs (
 task_id TEXT PRIMARY KEY NOT NULL REFERENCES control_v1_stop_bindings(task_id),
 lease_epoch INTEGER NOT NULL UNIQUE REFERENCES control_v1_stop_leases(lease_epoch),
 stop_epoch INTEGER NOT NULL CHECK(stop_epoch BETWEEN 2 AND 9007199254740991),
 scope_digest TEXT NOT NULL CHECK(length(scope_digest)=64),
 proof_digest TEXT NOT NULL UNIQUE CHECK(length(proof_digest)=64),
 device_fence TEXT NOT NULL CHECK(device_fence='NO_NEW_ADMISSION'),
 in_flight_outcome TEXT NOT NULL CHECK(in_flight_outcome='UNKNOWN'),
 verified_at INTEGER NOT NULL CHECK(verified_at>0)
) STRICT;
CREATE TRIGGER IF NOT EXISTS stop_proof_current BEFORE INSERT ON control_v1_stop_proofs
 WHEN EXISTS(SELECT 1 FROM control_v1_stop_proofs WHERE task_id=NEW.task_id OR lease_epoch=NEW.lease_epoch OR proof_digest=NEW.proof_digest)
 OR NOT EXISTS(
  SELECT 1 FROM control_v1_stop_leases l JOIN control_v1_stop_bindings b ON b.task_id=l.task_id
  JOIN control_v1_stop_keys k ON k.key_id=b.key_id AND k.revoked_at IS NULL AND k.expires_at>unixepoch()
  JOIN control_tasks t ON t.id=b.task_id AND t.device_id=k.device_id AND t.tenant_id=k.tenant_id
  JOIN control_v1_claim_receipts r ON r.task_id=t.id AND r.invalidated=0 AND r.state_epoch=l.stop_epoch
  WHERE l.lease_epoch=NEW.lease_epoch AND l.task_id=NEW.task_id AND l.scope_digest=NEW.scope_digest
   AND l.stop_epoch=NEW.stop_epoch AND t.status='CANCELLED' AND t.terminal_source='authenticated_device_state'
   AND t.terminal_at>=b.claimed_at AND t.terminal_at<=l.issued_at AND unixepoch()>=l.issued_at AND unixepoch()<l.expires_at)
 BEGIN SELECT RAISE(ABORT,'invalid STOP evidence'); END;
CREATE TRIGGER IF NOT EXISTS stop_proof_no_update BEFORE UPDATE ON control_v1_stop_proofs
 BEGIN SELECT RAISE(ABORT,'immutable STOP evidence'); END;
CREATE TRIGGER IF NOT EXISTS stop_proof_no_delete BEFORE DELETE ON control_v1_stop_proofs
 BEGIN SELECT RAISE(ABORT,'permanent STOP evidence'); END;
CREATE TRIGGER IF NOT EXISTS stop_binding_no_update BEFORE UPDATE ON control_v1_stop_bindings
 BEGIN SELECT RAISE(ABORT,'immutable STOP binding'); END;
CREATE TRIGGER IF NOT EXISTS stop_binding_no_replace BEFORE INSERT ON control_v1_stop_bindings
 WHEN EXISTS(SELECT 1 FROM control_v1_stop_bindings WHERE task_id=NEW.task_id)
 BEGIN SELECT RAISE(ABORT,'existing STOP binding'); END;
CREATE TRIGGER IF NOT EXISTS stop_binding_no_delete BEFORE DELETE ON control_v1_stop_bindings
 BEGIN SELECT RAISE(ABORT,'permanent STOP binding'); END;
CREATE TRIGGER IF NOT EXISTS stop_lease_no_update BEFORE UPDATE ON control_v1_stop_leases
 BEGIN SELECT RAISE(ABORT,'immutable STOP proof lease'); END;
CREATE TRIGGER IF NOT EXISTS stop_lease_no_replace BEFORE INSERT ON control_v1_stop_leases
 WHEN EXISTS(SELECT 1 FROM control_v1_stop_leases WHERE task_id=NEW.task_id OR lease_epoch=NEW.lease_epoch)
 BEGIN SELECT RAISE(ABORT,'existing STOP proof lease'); END;
CREATE TRIGGER IF NOT EXISTS stop_lease_no_delete BEFORE DELETE ON control_v1_stop_leases
 BEGIN SELECT RAISE(ABORT,'permanent STOP proof lease'); END;
