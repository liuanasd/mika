package main

import (
	"context"
	"crypto/ecdsa"
	"crypto/hmac"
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
	"time"
)

const stopLeaseSeconds = 30

// No caller-chosen owner, task revision, stop epoch, disposition, key
// material or receipt status. Duplicate keys and mixed forms fail closed.
func parseStopEvidence(w http.ResponseWriter, r *http.Request) (map[string]string, bool) {
	kind, _, _ := strings.Cut(r.Header.Get("Content-Type"), ";")
	if kind != "application/json" || len(r.Header.Values("Content-Type")) != 1 ||
		len(r.Header.Values("Content-Encoding")) != 0 || r.ContentLength > 2048 {
		return nil, false
	}
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 2048))
	if token, err := dec.Token(); err != nil || token != json.Delim('{') {
		return nil, false
	}
	m := make(map[string]string, 4)
	for dec.More() {
		key, e := dec.Token()
		k, ok := key.(string)
		if e != nil || !ok || len(m) >= 4 {
			return nil, false
		}
		if _, exists := m[k]; exists {
			return nil, false
		}
		value, e := dec.Token()
		v, ok := value.(string)
		if e != nil || !ok || v == "" {
			return nil, false
		}
		m[k] = v
	}
	if token, err := dec.Token(); err != nil || token != json.Delim('}') {
		return nil, false
	}
	if _, err := dec.Token(); err != io.EOF || !workflowIDPattern.MatchString(m["task_id"]) {
		return nil, false
	}
	switch m["op"] {
	case "stop_challenge":
		return m, len(m) == 2
	case "stop_fence":
		return m, len(m) == 4 && validDigest(m["nonce"]) && len(m["signature"]) >= 10 && len(m["signature"]) <= 96
	case "":
		return m, len(m) == 2 && m["status"] == stateCancelled
	}
	return nil, false
}

// A challenge can be requested only AFTER the original authenticated
// cancellation committed. No credential, prompt, raw proof or lease secret
// is logged, returned by task status, or retained as training material.
func (c *controlPlane) stopEvidence(w http.ResponseWriter, r *http.Request, id controlIdentity) {
	w.Header().Set("Cache-Control", "no-store")
	in, ok := parseStopEvidence(w, r)
	if !ok {
		controlError(w, http.StatusBadRequest, "INVALID_STOP_EVIDENCE")
		return
	}
	if in["status"] == stateCancelled {
		// Even an incidental negotiation header cannot turn an ordinary STOP
		// into a possession challenge. Its scope is still RELAY_TASK_ONLY.
		c.cancelLegacyTask(w, r, id, in["task_id"], 0, "")
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 2*time.Second)
	defer cancel()
	tx, err := c.store.db.BeginTx(ctx, nil)
	if err != nil {
		controlStorageError(w)
		return
	}
	defer tx.Rollback()
	out, err := c.stopEvidenceTx(ctx, tx, r, id, in)
	if err != nil {
		controlError(w, http.StatusForbidden, "STOP_EVIDENCE_UNAVAILABLE")
		return
	}
	if tx.Commit() != nil {
		controlStorageError(w)
		return
	}
	writeJSON(w, http.StatusOK, out)
}

type stopEvidenceLease struct {
	epoch, stop, issued, expires, startMS int64
	scope, salt                           string
}

