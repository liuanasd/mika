package main

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/hmac"
	"crypto/sha256"
	"crypto/x509"
	"database/sql"
	_ "embed"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
)

//go:embed control_knowledge_transport.sql
var knowledgeDecisionSchema string

const knowledgeDecisionHeader = "X-Mika-Knowledge"
const knowledgeDecisionProtocol = "decision_v1"
const knowledgeApprovalSeconds = 7 * 24 * 60 * 60
const knowledgeNonceSeconds = 90

var errKnowledgeDecisionDenied = errors.New("knowledge decision unavailable")

type knowledgePrincipal struct {
	user, keyID, binding string
	expiresAt            int64
	public               *ecdsa.PublicKey
}

// Only a signature checked against the independently enrolled key in this
// transaction may reach the issuer. No network struct embeds this type.
type verifiedKnowledgeDecision struct {
	Device, Tenant, User, TaskID, DecisionID                        string
	Choice, Purpose, ProofDigest, KeyID, ScopeDigest, TargetVersion string
	TargetPackage                                                   string
	TermsVersion                                                    int
	PriorEpoch, ExpiresAt, Now, ClaimEpoch                          int64
}

func knowledgeProtocol(r *http.Request, id controlIdentity) bool {
	h := r.Header.Values(knowledgeDecisionHeader)
	return len(h) == 1 && h[0] == knowledgeDecisionProtocol && id.general &&
		id.version >= scopedGeneralMin && hasControlDeviceBindingHeaders(r, id)
}

// Hash the existing verifier values, never retain or log the device bearer.
// Even a later restoration of identical values cannot un-revoke a rotated key.
func enrolledKnowledgePrincipal(ctx context.Context, tx *sql.Tx, r *http.Request, id controlIdentity, now int64) (knowledgePrincipal, error) {
	var p knowledgePrincipal
	if !knowledgeProtocol(r, id) || !validTenantID(id.tenant) || id.tenant == "default" {
		return p, errKnowledgeDecisionDenied
	}
	tokenHash, fpHash := digest(bearer(r)), digest(r.Header.Get("X-Mika-Device-Fingerprint"))
	var spki []byte
	var attestation string
	err := tx.QueryRowContext(ctx, `SELECT k.user_id,k.key_id,k.spki_der,k.binding_hash,k.attestation_digest,k.expires_at
        FROM control_knowledge_device_keys k
        JOIN control_devices d ON d.id=k.device_id AND d.user_id=k.user_id AND d.tenant_id=k.tenant_id
        JOIN control_users u ON u.id=d.user_id AND u.tenant_id=d.tenant_id
        WHERE d.id=? AND d.tenant_id=? AND d.revoked=0 AND d.token_hash=? AND d.fingerprint_hash=?
        AND k.revoked_at IS NULL AND k.attested_at<=? AND k.expires_at>?
        AND k.key_policy='p256_hw_strong_biometric_per_use_v1'`, id.id, id.tenant, tokenHash, fpHash, now, now).
		Scan(&p.user, &p.keyID, &spki, &p.binding, &attestation, &p.expiresAt)
	if err != nil {
		return p, err
	}
	encoded, _ := json.Marshal([]string{"mika/knowledge/binding/v1", id.tenant, p.user, id.id, tokenHash, fpHash})
	if p.user == "" || !matches(string(encoded), p.binding) || !validDigest(attestation) ||
		attestation == strings.Repeat("0", 64) || !matches(string(spki), p.keyID) {
		return p, errKnowledgeDecisionDenied
	}
	parsed, err := x509.ParsePKIXPublicKey(spki)
	key, ok := parsed.(*ecdsa.PublicKey)
	if err != nil || !ok || key.Curve != elliptic.P256() || !key.Curve.IsOnCurve(key.X, key.Y) {
		return p, errKnowledgeDecisionDenied
	}
	canonical, err := x509.MarshalPKIXPublicKey(key)
	if err != nil || !bytes.Equal(spki, canonical) {
		return p, errKnowledgeDecisionDenied
	}
	p.public = key
	return p, nil
}

func (c *controlPlane) knowledgeCapable(r *http.Request, id controlIdentity) bool {
	if !knowledgeProtocol(r, id) || len(c.redeemKey) == 0 {
		return false
	}
	ctx := r.Context()
	tx, err := c.store.db.BeginTx(ctx, nil)
	if err != nil {
		return false
	}
	defer tx.Rollback()
	if _, err = enrolledKnowledgePrincipal(ctx, tx, r, id, c.now().Unix()); err != nil {
		return false
	}
	return c.store.knowledgeCurrentTx(ctx, tx)
}

func (c *controlPlane) knowledgeMAC(domain string, values ...any) string {
	// All callers use fixed-order arrays of bounded scalar fields.
	msg, err := json.Marshal(values)
	if err != nil {
		return ""
	}
	mac := hmac.New(sha256.New, c.redeemKey)
	mac.Write([]byte("mika/knowledge/" + domain + "/v1\x00"))
	mac.Write(msg)
	return hex.EncodeToString(mac.Sum(nil))
}

