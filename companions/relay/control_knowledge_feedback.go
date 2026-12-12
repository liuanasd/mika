package main

import (
	"context"
	"crypto/ecdsa"
	"crypto/sha256"
	"database/sql"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"regexp"
	"strconv"
	"strings"
)

const knowledgeWireMax = 2048

var knowledgeDecisionID = regexp.MustCompile("^[a-f0-9]{32}$")

type knowledgeWire struct {
	taskID, decisionID, keyID, choice, purpose, version string
	challenge                                           bool
	epoch, expiry                                       int64
	nonce, signature                                    string
	plan                                                *planGrantScope
}

// Parse one exact envelope. A rating, status, duplicate key, null, unknown
// field, case variant or trailing value must not be interpreted as consent.
func parseKnowledgeWire(w http.ResponseWriter, r *http.Request) (knowledgeWire, bool) {
	var d knowledgeWire
	media, _, _ := strings.Cut(r.Header.Get("Content-Type"), ";")
	if media != "application/json" || len(r.Header.Values("Content-Type")) != 1 ||
		len(r.Header.Values("Content-Encoding")) != 0 || r.ContentLength > knowledgeWireMax {
		return d, false
	}
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, knowledgeWireMax))
	dec.UseNumber()
	next := func(want any) bool { v, err := dec.Token(); return err == nil && v == want }
	if !next(json.Delim('{')) || !next("knowledge_decision") || !next(json.Delim('{')) {
		return d, false
	}
	fields := make(map[string]any, 10)
	for dec.More() {
		k, err := dec.Token()
		name, ok := k.(string)
		if err != nil || !ok || len(fields) >= 12 || fields[name] != nil {
			return d, false
		}
		value, err := dec.Token()
		if err != nil {
			return d, false
		}
		switch value.(type) {
		case string, json.Number:
		default:
			return d, false
		}
		fields[name] = value
	}
	if !next(json.Delim('}')) || !next(json.Delim('}')) {
		return d, false
	}
	if _, err := dec.Token(); err != io.EOF {
		return d, false
	}
	str := func(k string) string { v, _ := fields[k].(string); return v }
	number := func(k string) int64 {
		value, ok := fields[k].(json.Number)
		n, err := value.Int64()
		if !ok || err != nil || n < 0 || n > 9007199254740991 || strconv.FormatInt(n, 10) != value.String() {
			return -1
		}
		return n
	}
	d.taskID, d.decisionID, d.keyID, d.purpose = str("task_id"), str("decision_id"), str("key_id"), str("purpose")
	if !workflowIDPattern.MatchString(d.taskID) || !knowledgeDecisionID.MatchString(d.decisionID) ||
		!validDigest(d.keyID) || number("terms_version") != 1 ||
		d.purpose != "distill" && d.purpose != "private_reuse" && d.purpose != "audit_export" {
		return d, false
	}
	switch str("op") {
	case "plan_challenge":
		d.challenge, d.choice, d.version = true, str("choice"), str("target_version")
		d.plan = &planGrantScope{str("app_package"), d.version, str("signing_digest"), str("goal_digest"), number("learning_epoch")}
		return d, len(fields) == 12 && d.choice == "grant" && d.purpose != "audit_export" && d.plan.valid(d.taskID)
	case "challenge":
		d.challenge = true
		d.choice = str("choice")
		d.version = str("target_version")
		return d, (d.choice == "grant" && len(fields) == 8 && knowledgeVersion(d.version)) ||
			(d.choice == "revoke" && len(fields) == 7)
	case "opt_in", "withdraw":
		d.choice = "grant"
		if str("op") == "withdraw" {
			d.choice = "revoke"
		}
		d.epoch, d.expiry = number("expected_epoch"), number("requested_expiry")
		d.nonce, d.signature = str("nonce"), str("signature")
		return d, len(fields) == 10 && d.epoch >= 0 && d.expiry >= 0 && validDigest(d.nonce) &&
			len(d.signature) >= 10 && len(d.signature) <= 96 && ((d.choice == "revoke") == (d.expiry == 0))
	}
	return d, false
}

type pendingKnowledgeDecision struct {
	keyID, taskID, choice, purpose, version, scope, salt string
	prior, issued, deadline                              int64
}