// This is a single-use lease to report one fact, NOT a device execution
// lease, dispatch authorization, v2 COMMAND_ACK or claim of OS quiescence.
// Deadlines use both wall and process-monotonic time; restart rotates the
// private MAC key as well as service_id. There is no extension or renewal.
func (c *controlPlane) stopLeaseTx(ctx context.Context, tx *sql.Tx, taskID, scope string, terminal, epoch, expiry int64, issue bool) (stopEvidenceLease, error) {
	var l stopEvidenceLease
	err := tx.QueryRowContext(ctx, `SELECT lease_epoch,stop_epoch,scope_digest,salt,issued_at,expires_at,issued_ms
        FROM control_v1_stop_leases WHERE task_id=?`, taskID).
		Scan(&l.epoch, &l.stop, &l.scope, &l.salt, &l.issued, &l.expires, &l.startMS)
	now := c.now().Unix()
	if errors.Is(err, sql.ErrNoRows) && issue {
		if terminal <= 0 || now < terminal || now-terminal >= stopLeaseSeconds || now+stopLeaseSeconds > expiry {
			return l, errStopUnavailable
		}
		l = stopEvidenceLease{stop: epoch, scope: scope, salt: digest(secret()), issued: now, expires: now + stopLeaseSeconds, startMS: time.Since(c.stopOrigin).Milliseconds()}
		err = tx.QueryRowContext(ctx, `INSERT INTO control_v1_stop_leases
            (task_id,stop_epoch,scope_digest,salt,issued_at,expires_at,issued_ms) VALUES(?,?,?,?,?,?,?) RETURNING lease_epoch`,
			taskID, l.stop, l.scope, l.salt, l.issued, l.expires, l.startMS).Scan(&l.epoch)
	}
	elapsed := time.Since(c.stopOrigin).Milliseconds() - l.startMS
	if err != nil || l.epoch < 1 || l.scope != scope || l.stop != epoch || l.issued < terminal || l.issued-terminal >= stopLeaseSeconds ||
		l.expires-l.issued != stopLeaseSeconds ||
		!validDigest(l.salt) || l.expires > expiry || now < l.issued || now >= l.expires || elapsed < 0 || elapsed >= stopLeaseSeconds*1000 {
		return l, errStopUnavailable
	}
	return l, nil
}

func (c *controlPlane) stopEvidenceTx(ctx context.Context, tx *sql.Tx, r *http.Request, id controlIdentity, in map[string]string) (map[string]any, error) {
	deny := errStopUnavailable
	now := c.now().Unix()
	p, err := c.stopPrincipalTx(ctx, tx, r, id, now, false)
	if err != nil {
		return nil, deny
	}
	task, err := scanTask(tx.QueryRowContext(ctx, "SELECT "+taskFields+` FROM control_tasks
        WHERE id=? AND device_id=? AND tenant_id=? AND status='CANCELLED' AND terminal_source='authenticated_device_state'
        AND terminal_at IS NOT NULL AND rowid=(SELECT MAX(rowid) FROM control_tasks WHERE device_id=?)`,
		in["task_id"], id.id, id.tenant, id.id))
	if err != nil {
		return nil, deny
	}
	epoch, err := claimReceiptTx(ctx, tx, r, id, task.ID, false)
	if err != nil || epoch < 2 {
		return nil, deny
	}
	wf, err := loadTaskContract(ctx, tx, c.store, task)
	if err != nil {
		return nil, deny
	}
	binding, claimed, err := c.stopBindingTx(ctx, tx, id, p, task, wf)
	if err != nil {
		return nil, deny
	}
	var terminal int64
	if tx.QueryRowContext(ctx, `SELECT t.terminal_at FROM control_v1_stop_bindings b JOIN control_tasks t ON t.id=b.task_id
        WHERE b.task_id=? AND b.key_id=? AND b.service_id=? AND b.binding_digest=? AND b.claimed_at=?`,
		task.ID, p.keyID, p.service, binding, claimed).Scan(&terminal) != nil || terminal < claimed || terminal > now {
		return nil, deny
	}
	scope := c.stopMAC("scope", binding, task.ID, claimed, terminal, stateCancelled, epoch)
	if !validDigest(scope) {
		return nil, deny
	}
	issue := in["op"] == "stop_challenge"
	l, err := c.stopLeaseTx(ctx, tx, task.ID, scope, terminal, epoch, p.expires, issue)
	if err != nil {
		return nil, deny
	}
	nonce := c.stopMAC("nonce", scope, l.epoch, l.startMS, l.issued, l.expires, l.salt)
	if !validDigest(nonce) {
		return nil, deny
	}
	var old string
	err = tx.QueryRowContext(ctx, `SELECT proof_digest FROM control_v1_stop_proofs WHERE task_id=? AND
        lease_epoch=? AND stop_epoch=? AND scope_digest=?`, task.ID, l.epoch, l.stop, l.scope).Scan(&old)
	fresh := errors.Is(err, sql.ErrNoRows)
	if !fresh && err != nil {
		return nil, deny
	}
	if issue {
		if !fresh {
			return nil, deny
		}
		return map[string]any{"task_id": task.ID, "boot_id": p.boot, "session_id": p.session, "key_id": p.keyID,
			"scope_digest": l.scope, "service_id": p.service, "lease_epoch": l.epoch, "stop_epoch": l.stop,
			"nonce": nonce, "expires_at": l.expires}, nil
	}
	if !hmac.Equal([]byte(nonce), []byte(in["nonce"])) {
		return nil, deny
	}
	sig, err := base64.RawURLEncoding.Strict().DecodeString(in["signature"])
	if err != nil || len(sig) > 72 || base64.RawURLEncoding.EncodeToString(sig) != in["signature"] {
		return nil, deny
	}
	msg := strings.Join([]string{"mika/stop/fence/v1", task.ID, p.boot, p.session, p.keyID, l.scope, p.service,
		strconv.FormatInt(l.epoch, 10), strconv.FormatInt(l.stop, 10), nonce, strconv.FormatInt(l.expires, 10),
		"NO_NEW_ADMISSION", "UNKNOWN"}, "\n")
	hash := sha256.Sum256([]byte(msg))
	if !ecdsa.VerifyASN1(p.public, hash[:], sig) {
		return nil, deny
	}
	proof := digest("mika/stop/proof/v1\x00" + msg + "\x00" + in["signature"])
	now = c.now().Unix()
	elapsed := time.Since(c.stopOrigin).Milliseconds() - l.startMS
	if now < l.issued || now >= l.expires || elapsed < 0 || elapsed >= stopLeaseSeconds*1000 {
		return nil, deny
	}
	if fresh {
		result, err := tx.ExecContext(ctx, `INSERT INTO control_v1_stop_proofs
            (task_id,lease_epoch,stop_epoch,scope_digest,proof_digest,device_fence,in_flight_outcome,verified_at)
            VALUES(?,?,?,?,?,'NO_NEW_ADMISSION','UNKNOWN',?)`, task.ID, l.epoch, l.stop, l.scope, proof, now)
		if err != nil {
			return nil, deny
		}
		if count, err := result.RowsAffected(); err != nil || count != 1 {
			return nil, deny
		}
	} else if !hmac.Equal([]byte(old), []byte(proof)) {
		return nil, deny
	}
	// Exact same signed retry only, within the original deadline. This
	// projection does not change the prior cancellation or its provenance.
	return map[string]any{"task_id": task.ID, "status": stateCancelled, "scope": "DEVICE_ADMISSION_ONLY",
		"device_fence": "NO_NEW_ADMISSION", "in_flight_outcome": "UNKNOWN", "lease_epoch": l.epoch,
		"stop_epoch": l.stop, "scope_digest": l.scope}, nil
}

