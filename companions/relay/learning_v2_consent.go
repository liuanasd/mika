package main

import (
	"context"
	"crypto/ecdsa"
	"crypto/sha256"
	"database/sql"
	"encoding/base64"
	"errors"
	"net/http"
	"regexp"
	"strconv"
	"strings"
)

// Distilling this run and reusing reviewed private knowledge are separate,
// optional capabilities. Device authentication and execution never imply either.
// The handset only knows a new immutable task UUID before the first plan call.
// Challenge that UUID and the single target's attested identity first; consume
// the signature only in the transaction that binds the actual dispatch.
type planGrantScope struct {
	pkg, version, signer, goalDigest string
	epoch                            int64
}

var planKnowledgeVersion = regexp.MustCompile(`^[1-9][0-9]{0,18}$`)

func (g planGrantScope) valid(task string) bool {
	return planV2TaskID.MatchString(task) && packagePattern.MatchString(g.pkg) && len(g.pkg) <= 160 &&
		!planV2Dashboard(g.pkg) && planKnowledgeVersion.MatchString(g.version) &&
		validDigest(g.signer) && validDigest(g.goalDigest) && g.signer != strings.Repeat("0", 64) &&
		g.goalDigest != strings.Repeat("0", 64) && g.epoch > 0 && g.epoch <= maxKnowledgeGeneration
}

func (c *controlPlane) planGrantDigest(id controlIdentity, p knowledgePrincipal, d knowledgeWire) string {
	g := d.plan
	return c.knowledgeMAC("native_plan_scope", id.tenant, p.user, id.id, p.binding, p.keyID, id.version,
		d.taskID, d.decisionID, d.purpose, 1, g.pkg, g.version, g.signer, g.goalDigest, g.epoch)
}