func (c *controlPlane) knowledgeFeedback(w http.ResponseWriter, r *http.Request, id controlIdentity) {
	w.Header().Set("Cache-Control", "no-store")
	denied := func() { controlError(w, http.StatusForbidden, "KNOWLEDGE_DECISION_UNAVAILABLE") }
	if !knowledgeProtocol(r, id) || len(c.redeemKey) == 0 {
		denied()
		return
	}
	d, ok := parseKnowledgeWire(w, r)
	if !ok {
		controlError(w, http.StatusBadRequest, "INVALID_KNOWLEDGE_DECISION")
		return
	}
	ctx := r.Context()
	tx, err := c.store.db.BeginTx(ctx, nil)
	if err != nil {
		controlStorageError(w)
		return
	}
	defer tx.Rollback()
	now := c.now().Unix()
	p, err := enrolledKnowledgePrincipal(ctx, tx, r, id, now)
	if err != nil || d.keyID != p.keyID || !c.store.knowledgeCurrentTx(ctx, tx) {
		denied()
		return
	}
	out, err := c.processKnowledgeDecisionTx(ctx, tx, r, id, p, d, now)
	if err != nil {
		// No task, proof, device or tenant oracle. Never emit a decoder,
		// signature, driver or ledger error to the caller or production logs.
		denied()
		return
	}
	if tx.Commit() != nil {
		controlStorageError(w)
		return
	}
	writeJSON(w, http.StatusOK, out)
}

func knowledgeAck(d knowledgeWire, epoch, expiry int64) map[string]any {
	return map[string]any{"decision_id": d.decisionID, "purpose": d.purpose, "accepted": true, "epoch": epoch, "expires_at": expiry}
}