// v4.4 C05-2: independent terminal-evidence verification. A model "done" is only
// VERIFIED when every non-cancelled subgoal meets its required count from objective
// evidence; opening the target app alone is never completion. Generic across apps.
type GoalSubItem struct {
	ID            string `json:"id"`
	RequiredCount int    `json:"required_count"`
	VerifiedCount int    `json:"verified_count"`
	Cancelled     bool   `json:"cancelled"`
}

func verifyTerminalEvidence(items []GoalSubItem) (string, []string) {
	var missing []string
	var verifiedAny bool
	for _, it := range items {
		if it.Cancelled {
			continue
		}
		req := it.RequiredCount
		if req < 1 {
			req = 1
		}
		if it.VerifiedCount >= req {
			verifiedAny = true
		} else {
			missing = append(missing, it.ID)
		}
	}
	if len(missing) == 0 {
		return stateVerified, nil
	}
	if verifiedAny {
		return statePartial, missing
	}
	return stateFalse, missing
}

// A bare M03 snapshot can describe progress but is not a device receipt.
// Keep untracked single reads on their existing independent proof path.
func terminalEvidenceVerdict(ctx context.Context, q rowQuerier, taskID string) (string, error) {
	var tree string
	var planV2 bool
	err := q.QueryRowContext(ctx, `SELECT u.goal_tree_json,
 EXISTS(SELECT 1 FROM control_plan_v2 p WHERE p.task_id=u.user_task_id)
 FROM control_user_tasks u WHERE u.user_task_id=?`, taskID).Scan(&tree, &planV2)
	if errors.Is(err, sql.ErrNoRows) {
		return stateVerified, nil
	}
	if err != nil {
		return "", err
	}
	// Struct unmarshalling alone accepts duplicate fields, case aliases and
	// null scalars. None can silently retract a goal or change its count.
	d := json.NewDecoder(strings.NewReader(tree))
	var raw []json.RawMessage
	err = readRunObject(d, func(key string) error {
		if key == "subgoals" {
			if d.Decode(&raw) != nil || raw == nil {
				return errInvalidRunJSON
			}
			return nil
		}
		if strings.EqualFold(strings.TrimSpace(key), "subgoals") {
			return errInvalidRunJSON
		}
		var metadata json.RawMessage
		return d.Decode(&metadata)
	})
	if _, trailing := d.Token(); err != nil || trailing != io.EOF {
		return "", errors.New("invalid terminal goal evidence")
	}
	if len(raw) == 0 {
		return stateVerified, nil
	}
	items := make([]GoalSubItem, len(raw))
	seen := make(map[string]bool, len(raw))
	for i, row := range raw {
		v := &items[i]
		if !trainerRead(row, map[string]any{"id": &v.ID, "required_count": &v.RequiredCount,
			"verified_count": &v.VerifiedCount, "cancelled": &v.Cancelled}) ||
			v.ID == "" || v.ID != strings.TrimSpace(v.ID) || v.RequiredCount < 0 || v.VerifiedCount < 0 || seen[v.ID] {
			return "", errors.New("invalid terminal subgoal counters")
		}
		seen[v.ID] = true
	}
	if planV2 {
		// No M03 counter or cancellation in this format binds a device,
		// revision, action and distinct object. Do not credit any of them
		// (even partially) to a V2 run. V2's signed directory receipts are
		// verified separately; they do not populate this legacy array.
		return stateFailed, nil
	}
	// Detached progress projection only, never an authorization for V2.
	verdict, _ := verifyTerminalEvidence(items)
	return verdict, nil
}

