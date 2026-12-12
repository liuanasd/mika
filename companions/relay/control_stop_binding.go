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
	"regexp"
	"strings"
)

//go:embed control_stop_evidence.sql
var stopEvidenceSchema string

func ensureStopEvidenceSchema(ctx context.Context, db *sql.DB) error {
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if _, err = tx.ExecContext(ctx, stopEvidenceSchema); err != nil {
		return err
	}
	return tx.Commit()
}

const stopHeader = "X-Mika-Stop"
const stopProfile = "fence_v1"
const stopBoot = "X-Mika-Boot"
const stopSession = "X-Mika-Session"
const stopKey = "X-Mika-Stop-Key"

var errStopUnavailable = errors.New("STOP evidence unavailable")
var stopIncarnation = regexp.MustCompile("^[a-f0-9]{32}$")

// boot is a fresh runtime incarnation, NOT an attestation of an OS restart.
// The server learns only a signed device assertion about local admission.
// Nothing here authorizes an action, reopens a task or proves user intent.
type stopPrincipal struct {
	keyID, user, binding, boot, session, service string
	public                                       *ecdsa.PublicKey
	expires                                      int64
}

func stopHeaderValue(r *http.Request, k string) string {
	h := r.Header.Values(k)
	if len(h) != 1 {
		return ""
	}
	return h[0]
}

func (c *controlPlane) stopMAC(domain string, fields ...any) string {
	if len(c.stopSecret) < 32 {
		return ""
	}
	msg, err := json.Marshal(fields)
	if err != nil {
		return ""
	}
	h := hmac.New(sha256.New, c.stopSecret)
	h.Write([]byte("mika/stop/" + domain + "/v1\x00"))
	h.Write(msg)
	return hex.EncodeToString(h.Sum(nil))
}

// The enrollment table has no public writer. A possession token alone is
// insufficient; the enrollment is single-purpose, device- and account-bound,
// with irreversible revocation on rotation even if old values are restored.
func (c *controlPlane) stopPrincipalTx(ctx context.Context, tx *sql.Tx, r *http.Request, id controlIdentity, now int64, capability bool) (stopPrincipal, error) {
	var p stopPrincipal
	if !hasControlDeviceBindingHeaders(r, id) || stopHeaderValue(r, stopHeader) != stopProfile ||
		!id.general || id.version < scopedGeneralMin || !validTenantID(id.tenant) || id.tenant == "default" ||
		c.stopOrigin.IsZero() || len(c.stopSecret) < 32 {
		return p, errStopUnavailable
	}
	tokenHash, fpHash := digest(bearer(r)), digest(r.Header.Get("X-Mika-Device-Fingerprint"))
	var encoded []byte
	var attested string
	err := tx.QueryRowContext(ctx, `SELECT k.key_id,k.user_id,k.binding_hash,k.expires_at,k.spki_der,k.attestation_digest
        FROM control_v1_stop_keys k JOIN control_devices d ON d.id=k.device_id AND d.user_id=k.user_id AND d.tenant_id=k.tenant_id
        JOIN control_users u ON d.user_id=u.id AND u.tenant_id=k.tenant_id
        WHERE d.id=? AND d.tenant_id=? AND d.revoked=0 AND d.token_hash=? AND d.fingerprint_hash=?
        AND k.key_policy='p256_hw_own_device_stop_v1' AND k.revoked_at IS NULL AND k.attested_at<=? AND k.expires_at>?
        AND NOT EXISTS(SELECT 1 FROM control_knowledge_device_keys x WHERE x.key_id=k.key_id)`,
		id.id, id.tenant, tokenHash, fpHash, now, now).Scan(&p.keyID, &p.user, &p.binding, &p.expires, &encoded, &attested)
	if err != nil {
		return p, err
	}
	binding, _ := json.Marshal([]string{"mika/stop/binding/v1", id.tenant, p.user, id.id, tokenHash, fpHash})
	if p.user == "" || !matches(string(binding), p.binding) || !matches(string(encoded), p.keyID) ||
		!validDigest(attested) || attested == strings.Repeat("0", 64) {
		return p, errStopUnavailable
	}
	parsed, err := x509.ParsePKIXPublicKey(encoded)
	pub, ok := parsed.(*ecdsa.PublicKey)
	if err != nil || !ok || pub.Curve != elliptic.P256() {
		return p, errStopUnavailable
	}
	canonical, err := x509.MarshalPKIXPublicKey(pub)
	if err != nil || !bytes.Equal(encoded, canonical) {
		return p, errStopUnavailable
	}
	p.public = pub
	p.service = digest(string(c.stopSecret))[:32]
	if capability {
		return p, nil
	}
	p.boot, p.session = stopHeaderValue(r, stopBoot), stopHeaderValue(r, stopSession)
	if !stopIncarnation.MatchString(p.boot) || !stopIncarnation.MatchString(p.session) || p.boot == p.session ||
		p.boot == strings.Repeat("0", 32) || p.session == strings.Repeat("0", 32) || stopHeaderValue(r, stopKey) != p.keyID {
		return p, errStopUnavailable
	}
	return p, nil
}

