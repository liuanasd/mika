package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"
)

// A Relay claim is not a v2 device lease. This receipt records which live
// principal received the claim. The state epoch invalidates in-flight turns
// across PAUSE -> RUNNING even when the final status string is unchanged.
// Never backfill a legacy RUNNING row: it cannot prove its original binding.
const claimReceiptSchema = `
CREATE TABLE IF NOT EXISTS control_v1_claim_receipts (
 task_id TEXT PRIMARY KEY REFERENCES control_tasks(id) ON DELETE CASCADE,
 binding_hash TEXT NOT NULL CHECK(length(binding_hash)=64),
 state_epoch INTEGER NOT NULL DEFAULT 1 CHECK(state_epoch BETWEEN 1 AND 9007199254740991),
 invalidated INTEGER NOT NULL DEFAULT 0 CHECK(invalidated IN (0,1))
);
CREATE TRIGGER IF NOT EXISTS control_v1_claim_state_changed
 AFTER UPDATE OF status ON control_tasks WHEN OLD.status IS NOT NEW.status
 BEGIN
  UPDATE control_v1_claim_receipts SET state_epoch=state_epoch+1 WHERE task_id=NEW.id;
 END;
CREATE TRIGGER IF NOT EXISTS control_v1_claim_device_changed
 AFTER UPDATE OF token_hash,fingerprint_hash,revoked,user_id,tenant_id ON control_devices
 WHEN OLD.token_hash IS NOT NEW.token_hash OR OLD.fingerprint_hash IS NOT NEW.fingerprint_hash
   OR OLD.revoked IS NOT NEW.revoked OR OLD.user_id IS NOT NEW.user_id OR OLD.tenant_id IS NOT NEW.tenant_id
 BEGIN
  UPDATE control_v1_claim_receipts SET invalidated=1 WHERE task_id IN
   (SELECT id FROM control_tasks WHERE device_id=OLD.id AND status IN ('RUNNING','PAUSED_FOR_HUMAN'));
 END;
CREATE TRIGGER IF NOT EXISTS control_v1_claim_tenant_changed
 AFTER UPDATE OF tenant_id ON control_users WHEN OLD.tenant_id IS NOT NEW.tenant_id
 BEGIN
  UPDATE control_v1_claim_receipts SET invalidated=1 WHERE task_id IN
   (SELECT t.id FROM control_tasks t JOIN control_devices d ON d.id=t.device_id
    WHERE d.user_id=OLD.id AND t.status IN ('RUNNING','PAUSED_FOR_HUMAN'));
 END;
`

// Call only inside the same transaction as liveControlDeviceBinding. The
// persistent token/fingerprint verifier and task data come from trusted rows;
// no client-supplied tenant, version claim or task ID by itself confers access.
// Only the first QUEUED -> RUNNING transition may create a receipt.
func claimReceiptTx(ctx context.Context, tx *sql.Tx, r *http.Request, id controlIdentity, taskID string, first bool) (int64, error) {
	if !hasControlDeviceBindingHeaders(r, id) {
		return 0, errStepIdentity
	}
	var user, claim, workflow, requestHash, saved string
	var at, epoch int64
	var version, invalid int
	err := tx.QueryRowContext(ctx, `SELECT d.user_id,t.claim_id,t.claimed_at,t.workflow_id,t.workflow_version,t.request_hash,
		COALESCE(p.binding_hash,''),COALESCE(p.state_epoch,0),COALESCE(p.invalidated,0)
		FROM control_tasks t JOIN control_devices d ON t.device_id=d.id AND t.tenant_id=d.tenant_id
		JOIN control_workflows w ON w.id=t.workflow_id AND w.version=t.workflow_version AND w.candidate_id IS NULL
		LEFT JOIN control_v1_claim_receipts p ON p.task_id=t.id
		WHERE t.id=? AND t.device_id=? AND t.tenant_id=? AND t.claimed_at IS NOT NULL AND t.claim_id IS NOT NULL
		AND d.revoked=0 AND d.token_hash=? AND d.fingerprint_hash=?`,
		taskID, id.id, id.tenant, digest(bearer(r)), digest(r.Header.Get("X-Mika-Device-Fingerprint"))).
		Scan(&user, &claim, &at, &workflow, &version, &requestHash, &saved, &epoch, &invalid)
	if errors.Is(err, sql.ErrNoRows) {
		return 0, errStepChanged
	}
	if err != nil {
		return 0, err
	}
	if invalid != 0 || !workflowIDPattern.MatchString(claim) || at < 1 || !validDigest(requestHash) {
		return 0, errStepChanged
	}
	wire, err := json.Marshal([]any{"control-claim-v1", id.tenant, user, id.id, id.version, id.general, id.scoped, digest(bearer(r)),
		digest(r.Header.Get("X-Mika-Device-Fingerprint")), taskID, claim, at, workflow, version, requestHash})
	if err != nil {
		return 0, err
	}
	if first {
		_, err = tx.ExecContext(ctx, `INSERT INTO control_v1_claim_receipts(task_id,binding_hash)
			VALUES(?,?)`, taskID, digest(string(wire)))
		return 1, err
	}
	if epoch < 1 || !matches(string(wire), saved) {
		return 0, errStepChanged
	}
	return epoch, nil
}