// A count of external effects needs evidence distinct from the single
// readback used by confirmPlanV2. This narrow recognizer can only veto a
// success claim. It never grants a write, chooses an app or plans a step.
const terminalPositiveCount = `(?:[0０]*[1-9１-９][0-9０-９]*|[一二两三四五六七八九十百千万][零一二两三四五六七八九十百千万]*)`

var (
	terminalQuotedText   = regexp.MustCompile(`(?s)“[^”]*”|‘[^’]*’|「[^」]*」|『[^』]*』|"[^"]*"|(?:^|[\s:：])'[^']*'|` + "`[^`]*`")
	terminalClause       = regexp.MustCompile(`[,，。;；!！\n]|然后|接着|\bthen\b`)
	terminalCountedWrite = regexp.MustCompile(
		`(?:发送|转发|群发|补发|发出|投递|提交|递交|回复|答复|发布|上传|创建|新建|删除)\s*(?:至少|一共|共|总计|合计|连续)?\s*` +
			terminalPositiveCount + `\s*(?:条|份|次|封|个|篇|张|件|则|家|人|位|$)` +
			`|发\s*` + terminalPositiveCount + `\s*(?:条|封|份)` +
			`|` + terminalPositiveCount + `\s*(?:条消息|条留言|条评论|封邮件|个人|人)(?:逐一|逐个|分别|依次)(?:回复|答复|发送)` +
			`|\b(?:send|forward|submit|post|upload|create|delete|apply to|reply to) (?:at least )?` +
			`(?:0*[1-9][0-9]*|one|two|three|four|five|six|seven|eight|nine|ten) ` +
			`(?:messages?|texts?|e-?mails?|resumes?|applications?|posts?|jobs?|files?|folders?|photos?|times?)\b`)
	// Limit matches to direct imperatives and common request/location
	// prefixes. A number in a report, query or prohibition is not a target.
	terminalDirectLead      = regexp.MustCompile(`^$|^(?:请|麻烦|帮|我要|我想|给|把|对|向|在|用|通过|到|打开|去|先|再|并|还要|改成|改为|换成|逐一|依次|分别|直接|继续|现在|至少|另外|只|这)|^(?:please|in|on|using|via|also|now|instead|i want you to)\b`)
	terminalNotRequest      = regexp.MustCompile(`不|没|勿|别|禁止|避免|撤销|取消|停止|暂停|无需|无须|已|曾|查|看|读|搜|问|核实|核对|检查|确认|统计|显示|展示|解释|翻译|检索|输入|示例|引用|如果|假设|如何|怎么|是否|能否|告诉|教我|\b(?:not|never|without|avoid|cancel|stop|check|read|show|search|find|count|if|whether|how|why|did|already|explain|translate)\b|n['’]t`)
	terminalQuestion        = regexp.MustCompile(`[?？]|吗|呢|是什么意思|的方法|的记录|的状态|的教程|的含义`)
	terminalAfterRead       = regexp.MustCompile(`^(?:先|请先|改成只|改为只)?(?:看|读|查看|查询|读取|检查)[^不没勿别禁,，。;；?？]{0,48}(?:再|并|并且)$`)
	terminalReadReplacement = regexp.MustCompile(
		`^(?:(?:请)?(?:(?:取消|撤销)之前(?:全部|所有)(?:要求|任务)[,， ]*|(?:现在)?(?:改成|改为|换成))只(?:读|查|看)|(?:instead |change to )only (?:read|check|view)\b)[^,，;；。?？!！\n]*[。.!！]?$`)
)

