package main

import (
	"context"
	"crypto/ecdsa"
	"crypto/sha256"
	"crypto/x509"
	"database/sql"
	"encoding/base64"
	"strconv"
	"strings"
)

// The current one-shot checkpoint is the server nonce, consumed by the
// reservation CAS. No new purpose, target app, permission lifetime or epoch.
func (c *controlPlane) renewPlanConsent(ctx context.Context, tx *sql.Tx, in *planV2Input, run *planV2Run, purpose, encoded string) bool {
	t := &run.Trace
	now := c.now().Unix()
	if len(in.Apps) != 1 || t.Revision < 2 || t.Revision != in.GoalRevision+1 || t.HadHold || t.Guarded || t.Unresolved != 0 ||
		in.Step > planV2MaxSteps || in.CheckpointID == "" || in.CheckpointID != run.Session.ID || in.RevisionNote == "" || len(encoded) > 100 ||
		in.RevisionExpiry <= now || in.RevisionExpiry > now+90 || !trainerCheckProfile(in, t) {
		return false
	}
	app := in.Apps[0]
	if app.Package != t.EntryPackage || app.Signer != t.EntrySigningDigest || app.Version != t.EntryVersion || app.System == nil ||
		!trainerROM(in.ROMFamily) || in.AndroidAPI < 23 || in.AndroidAPI > 100 {
		return false
	}
	sig, e := base64.RawURLEncoding.Strict().DecodeString(encoded)
	if e != nil || len(sig) < 8 || len(sig) > 72 || base64.RawURLEncoding.EncodeToString(sig) != encoded {
		return false
	}
	var receipt, key string
	var der []byte
	e = tx.QueryRowContext(ctx, `SELECT l.receipt_id,d.key_id,k.spki_der FROM control_plan_learning_live l
 JOIN control_knowledge_decisions d ON d.receipt_id=l.receipt_id AND d.choice='grant'
 JOIN control_knowledge_device_keys k ON k.key_id=d.key_id AND k.revoked_at IS NULL
 WHERE l.task_id=? AND l.purpose=? AND l.tenant_id=? AND l.device_id=? AND l.learning_epoch=? AND l.revision=?
 AND l.app_package=? AND l.app_version=? AND l.app_signer=? AND `+planLearningEnabled, t.TaskID, purpose, t.TenantID, t.DeviceID, t.LearningEpoch,
		in.GoalRevision, app.Package, app.Version, app.Signer).Scan(&receipt, &key, &der)
	if e != nil {
		return false
	}
	public, e := x509.ParsePKIXPublicKey(der)
	p, ok := public.(*ecdsa.PublicKey)
	if e != nil || !ok {
		return false
	}
	msg := strings.Join([]string{"mika/knowledge/revision/v1", t.TaskID, in.CheckpointID, strconv.Itoa(t.Revision), purpose, key,
		app.Package, app.Version, app.Signer, strconv.FormatBool(*app.System), in.ROMFamily, strconv.Itoa(in.AndroidAPI),
		strconv.FormatInt(t.LearningEpoch, 10), digest(in.Goal), digest(in.RevisionNote), strconv.FormatInt(in.RevisionExpiry, 10)}, "\n")
	sum := sha256.Sum256([]byte(msg))
	if !ecdsa.VerifyASN1(p, sum[:], sig) {
		return false
	}
	_, e = tx.ExecContext(ctx, `INSERT INTO control_plan_consent_extensions(receipt_id,revision,proof_hash,at_time) VALUES(?,?,?,?)`,
		receipt, t.Revision, c.knowledgeMAC("revision_evidence", msg, encoded), now)
	return e == nil
}