func (c *controlPlane) planChallengeTx(ctx context.Context, tx *sql.Tx, id controlIdentity, p knowledgePrincipal, d knowledgeWire, now int64) (map[string]any, error) {
	no := errKnowledgeDecisionDenied
	if on, epoch, err := experiencePreference(ctx, tx, id.tenant, id.id); err != nil || !on || epoch != 0 {
		return nil, no
	}
	if !d.plan.valid(d.taskID) || d.plan.epoch/1000 < now-180 || d.plan.epoch/1000 > now+30 || p.expiresAt < now+knowledgeApprovalSeconds {
		return nil, no
	}
	var taken bool
	if e := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM control_tasks WHERE id=?)
	    OR EXISTS(SELECT 1 FROM control_knowledge_decision_acks WHERE decision_id=?)
	    OR EXISTS(SELECT 1 FROM control_knowledge_decisions WHERE task_id=?)`, d.taskID, d.decisionID, d.taskID).Scan(&taken); e != nil || taken {
		return nil, no
	}
	scope := c.planGrantDigest(id, p, d)
	if !validDigest(scope) {
		return nil, no
	}
	if _, e := tx.ExecContext(ctx, `DELETE FROM control_knowledge_challenges WHERE decision_id IN
	 (SELECT decision_id FROM control_knowledge_challenges WHERE expires_at<=? ORDER BY expires_at LIMIT 16)`, now); e != nil {
		return nil, e
	}
	var salt string
	var issued, deadline int64
	e := tx.QueryRowContext(ctx, `SELECT salt,issued_at,expires_at FROM control_knowledge_challenges
	  WHERE key_id=? AND decision_id=? AND task_id=? AND purpose=? AND choice='grant'
	  AND scope_digest=? AND prior_epoch=0 AND app_version=?`, p.keyID, d.decisionID, d.taskID, d.purpose, scope, d.version).Scan(&salt, &issued, &deadline)
	if errors.Is(e, sql.ErrNoRows) {
		// Repeated or abandoned opt-ins cannot fill the learning queue.
		salt, issued, deadline = digest(secret()), now, now+knowledgeNonceSeconds
		r, err := tx.ExecContext(ctx, `INSERT INTO control_knowledge_challenges
		   (decision_id,key_id,task_id,purpose,choice,app_version,prior_epoch,scope_digest,salt,issued_at,expires_at)
		   SELECT ?,?,?,?,'grant',?,0,?,?,?,? WHERE
		   (SELECT COUNT(*) FROM control_knowledge_challenges WHERE key_id=? AND expires_at>?)<8`,
			d.decisionID, p.keyID, d.taskID, d.purpose, d.version, scope, salt, issued, deadline, p.keyID, now)
		if err != nil {
			return nil, no
		}
		if n, e := r.RowsAffected(); e != nil || n != 1 {
			return nil, no
		}
	} else if e != nil || issued > now || deadline <= now {
		return nil, no
	}
	return map[string]any{"decision_id": d.decisionID, "purpose": d.purpose, "choice": "grant", "task_id": d.taskID,
		"terms_version": 1, "app_package": d.plan.pkg, "app_version": d.version, "prior_epoch": 0,
		"scope_digest": scope, "expires_at": issued + knowledgeApprovalSeconds, "challenge_expires_at": deadline,
		"nonce": c.knowledgeMAC("native_plan_nonce", d.decisionID, scope, salt, issued, deadline)}, nil
}

func planV2Consent(ctx context.Context, tx *sql.Tx, c *controlPlane, r *http.Request, id controlIdentity, t *planV2Trace, goalDigest string) error {
	learn, reuse := t.LearningAllowed, t.ReuseAllowed
	t.LearningAllowed, t.ReuseAllowed = false, false
	if !learn && !reuse {
		return nil
	}
	if on, epoch, err := experiencePreference(ctx, tx, t.TenantID, t.DeviceID); err != nil || !on || epoch != 0 {
		return nil
	}
	g := &planGrantScope{t.EntryPackage, t.EntryVersion, t.EntrySigningDigest, goalDigest, t.LearningEpoch}
	if !g.valid(t.TaskID) || !generalKeySyntax.MatchString(t.TaskKey) || t.Revision != 1 || len(t.Steps) != 0 ||
		t.DeviceID != id.id || t.TenantID != id.tenant || len(c.redeemKey) == 0 || !knowledgeProtocol(r, id) || !c.store.knowledgeCurrentTx(ctx, tx) {
		return nil
	}
	now := c.now().Unix()
	p, e := enrolledKnowledgePrincipal(ctx, tx, r, id, now)
	if e != nil {
		return nil
	}
	for _, x := range []struct {
		requested       bool
		header, purpose string
		granted         *bool
	}{
		{learn, "X-Mika-V2-Distill", "distill", &t.LearningAllowed}, {reuse, "X-Mika-V2-Reuse", "private_reuse", &t.ReuseAllowed},
	} {
		h := r.Header.Values(x.header)
		if !x.requested || len(h) != 1 || len(h[0]) > 200 {
			continue
		}
		parts := strings.Split(h[0], ".")
		if len(parts) != 3 || !knowledgeDecisionID.MatchString(parts[0]) || !validDigest(parts[1]) {
			continue
		}
		d := knowledgeWire{taskID: t.TaskID, decisionID: parts[0], keyID: p.keyID, choice: "grant", purpose: x.purpose,
			version: g.version, nonce: parts[1], signature: parts[2], plan: g}
		if _, e = tx.ExecContext(ctx, "SAVEPOINT v2_opt_in"); e != nil {
			return nil
		}
		issued := c.consumePlanGrant(ctx, tx, id, p, d, t.TaskKey, now) == nil
		if !issued {
			// A partially written decision is never an execution permission.
			// Abort dispatch only if even the SQLite rollback is unavailable.
			if _, e = tx.ExecContext(ctx, "ROLLBACK TO v2_opt_in"); e != nil {
				return e
			}
		}
		if _, e = tx.ExecContext(ctx, "RELEASE v2_opt_in"); e != nil {
			return e
		}
		*x.granted = issued
	}
	return nil
}

func (c *controlPlane) consumePlanGrant(ctx context.Context, tx *sql.Tx, id controlIdentity, p knowledgePrincipal, d knowledgeWire, taskKey string, now int64) error {
	no := errKnowledgeDecisionDenied
	scope, g := c.planGrantDigest(id, p, d), d.plan
	var salt, requestHash, binding string
	var issued, deadline int64
	e := tx.QueryRowContext(ctx, `SELECT x.salt,x.issued_at,x.expires_at,t.request_hash,v.binding_hash
	  FROM control_knowledge_challenges x JOIN control_tasks t ON t.id=x.task_id
	  JOIN control_plan_v2 v ON v.task_id=t.id AND v.invalidated=0
	  WHERE x.decision_id=? AND x.key_id=? AND x.task_id=? AND x.purpose=? AND x.choice='grant'
	  AND x.scope_digest=? AND x.prior_epoch=0 AND x.app_version=? AND x.expires_at>unixepoch()
	  AND t.device_id=? AND t.tenant_id=? AND t.workflow_id='general_explore' AND t.workflow_version=2
	  AND t.status='RUNNING' AND t.terminal_at IS NULL AND t.created_at>=x.issued_at AND t.created_at<=?
	  AND t.step_count<=1 AND NOT EXISTS(SELECT 1 FROM control_feedback f WHERE f.task_id=t.id)`,
		d.decisionID, p.keyID, d.taskID, d.purpose, scope, d.version, id.id, id.tenant, now).Scan(&salt, &issued, &deadline, &requestHash, &binding)
	exp := issued + knowledgeApprovalSeconds
	if e != nil || issued > now || deadline <= now || exp > p.expiresAt || !validDigest(requestHash) || !validDigest(binding) ||
		d.nonce != c.knowledgeMAC("native_plan_nonce", d.decisionID, scope, salt, issued, deadline) {
		return no
	}
	sig, e := base64.RawURLEncoding.Strict().DecodeString(d.signature)
	if e != nil || len(sig) < 8 || len(sig) > 72 || base64.RawURLEncoding.EncodeToString(sig) != d.signature {
		return no
	}
	msg := strings.Join([]string{"mika/knowledge/plan/v2", d.taskID, d.decisionID, p.keyID, d.purpose, "grant", "1",
		g.pkg, g.version, scope, "0", strconv.FormatInt(exp, 10), strconv.FormatInt(deadline, 10), d.nonce,
		g.signer, g.goalDigest, strconv.FormatInt(g.epoch, 10)}, "\n")
	sum := sha256.Sum256([]byte(msg))
	if !ecdsa.VerifyASN1(p.public, sum[:], sig) || !c.store.knowledgeCurrentTx(ctx, tx) {
		return no
	}
	proof := digest("mika/knowledge/plan_proof/v2\x00" + msg + "\x00" + d.signature)
	receipt := c.knowledgeMAC("native_plan_receipt", d.decisionID, p.keyID, scope, proof, d.taskID, d.purpose, exp)
	if !validDigest(receipt) {
		return no
	}
	r, e := tx.ExecContext(ctx, `DELETE FROM control_knowledge_challenges WHERE decision_id=? AND key_id=?
	   AND scope_digest=? AND expires_at>unixepoch()`, d.decisionID, p.keyID, scope)
	if e != nil {
		return e
	}
	if n, e := r.RowsAffected(); e != nil || n != 1 {
		return no
	}
	if _, e = tx.ExecContext(ctx, `INSERT INTO control_knowledge_decision_acks
	 (decision_id,key_id,request_digest,task_id,purpose,epoch,expires_at) VALUES(?,?,?,?,?,1,?)`,
		d.decisionID, p.keyID, c.knowledgeMAC("plan_ack", proof, receipt), d.taskID, d.purpose, exp); e != nil {
		return e
	}
	if _, e = tx.ExecContext(ctx, `INSERT INTO control_knowledge_consents
	 (receipt_id,purpose,terms_version,task_id,tenant_id,user_id,device_id,workflow_id,workflow_version,
	 task_key,app_package,app_version,epoch,issued_at,expires_at) VALUES(?,?,1,?,?,?,?,'general_explore',2,?,?,?,1,?,?)`,
		receipt, d.purpose, d.taskID, id.tenant, p.user, id.id, taskKey, g.pkg, g.version, now, exp); e != nil {
		return e
	}
	if _, e = tx.ExecContext(ctx, `INSERT INTO control_plan_learning_grants
	  (receipt_id,task_id,purpose,app_signer,learning_epoch,revision,binding_hash) VALUES(?,?,?,?,?,1,?)`,
		receipt, d.taskID, d.purpose, g.signer, g.epoch, binding); e != nil {
		return e
	}
	if d.purpose == "distill" {
		// Durable outbox only for an explicit opt-in. A full queue simply
		// declines the optional grant, never losing a previously granted item.
		res, e := tx.ExecContext(ctx, `INSERT INTO control_plan_learning_jobs(task_id,receipt_id)
		  SELECT ?,? WHERE NOT EXISTS(SELECT 1 FROM control_plan_learning_jobs WHERE status='pending' LIMIT 1 OFFSET 63)
		  AND `+planLearningEnabled, d.taskID, receipt)
		if e != nil {
			return e
		}
		if n, e := res.RowsAffected(); e != nil || n != 1 {
			return no
		}
	}
	if _, e = tx.ExecContext(ctx, `INSERT INTO control_knowledge_decisions
	 (decision_id,task_id,purpose,choice,epoch,receipt_id,key_id,scope_digest,proof_digest,request_hash,claim_epoch,decided_at)
	 VALUES(?,?,?,'grant',1,?,?,?,?,?,1,?)`,
		d.decisionID, d.taskID, d.purpose, receipt, p.keyID, scope, proof, requestHash, now); e != nil {
		return e
	}
	if !c.store.knowledgeCurrentTx(ctx, tx) {
		return no
	}
	return nil
}

func planV2Receipts(ctx context.Context, db *sql.DB, t planV2Trace) []map[string]any {
	if !t.LearningAllowed && !t.ReuseAllowed {
		return nil
	}
	rows, e := db.QueryContext(ctx, `SELECT a.decision_id,a.purpose,a.epoch,a.expires_at
	  FROM control_plan_learning_live l JOIN control_knowledge_decisions d ON d.receipt_id=l.receipt_id AND d.choice='grant'
	  JOIN control_knowledge_decision_acks a ON a.decision_id=d.decision_id
	  WHERE l.task_id=? AND l.device_id=? AND l.tenant_id=? AND l.learning_epoch=? ORDER BY a.purpose LIMIT 2`,
		t.TaskID, t.DeviceID, t.TenantID, t.LearningEpoch)
	if e != nil {
		return nil
	}
	defer rows.Close()
	var out []map[string]any
	for rows.Next() {
		var id, purpose string
		var epoch, expiry int64
		if rows.Scan(&id, &purpose, &epoch, &expiry) != nil {
			return nil
		}
		out = append(out, map[string]any{"decision_id": id, "purpose": purpose, "accepted": true, "epoch": epoch, "expires_at": expiry})
	}
	if rows.Err() != nil {
		return nil
	}
	return out
}