// Rebuild the complete scope twice: once to challenge and once before
// consuming it. The wire cannot supply a tenant, user, contract, task key,
// package, policy or claim. Private goal text is never part of a response.
func (c *controlPlane) knowledgeScopeTx(ctx context.Context, tx *sql.Tx, r *http.Request, id controlIdentity,
	p knowledgePrincipal, d knowledgeWire, now int64) (verifiedKnowledgeDecision, error) {
	v := verifiedKnowledgeDecision{Device: id.id, Tenant: id.tenant, User: p.user, TaskID: d.taskID,
		DecisionID: d.decisionID, Choice: d.choice, Purpose: d.purpose, KeyID: p.keyID, TermsVersion: 1, Now: now, TargetPackage: settingsPkg}
	prior, err := knowledgeDecisionEpochTx(ctx, tx, d.taskID, d.purpose)
	if err != nil {
		return v, err
	}
	// One grant and a permanent withdrawal per task/purpose. A later
	// opt-in requires a distinct task, not resurrection of its history.
	if (d.choice == "grant" && prior != 0) || (d.choice == "revoke" && prior != 1) {
		return v, errKnowledgeDecisionDenied
	}
	v.PriorEpoch = prior
	var task controlTask
	var steps, created int64
	var claimed, hasReport bool
	err = tx.QueryRowContext(ctx, `SELECT t.id,t.workflow_id,t.workflow_version,t.request_hash,t.status,
        t.created_at,t.step_count,t.claimed_at,t.claim_id IS NOT NULL,
        EXISTS(SELECT 1 FROM control_feedback f WHERE f.task_id=t.id)
        FROM control_tasks t WHERE t.id=? AND t.device_id=? AND t.tenant_id=?`,
		d.taskID, id.id, id.tenant).Scan(&task.ID, &task.WorkflowID, &task.WorkflowVersion, &task.requestHash,
		&task.Status, &created, &steps, &task.claimedAt, &claimed, &hasReport)
	if err != nil {
		return v, err
	}
	var policy string
	if d.choice == "revoke" {
		// A withdrawal is independent of a later APK update, a changed
		// permission, a disabled workflow, or a terminal task disposition.
		if prior == 0 {
			return v, errKnowledgeDecisionDenied
		}
		err = tx.QueryRowContext(ctx, `SELECT k.app_package,k.app_version FROM control_knowledge_consents k
          JOIN control_knowledge_decisions d ON d.receipt_id=k.receipt_id AND d.choice='grant'
          WHERE d.task_id=? AND d.purpose=? AND k.task_id=d.task_id AND k.purpose=d.purpose
          AND k.tenant_id=? AND k.device_id=? AND k.user_id=?`, d.taskID, d.purpose, id.tenant, id.id, p.user).Scan(&v.TargetPackage, &v.TargetVersion)
		if err != nil {
			return v, err
		}
	} else {
		if (task.WorkflowID != "system_device_info" && task.WorkflowID != generalID) || steps != 0 ||
			created <= 0 || created > now || !validDigest(task.requestHash) || hasReport || !knowledgeVersion(d.version) {
			return v, errKnowledgeDecisionDenied
		}
		wf, err := loadTaskContract(ctx, tx, c.store, task)
		if err != nil {
			return v, err
		}
		if !v1SettingsRead(wf) || wf.ID != task.WorkflowID || wf.Version != task.WorkflowVersion || wf.MinClient > id.version {
			return v, errKnowledgeDecisionDenied
		}
		switch task.Status {
		case stateQueued:
			if claimed || task.claimedAt.Valid || now-created >= 900 {
				return v, errKnowledgeDecisionDenied
			}
		case stateRunning:
			if !claimed || !task.claimedAt.Valid || task.claimedAt.Int64 > now ||
				now-task.claimedAt.Int64 >= int64(wf.Scope.MaxDurationSec) {
				return v, errKnowledgeDecisionDenied
			}
			v.ClaimEpoch, err = claimReceiptTx(ctx, tx, r, id, d.taskID, false)
			if err != nil {
				return v, err
			}
			if v.ClaimEpoch != 1 {
				return v, errKnowledgeDecisionDenied
			}
		default:
			return v, errKnowledgeDecisionDenied
		}
		// The PM version is an explicit part of the biometric signature.
		// A queued grant is not usable without independent live version
		// confirmation on the actual authenticated step.
		v.TargetVersion = d.version
		policy = c.knowledgeMAC("policy", wf.TaskKey, wf.Pre.TargetPackage, wf.Scope, wf.Completion, wf.ExecutionPolicy)
		if !validDigest(policy) {
			return v, errKnowledgeDecisionDenied
		}
	}
	if !knowledgeVersion(v.TargetVersion) {
		return v, errKnowledgeDecisionDenied
	}
	// A live task may finish while its owner withdraws consent. Its status
	// is an authority condition for opting in only, not for withdrawal.
	status := task.Status
	if d.choice == "revoke" {
		status = ""
	}
	v.ScopeDigest = c.knowledgeMAC("scope", v.Tenant, v.User, v.Device, p.binding, p.keyID, id.version,
		v.TaskID, task.WorkflowID, task.WorkflowVersion, status, created, task.requestHash,
		policy, v.ClaimEpoch, v.Purpose, v.Choice, v.TermsVersion, v.PriorEpoch, v.TargetPackage, v.TargetVersion)
	if !validDigest(v.ScopeDigest) {
		return v, errKnowledgeDecisionDenied
	}
	return v, nil
}