func (c *controlPlane) processKnowledgeDecisionTx(ctx context.Context, tx *sql.Tx, r *http.Request, id controlIdentity,
	p knowledgePrincipal, d knowledgeWire, now int64) (map[string]any, error) {
	denied := errKnowledgeDecisionDenied
	if d.plan != nil {
		return c.planChallengeTx(ctx, tx, id, p, d, now)
	}
	var requestHash string
	if !d.challenge {
		requestHash = c.knowledgeMAC("retry", d.keyID, p.binding, d.decisionID, d.taskID, d.choice, d.purpose, d.epoch, d.expiry, d.nonce, d.signature)
		if !validDigest(requestHash) {
			return nil, denied
		}
	}
	var prev string
	var epoch, expires int64
	err := tx.QueryRowContext(ctx, `SELECT request_digest,epoch,expires_at FROM control_knowledge_decision_acks WHERE decision_id=?`,
		d.decisionID).Scan(&prev, &epoch, &expires)
	if err == nil {
		// Only the identical signed retry, current key and current decision
		// may get this ACK. Neither the challenge nor the grant is recreated.
		if d.challenge || prev != requestHash || epoch != d.epoch+1 || expires != d.expiry {
			return nil, denied
		}
		current, err := knowledgeDecisionEpochTx(ctx, tx, d.taskID, d.purpose)
		if err != nil || current != epoch {
			return nil, denied
		}
		if d.choice == "grant" {
			var live bool
			err = tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM control_knowledge_issued_consent
                WHERE task_id=? AND purpose=? AND epoch=? AND device_id=? AND tenant_id=? AND user_id=? AND expires_at=?)`,
				d.taskID, d.purpose, epoch, id.id, id.tenant, p.user, expires).Scan(&live)
			if err != nil || !live || expires <= now {
				return nil, denied
			}
		} else {
			// A retry acknowledges an actual durable withdrawal, never
			// an isolated ACK left over from a partial restore.
			var withdrawn bool
			err = tx.QueryRowContext(ctx, `SELECT EXISTS(
                SELECT 1 FROM control_knowledge_decisions w
                JOIN control_knowledge_consents k ON k.receipt_id=w.receipt_id AND k.task_id=w.task_id AND k.purpose=w.purpose
                JOIN control_knowledge_revocations b ON b.subject_type='consent' AND b.subject_id=k.receipt_id
                WHERE w.decision_id=? AND w.key_id=? AND w.task_id=? AND w.purpose=?
                 AND w.choice='revoke' AND w.epoch=2 AND k.tenant_id=? AND k.user_id=? AND k.device_id=?)`,
				d.decisionID, p.keyID, d.taskID, d.purpose, id.tenant, p.user, id.id).Scan(&withdrawn)
			if err != nil || !withdrawn {
				return nil, denied
			}
		}
		return knowledgeAck(d, epoch, expires), nil
	}
	if !errors.Is(err, sql.ErrNoRows) {
		return nil, err
	}

	var x pendingKnowledgeDecision
	err = tx.QueryRowContext(ctx, `SELECT key_id,task_id,choice,purpose,app_version,scope_digest,salt,prior_epoch,issued_at,expires_at
        FROM control_knowledge_challenges WHERE decision_id=?`, d.decisionID).
		Scan(&x.keyID, &x.taskID, &x.choice, &x.purpose, &x.version, &x.scope, &x.salt, &x.prior, &x.issued, &x.deadline)
	fresh := errors.Is(err, sql.ErrNoRows)
	if !fresh && err != nil {
		return nil, err
	}
	if fresh {
		if !d.challenge {
			return nil, denied
		}
	} else {
		if x.keyID != p.keyID || x.taskID != d.taskID || x.choice != d.choice || x.purpose != d.purpose ||
			x.deadline <= now || x.issued > now || (d.challenge && d.choice == "grant" && d.version != x.version) {
			return nil, denied
		}
		d.version = x.version
	}
	v, err := c.knowledgeScopeTx(ctx, tx, r, id, p, d, now)
	if err != nil {
		return nil, err
	}
	if fresh {
		x = pendingKnowledgeDecision{scope: v.ScopeDigest, issued: now, deadline: now + knowledgeNonceSeconds,
			salt: digest(secret()), prior: v.PriorEpoch, version: v.TargetVersion}
	}
	if v.PriorEpoch != x.prior || x.scope != v.ScopeDigest || v.TargetVersion != x.version || x.deadline > p.expiresAt {
		return nil, denied
	}
	if d.choice == "grant" {
		v.ExpiresAt = x.issued + knowledgeApprovalSeconds
		if v.ExpiresAt > p.expiresAt {
			return nil, denied
		}
	}
	nonce := c.knowledgeMAC("nonce", d.decisionID, x.scope, x.salt, x.issued, x.deadline)
	if !validDigest(nonce) {
		return nil, denied
	}
	if d.challenge {
		if fresh {
			// Bound temporary storage and invalidate the previous open
			// prompt on the same task/purpose. No background retry queue.
			if _, err = tx.ExecContext(ctx, `DELETE FROM control_knowledge_challenges WHERE decision_id IN (
                SELECT decision_id FROM control_knowledge_challenges WHERE expires_at<=? ORDER BY expires_at LIMIT 16
            ) OR (key_id=? AND task_id=? AND purpose=?)`, now, p.keyID, d.taskID, d.purpose); err != nil {
				return nil, err
			}
			_, err = tx.ExecContext(ctx, `INSERT INTO control_knowledge_challenges
                (decision_id,key_id,task_id,choice,purpose,app_version,prior_epoch,scope_digest,salt,issued_at,expires_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?)`, d.decisionID, p.keyID, d.taskID, d.choice, d.purpose,
				x.version, x.prior, x.scope, x.salt, x.issued, x.deadline)
			if err != nil {
				return nil, err
			}
		}
		return map[string]any{"decision_id": d.decisionID, "purpose": d.purpose, "choice": d.choice, "task_id": d.taskID,
			"terms_version": 1, "app_package": v.TargetPackage, "app_version": v.TargetVersion, "prior_epoch": v.PriorEpoch,
			"scope_digest": x.scope, "expires_at": v.ExpiresAt, "challenge_expires_at": x.deadline, "nonce": nonce}, nil
	}
	if d.nonce != nonce || d.epoch != x.prior || d.expiry != v.ExpiresAt {
		return nil, denied
	}
	signature, err := base64.RawURLEncoding.Strict().DecodeString(d.signature)
	if err != nil || len(signature) > 72 || base64.RawURLEncoding.EncodeToString(signature) != d.signature {
		return nil, denied
	}
	msg := strings.Join([]string{"mika/knowledge/decision/v1", d.taskID, d.decisionID, p.keyID, d.purpose, d.choice,
		"1", v.TargetPackage, v.TargetVersion, x.scope, strconv.FormatInt(v.PriorEpoch, 10), strconv.FormatInt(v.ExpiresAt, 10),
		strconv.FormatInt(x.deadline, 10), nonce}, "\n")
	sum := sha256.Sum256([]byte(msg))
	if !ecdsa.VerifyASN1(p.public, sum[:], signature) {
		return nil, denied
	}
	v.ProofDigest = digest("mika/knowledge/proof/v1\x00" + msg + "\x00" + d.signature)
	// A signature authenticates one decision only. Consume and write the
	// immutable retry projection in the same transaction as the issuer.
	consumed, err := tx.ExecContext(ctx, `DELETE FROM control_knowledge_challenges
        WHERE decision_id=? AND key_id=? AND scope_digest=? AND prior_epoch=? AND expires_at>unixepoch()`,
		d.decisionID, p.keyID, x.scope, x.prior)
	if err != nil {
		return nil, err
	}
	if n, e := consumed.RowsAffected(); e != nil || n != 1 {
		return nil, denied
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO control_knowledge_decision_acks
        (decision_id,key_id,request_digest,task_id,purpose,epoch,expires_at) VALUES(?,?,?,?,?,?,?)`,
		d.decisionID, p.keyID, requestHash, d.taskID, d.purpose, v.PriorEpoch+1, v.ExpiresAt)
	if err != nil {
		return nil, err
	}
	epoch, expires, err = c.store.applyKnowledgeDecisionTx(ctx, tx, v)
	if err != nil || epoch != v.PriorEpoch+1 || expires != v.ExpiresAt {
		return nil, denied
	}
	return knowledgeAck(d, epoch, expires), nil
}