func (c *controlPlane) stopCapable(r *http.Request, id controlIdentity) bool {
	if stopHeaderValue(r, stopHeader) != stopProfile {
		return false
	}
	tx, err := c.store.db.BeginTx(r.Context(), nil)
	if err != nil {
		return false
	}
	defer tx.Rollback()
	_, err = c.stopPrincipalTx(r.Context(), tx, r, id, c.now().Unix(), true)
	return err == nil
}

// Never backfill an old claim from a later ACK. Snapshot task, credential,
// incarnation and the exact Settings contract in the original claim transaction.
// The separate v1 claim receipt is independently recomputed again for proof.
func (c *controlPlane) stopBindingTx(ctx context.Context, tx *sql.Tx, id controlIdentity, p stopPrincipal, task controlTask, wf workflowContract) (string, int64, error) {
	if !v1SettingsRead(wf) || wf.ID != task.WorkflowID || wf.Version != task.WorkflowVersion || !validDigest(task.requestHash) ||
		(wf.ID != generalID && wf.ID != "system_device_info") || wf.MinClient > id.version {
		return "", 0, errStopUnavailable
	}
	var claimed int64
	var receipt string
	err := tx.QueryRowContext(ctx, `SELECT b.binding_hash,t.claimed_at FROM control_tasks t
        JOIN control_v1_claim_receipts b ON b.task_id=t.id AND b.invalidated=0
        WHERE t.id=? AND t.device_id=? AND t.tenant_id=? AND t.claimed_at IS NOT NULL`,
		task.ID, id.id, id.tenant).Scan(&receipt, &claimed)
	if err != nil || !validDigest(receipt) || claimed <= 0 {
		return "", 0, errStopUnavailable
	}
	mac := c.stopMAC("claim", id.id, id.tenant, p.user, p.keyID, p.binding, p.service, p.boot, p.session,
		task.ID, task.requestHash, digest(task.input), task.WorkflowID, task.WorkflowVersion,
		wf.Pre.TargetPackage, wf.Scope, wf.Completion, wf.ExecutionPolicy, wf.AppIntents, receipt, claimed)
	if !validDigest(mac) {
		return "", 0, errStopUnavailable
	}
	return mac, claimed, nil
}

func (c *controlPlane) bindStopClaimTx(ctx context.Context, tx *sql.Tx, r *http.Request, id controlIdentity,
	task controlTask, wf workflowContract, first bool, now int64) error {
	indicated := len(r.Header.Values(stopHeader))+len(r.Header.Values(stopBoot))+
		len(r.Header.Values(stopSession))+len(r.Header.Values(stopKey)) > 0
	if !indicated {
		// An unregistered legacy device has no new requirements or proof.
		// A registered device cannot suppress a header to bypass its binding,
		// including after key expiry, credential rotation or revocation.
		var required bool
		err := tx.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM control_v1_stop_keys WHERE device_id=?)", id.id).Scan(&required)
		if err != nil || required {
			return errStopUnavailable
		}
		return nil
	}
	p, err := c.stopPrincipalTx(ctx, tx, r, id, now, false)
	if err != nil {
		return err
	}
	mac, claimed, err := c.stopBindingTx(ctx, tx, id, p, task, wf)
	if err != nil {
		return err
	}
	if first {
		_, err = tx.ExecContext(ctx, `INSERT INTO control_v1_stop_bindings(task_id,key_id,service_id,binding_digest,claimed_at)
            VALUES(?,?,?,?,?)`, task.ID, p.keyID, p.service, mac, claimed)
		return err
	}
	var ok bool
	err = tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM control_v1_stop_bindings b
        JOIN control_v1_claim_receipts r ON r.task_id=b.task_id AND r.state_epoch=1 AND r.invalidated=0
        WHERE b.task_id=? AND b.key_id=? AND b.service_id=? AND b.binding_digest=? AND b.claimed_at=?)`,
		task.ID, p.keyID, p.service, mac, claimed).Scan(&ok)
	if err != nil || !ok {
		return errStopUnavailable
	}
	return nil
}