func explicitCountedWrite(instruction string) bool {
	// Strip quoted spans before splitting, including punctuation inside
	// quoted examples. Never interpret model text or a widget as a goal.
	for _, part := range terminalClause.Split(terminalQuotedText.ReplaceAllString(strings.ToLower(instruction), " "), -1) {
		clause := normalizeAlias(part)
		m := terminalCountedWrite.FindStringIndex(clause)
		if m == nil || terminalQuestion.MatchString(clause) {
			continue
		}
		lead := strings.TrimSpace(clause[:m[0]])
		if terminalAfterRead.MatchString(lead) || (terminalDirectLead.MatchString(lead) && !terminalNotRequest.MatchString(lead)) {
			return true
		}
	}
	return false
}

// An explicit delivery requires independent outcome evidence even without a
// number. Only match a direct request ending in a concrete verb + object;
// opening an outbox, reading delivery history or drafting is not delivery.
// This is a completion veto only. It cannot select an app or permit an action.
var (
	terminalDelivery = regexp.MustCompile(`(?:发送|转发|发|发出|回复|答复) ?(?:这条|这封)?(?:消息|短信|邮件|留言)` +
		`|(?:投递|投|发送|发|递交|提交) ?(?:我的|这份)?简历|(?:递交|提交) ?(?:我的|这份|这张)?(?:申请表|申请|表单)|打个?招呼` +
		`|\b(?:send|forward) (?:a |an |the |my |this )?(?:message|e-?mail|resume|résumé)` +
		`|\bsubmit (?:a |an |the |my |this )?(?:application|form|resume|résumé)`)
	terminalDeliveryLead = regexp.MustCompile(`^(?:(?:请你?|麻烦你?|帮我|替我|改为|改成|换成|直接|继续|现在|再) ?)*` +
		`(?:(?:打开|进入|在|用|去|通过) ?[\p{L}\p{N}._-]{1,32} ?)?(?:(?:并且|并|再|帮我|直接) ?)*(?:(?:给|向) ?[\p{L}\p{N}._-]{1,24} ?)?$` +
		`|^(?:please )?(?:(?:open|in|on|via|using) [a-z0-9._-]{1,32}(?: and)? )?(?:please )?$`)
)

func explicitDelivery(instruction string) bool {
	for _, part := range terminalClause.Split(terminalQuotedText.ReplaceAllString(strings.ToLower(instruction), " "), -1) {
		clause := strings.TrimSuffix(normalizeAlias(part), ".")
		m := terminalDelivery.FindStringIndex(clause)
		if m == nil || m[1] != len(clause) {
			continue
		}
		lead := clause[:m[0]]
		if terminalAfterRead.MatchString(strings.TrimSpace(lead)) ||
			(terminalDeliveryLead.MatchString(lead) && !terminalNotRequest.MatchString(lead) && !terminalQuestion.MatchString(lead)) {
			return true
		}
	}
	return false
}

// At receipt time the original goal is bound to the request scope. Durable
// tasks additionally carry the authenticated, decrypted checkpoint tree,
// including revisions from earlier sessions. An unrelated addendum must not
// erase an outcome requirement. A switch to a purely read-only goal can.
func (run *planV2Run) needsOutcomeProof(in *planV2Input) bool {
	requires := func(goal string) bool { return explicitCountedWrite(goal) || explicitDelivery(goal) }
	if run.Session == nil {
		return requires(in.Goal)
	}
	tree := &run.Session.Tree
	needed := requires(tree.Original)
	for _, revision := range tree.Revisions {
		if requires(revision.Instruction) {
			needed = true
		} else if terminalReadReplacement.MatchString(normalizeAlias(revision.Instruction)) &&
			!terminalCountedWrite.MatchString(normalizeAlias(revision.Instruction)) &&
			!containsAny(revision.Instruction, "不变", "照旧", "保留", "继续", "其余", "其他") {
			needed = false
		}
	}
	return needed
}
