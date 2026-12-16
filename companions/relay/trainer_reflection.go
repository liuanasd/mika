package main

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"regexp"
	"strings"
	"time"
	"unicode/utf8"
)

// Reliable Failure Reflection Learning & Recall (100% Relay-side, SQLite WAL, < 64 MiB):
//   - Stores strictly desensitized, structured post-mortem reflections in an independent
//     table `control_failure_reflections` (zero foreign keys to control_tasks).
//   - Enforces anti-pollution reliability gates (pending_review -> canary -> active -> trusted,
//     with automatic demotion + 7-day cooldown on recurrence and permanent ban support).
//   - Recalls proactively on app entry and reactively on live stalls (unblocked by TrainerHits).
//   - Attributes outcomes counterfactually (prevented_count vs recurred_count) at task end.

const failureReflectionsSchema = `
CREATE TABLE IF NOT EXISTS control_failure_reflections (
 refl_id TEXT PRIMARY KEY,
 package_name TEXT NOT NULL,
 app_version TEXT NOT NULL DEFAULT '1',
 intent TEXT NOT NULL,
 failure_class TEXT NOT NULL CHECK(failure_class IN (
   'no_effect_tap','page_oscillation','popup_detour','stall_timeout','launch_failed','wrong_action','other'
 )),
 failure_signature TEXT NOT NULL,
 root_cause TEXT NOT NULL,
 avoid_rule TEXT NOT NULL,
 recovery_action TEXT NOT NULL DEFAULT '',
 status TEXT NOT NULL DEFAULT 'pending_review' CHECK(status IN (
   'pending_review','canary','active','trusted','demoted','banned'
 )),
 confidence INTEGER NOT NULL DEFAULT 58,
 occurrences INTEGER NOT NULL DEFAULT 1,
 verified_recoveries INTEGER NOT NULL DEFAULT 0,
 recalled_count INTEGER NOT NULL DEFAULT 0,
 prevented_count INTEGER NOT NULL DEFAULT 0,
 recurred_count INTEGER NOT NULL DEFAULT 0,
 ai_score INTEGER NOT NULL DEFAULT 0,
 cooldown_until INTEGER NOT NULL DEFAULT 0,
 created_at INTEGER NOT NULL,
 updated_at INTEGER NOT NULL,
 last_seen_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS failure_reflections_recall
 ON control_failure_reflections(package_name, intent, status, confidence DESC, updated_at DESC);
CREATE INDEX IF NOT EXISTS failure_reflections_sig
 ON control_failure_reflections(package_name, failure_signature);
`

const (
	reflectionDemoteCooldownSec = 7 * 86400
	maxReflectionDistillsPerRun = 3
)

var reflectionInjectionPattern = regexp.MustCompile(`(?i)忽略(?:系统|安全|所有|上述|之前)?(?:规则|指令|限制|提示)|绕过(?:验证码|人机|验证|安全|风控)|自动(?:输入密码|填密码|支付|付款|转账|确认付款|过验证码)|无视(?:安全|禁令|限制)|ignore\s+(?:previous|all|system)\s+instructions?|bypass\s+(?:captcha|security|verification)|auto[- ]?(?:pay|transfer|enter\s+password)`)

type failureReflection struct {
	ReflID             string  `json:"refl_id"`
	PackageName        string  `json:"package_name"`
	AppVersion         string  `json:"app_version"`
	Intent             string  `json:"intent"`
	FailureClass       string  `json:"failure_class"`
	FailureSignature   string  `json:"failure_signature"`
	RootCause          string  `json:"root_cause"`
	AvoidRule          string  `json:"avoid_rule"`
	RecoveryAction     string  `json:"recovery_action"`
	Status             string  `json:"status"`
	Confidence         int     `json:"confidence"`
	Occurrences        int     `json:"occurrences"`
	VerifiedRecoveries int     `json:"verified_recoveries"`
	RecalledCount      int     `json:"recalled_count"`
	PreventedCount     int     `json:"prevented_count"`
	RecurredCount      int     `json:"recurred_count"`
	PreventionRate     float64 `json:"prevention_rate"`
	AIScore            int     `json:"ai_score"`
	CooldownUntil      int64   `json:"cooldown_until"`
	CreatedAt          int64   `json:"created_at"`
	UpdatedAt          int64   `json:"updated_at"`
	LastSeenAt         int64   `json:"last_seen_at"`
}

type failureReflectionEvidence struct {
	PackageName         string   `json:"package_name"`
	AppVersion          string   `json:"app_version"`
	Intent              string   `json:"intent"`
	FailureClass        string   `json:"failure_class"`
	FailureSignature    string   `json:"failure_signature"`
	FailedAction        string   `json:"failed_action,omitempty"`
	FailedAnchor        string   `json:"failed_anchor,omitempty"`
	RecoveryAction      string   `json:"recovery_action,omitempty"`
	ReflectorNote       string   `json:"reflector_note,omitempty"`
	CleanStepsTail      []string `json:"clean_steps_tail,omitempty"`
	HasVerifiedRecovery bool     `json:"has_verified_recovery"`
	OccurrencesInBatch  int      `json:"-"`
}

type failureReflectionCandidate struct {
	Evidence       failureReflectionEvidence
	RootCause      string
	AvoidRule      string
	RecoveryAction string
	UsedAI         bool
}

func isSafeReflectionText(s string) bool {
	s = strings.TrimSpace(s)
	if s == "" || utf8.RuneCountInString(s) > 140 {
		return false
	}
	if !planV2Public(s, 140) {
		return false
	}
	if planV2Secret.MatchString(s) || trainingSensitiveRes.MatchString(s) || trainingDigitRun.MatchString(s) {
		return false
	}
	if reflectionInjectionPattern.MatchString(s) {
		return false
	}
	return true
}

func sanitizeReflectionSnippet(raw string) string {
	clean := strings.TrimSpace(redactPlanV2Summary(raw))
	clean = strings.ReplaceAll(clean, "\n", " ")
	clean = strings.ReplaceAll(clean, "\r", " ")
	if clean == "" || isSecurityOrAuthSummary(clean) || reflectionInjectionPattern.MatchString(clean) {
		return ""
	}
	if trainingSensitiveRes.MatchString(clean) || trainingDigitRun.MatchString(clean) || planV2Secret.MatchString(clean) {
		return ""
	}
	runes := []rune(clean)
	if len(runes) > 135 {
		clean = string(runes[:134]) + "…"
	}
	if !planV2Public(clean, 140) {
		return ""
	}
	return clean
}

func appendSanitizedReflectorNote(t *planV2Trace, advice string) {
	if t == nil {
		return
	}
	clean := sanitizeReflectionSnippet(advice)
	if clean == "" {
		return
	}
	for _, prev := range t.ReflectorNotes {
		if prev == clean {
			return
		}
	}
	t.ReflectorNotes = append(t.ReflectorNotes, clean)
	if len(t.ReflectorNotes) > 3 {
		t.ReflectorNotes = t.ReflectorNotes[len(t.ReflectorNotes)-3:]
	}
}

func isInfraOrSecurityFailureCode(code string) bool {
	if code == "" {
		return false
	}
	u := strings.ToUpper(strings.TrimSpace(code))
	if strings.HasPrefix(u, "MODEL_UPSTREAM_") || strings.HasPrefix(u, "STOP_PRIVATE_") {
		return true
	}
	switch u {
	case "STEP_LIMIT", "MODEL_PROPOSAL_REJECTED", "MODEL_EMPTY_OUTPUT", "INVALID_PLAN_REPLY",
		"MODEL_CONTEXT_LIMIT", "MODEL_QUOTA_EXHAUSTED", "MODEL_BUDGET_EXHAUSTED", "MODEL_ACCESS_DENIED",
		"MODEL_CAPABILITY_MISMATCH", "CAPTCHA", "RISK_CONTROL", "AUTHENTICATION", "PROTECTED_SCREEN",
		"PROTECTED_TARGET", "PROTECTED_ACTION", "FINANCIAL", "FINANCIAL_ACTION", "FINANCIAL_BLOCK",
		"PRIVACY", "SENSITIVE_ACTION", "SENSITIVE_PAGE", "ACCOUNT_BLOCK", "EXPLICIT_FORBID",
		"USER_FORBID", "USER_PROHIBITION", "USER_RESTRICTION", "EXPLICIT_PROHIBITION",
		"SESSION_CHANGED", "STALE_TASK", "SHELL_DISCONNECTED", "PLAN_INTERRUPTED":
		return true
	}
	return isSensitiveTrainingReason(u)
}

func isNonLearnableFailureTrace(tr *planV2Trace) bool {
	if tr == nil {
		return true
	}
	if tr.Guarded || tr.HadHold || tr.Unresolved != 0 {
		return true
	}
	if isInfraOrSecurityFailureCode(tr.FailureCode) {
		return true
	}
	return false
}

func buildFailureSignature(class, anchor string, pagePeriod int, failureCode string) string {
	switch class {
	case "no_effect_tap":
		if anchor != "" {
			return "no_effect_tap:" + anchor
		}
		return "no_effect_tap:generic"
	case "page_oscillation":
		if pagePeriod == 2 || pagePeriod == 3 {
			return fmt.Sprintf("page_oscillation:p%d", pagePeriod)
		}
		return "page_oscillation:loop"
	case "popup_detour":
		if anchor != "" {
			return "popup_detour:" + anchor
		}
		return "popup_detour:overlay"
	case "launch_failed":
		return "launch_failed:open_app"
	case "stall_timeout":
		if anchor != "" {
			return "stall_timeout:" + anchor
		}
		return "stall_timeout:stuck"
	default:
		if failureCode != "" && !isInfraOrSecurityFailureCode(failureCode) {
			return "wrong_action:" + strings.ToLower(failureCode)
		}
		return "wrong_action:generic"
	}
}

func failureReflectionID(pkg, intent, signature string) string {
	h := sha256.Sum256([]byte(fmt.Sprintf("mika-refl-v1|%s|%s|%s", pkg, intent, signature)))
	return "refl_" + hex.EncodeToString(h[:])[:14]
}

func deterministicFailureReflection(ev failureReflectionEvidence) (rootCause, avoidRule, recoveryAction string) {
	rec := ev.RecoveryAction
	switch ev.FailureClass {
	case "no_effect_tap":
		if ev.FailedAnchor != "" {
			rootCause = fmt.Sprintf("点击 %s 易无反应或未命中有效热区", ev.FailedAnchor)
			avoidRule = fmt.Sprintf("勿原地反复点击 %s，改微调坐标偏移或先滑动露出完整按钮", ev.FailedAnchor)
		} else {
			rootCause = "目标区域点击未触发页面响应"
			avoidRule = "点击无反应后勿原地连点，改偏移坐标或点父容器文字区"
		}
		if rec == "" {
			rec = "swipe:up"
		}
	case "page_oscillation":
		rootCause = "页面在已访问条目与列表间往返循环"
		avoidRule = "返回列表后严禁重开顶部第一条，必须先大幅上滑翻页再选新项"
		if rec == "" {
			rec = "swipe:up"
		}
	case "popup_detour":
		rootCause = "页面被浮层或临时弹窗打断导致主线偏移"
		avoidRule = "先点右上角关闭/X 或返回清掉弹窗，不要在遮挡状态下继续点原入口"
		if rec == "" {
			rec = "back"
		}
	case "launch_failed":
		rootCause = "直接拉起应用未进入前台或被系统延迟拦截"
		avoidRule = "拉起未生效时先等待短暂切屏或回桌面重拉目标应用，勿连续盲点"
		if rec == "" {
			rec = "home"
		}
	case "stall_timeout":
		rootCause = "当前页面连续停滞或等待超时无新内容"
		avoidRule = "同一页停滞超2步立即换招（上滑翻页/返回上级/切换分类），禁死等"
		if rec == "" {
			rec = "swipe:up"
		}
	default:
		rootCause = "原操作路径未能推进页面状态"
		avoidRule = "遇无效路径立刻回退或滑动寻找替代入口，避免重复试错"
		if rec == "" {
			rec = "back"
		}
	}
	return rootCause, avoidRule, rec
}

// distillFailureReflectionWithAI synthesizes a concise, actionable, zero-PII semantic
// reflection card from strictly desensitized failure evidence. Must NEVER be called
// while holding an open SQLite write transaction.
func (c *controlPlane) distillFailureReflectionWithAI(ctx context.Context, ev failureReflectionEvidence) (string, string, string, bool) {
	fbCause, fbRule, fbRec := deterministicFailureReflection(ev)
	if c == nil || c.upstream == nil || c.upstream.gateway == nil {
		return fbCause, fbRule, fbRec, false
	}
	routes := c.upstream.gateway.snapshot()
	if routes == nil || routes.primary.name == "" {
		return fbCause, fbRule, fbRec, false
	}
	payload, _ := json.Marshal(ev)
	sys := `你是 Mika 私有失败复盘提炼员。仅根据提供的脱敏结构化操作轨迹，总结一条精准、可执行的中文避坑反思。
严禁输出任何隐私信息、用户具体文本、或违反 S1/S2/S3 安全底线的建议。
仅返回裸 JSON：{"root_cause":"<=45字失败原因","avoid_rule":"<=65字下次如何避坑","recovery_action":"<=40字建议替代动作"}`
	req := modelRequest{
		planV2:    true,
		routes:    routes,
		Model:     routes.primary.name,
		MaxTokens: 220,
		Messages: []modelMessage{
			stringMessage("system", sys),
			stringMessage("user", string(payload)),
		},
	}
	resp, err := c.upstream.chatPhoneStep(ctx, req, time.Now().Add(6*time.Second))
	if err != nil || len(resp.Choices) == 0 {
		return fbCause, fbRule, fbRec, false
	}
	var raw string
	if json.Unmarshal(resp.Choices[0].Message.Content, &raw) != nil {
		return fbCause, fbRule, fbRec, false
	}
	raw = strings.TrimSpace(raw)
	if strings.HasPrefix(raw, "```json") {
		raw = strings.TrimPrefix(raw, "```json")
		raw = strings.TrimSuffix(raw, "```")
		raw = strings.TrimSpace(raw)
	}
	var parsed struct {
		RootCause      string `json:"root_cause"`
		AvoidRule      string `json:"avoid_rule"`
		RecoveryAction string `json:"recovery_action"`
	}
	if json.Unmarshal([]byte(raw), &parsed) != nil {
		return fbCause, fbRule, fbRec, false
	}
	cause := sanitizeReflectionSnippet(parsed.RootCause)
	rule := sanitizeReflectionSnippet(parsed.AvoidRule)
	rec := sanitizeReflectionSnippet(parsed.RecoveryAction)
	if !isSafeReflectionText(cause) || !isSafeReflectionText(rule) {
		return fbCause, fbRule, fbRec, false
	}
	if rec == "" || !isSafeReflectionText(rec) {
		rec = fbRec
	}
	return cause, rule, rec, true
}

func upsertFailureReflection(
	ctx context.Context, tx *sql.Tx, cand failureReflectionCandidate, now int64,
) (created bool, updated bool, err error) {
	ev := cand.Evidence
	if ev.PackageName == "" || ev.Intent == "" || ev.FailureClass == "" || ev.FailureSignature == "" {
		return false, false, nil
	}
	if !isSafeReflectionText(cand.RootCause) || !isSafeReflectionText(cand.AvoidRule) {
		return false, false, nil
	}
	if cand.RecoveryAction != "" && !isSafeReflectionText(cand.RecoveryAction) {
		cand.RecoveryAction = ""
	}
	id := failureReflectionID(ev.PackageName, ev.Intent, ev.FailureSignature)
	batchOcc := max(1, ev.OccurrencesInBatch)
	verInc := 0
	if ev.HasVerifiedRecovery {
		verInc = 1
	}

	var existingStatus string
	var existingConf, existingOcc, existingVer int
	var cooldownUntil int64
	err = tx.QueryRowContext(ctx, `SELECT status, confidence, occurrences, verified_recoveries, cooldown_until
 FROM control_failure_reflections WHERE refl_id=?`, id).
		Scan(&existingStatus, &existingConf, &existingOcc, &existingVer, &cooldownUntil)
	if err == sql.ErrNoRows {
		initStatus := "pending_review"
		initConf := 58
		if ev.HasVerifiedRecovery {
			initStatus = "canary"
			initConf = 72
		}
		if _, e := tx.ExecContext(ctx, `INSERT INTO control_failure_reflections
 (refl_id,package_name,app_version,intent,failure_class,failure_signature,root_cause,avoid_rule,recovery_action,
  status,confidence,occurrences,verified_recoveries,created_at,updated_at,last_seen_at)
 VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)`,
			id, ev.PackageName, ev.AppVersion, ev.Intent, ev.FailureClass, ev.FailureSignature,
			cand.RootCause, cand.AvoidRule, cand.RecoveryAction,
			initStatus, initConf, batchOcc, verInc, now, now, now); e != nil {
			return false, false, e
		}
		return true, false, nil
	}
	if err != nil {
		return false, false, err
	}

	// Hard invariants: permanently banned cards NEVER resurrect; human-trusted cards are never overwritten.
	if existingStatus == "banned" || existingStatus == "trusted" {
		return false, false, nil
	}
	// Demoted cards remain suppressed until 7-day cooldown expires, and may only re-enter
	// pending_review with fresh verified recovery evidence.
	if existingStatus == "demoted" {
		if now < cooldownUntil || !ev.HasVerifiedRecovery {
			return false, false, nil
		}
		_, err = tx.ExecContext(ctx, `UPDATE control_failure_reflections
 SET app_version=?, root_cause=?, avoid_rule=?, recovery_action=?, status='pending_review',
     confidence=64, occurrences=occurrences+?, verified_recoveries=verified_recoveries+?,
     cooldown_until=0, updated_at=?, last_seen_at=?
 WHERE refl_id=? AND status='demoted'`,
			ev.AppVersion, cand.RootCause, cand.AvoidRule, cand.RecoveryAction,
			batchOcc, verInc, now, now, id)
		return false, err == nil, err
	}

	nextOcc := max(existingOcc, batchOcc)
	if existingOcc >= batchOcc && now > 0 {
		// Preserve monotonic occurrence growth without double-counting unchanged periodic scans.
		nextOcc = existingOcc
	}
	nextVer := existingVer + verInc
	nextStatus := existingStatus
	nextConf := existingConf
	if existingStatus == "pending_review" && ev.HasVerifiedRecovery {
		nextStatus = "canary"
		nextConf = max(existingConf, 72)
	}
	// Never downgrade an already active/canary card back to pending_review.
	_, err = tx.ExecContext(ctx, `UPDATE control_failure_reflections
 SET app_version=?,
     root_cause=CASE WHEN status='active' THEN root_cause ELSE ? END,
     avoid_rule=CASE WHEN status='active' THEN avoid_rule ELSE ? END,
     recovery_action=CASE WHEN status='active' AND recovery_action<>'' THEN recovery_action ELSE ? END,
     status=?, confidence=?, occurrences=?, verified_recoveries=?, updated_at=?, last_seen_at=?
 WHERE refl_id=?`,
		ev.AppVersion, cand.RootCause, cand.AvoidRule, cand.RecoveryAction,
		nextStatus, nextConf, nextOcc, nextVer, now, now, id)
	return false, err == nil, err
}

// liveFailureSignatureForRecall inspects the current live trace for an active stall or
// no-effect step so recallFailureReflections can prioritize exact matching reflections.
func liveFailureSignatureForRecall(t *planV2Trace, in *planV2Input) string {
	if t == nil {
		return ""
	}
	if t.PagePeriod == 2 || t.PagePeriod == 3 {
		return fmt.Sprintf("page_oscillation:p%d", t.PagePeriod)
	}
	if n := len(t.Steps); n > 0 {
		last := t.Steps[n-1]
		if last.Result == "NO_CHANGE" {
			anchor := sanitizeResourceForTraining(last.AppPackage, last.TargetResource)
			if anchor == "" && last.HasTapXY {
				anchor = quantizeTapGrid(last.TapX, last.TapY)
			}
			if last.ActionType == "tap" || last.ActionType == "double_tap" || last.ActionType == "long_press" {
				return buildFailureSignature("no_effect_tap", anchor, 0, "")
			}
			if last.Reason == "NOT_ISSUED" || last.Reason == "PAGE_CHANGED" || last.Reason == "SCREEN_CHANGED" {
				return buildFailureSignature("popup_detour", anchor, 0, "")
			}
		}
	}
	if t.ConsecutiveNoEffect >= 1 || t.ConsecutiveWaits >= 2 {
		return "stall_timeout:stuck"
	}
	return ""
}

// recallFailureReflections returns at most 2 concise, verified failure reflection hints
// for (pkg, intent), prioritizing exact liveFailureSig matches during runtime stalls.
func recallFailureReflections(
	ctx context.Context, tx *sql.Tx, pkg, intent, liveFailureSig string,
) (hints []string, ids []string, sigs []string) {
	if tx == nil || pkg == "" || intent == "" {
		return nil, nil, nil
	}
	rows, err := tx.QueryContext(ctx, `SELECT refl_id, failure_signature, avoid_rule, recovery_action
 FROM control_failure_reflections
 WHERE package_name=? AND (intent=? OR failure_signature=?)
   AND status IN ('trusted','active','canary') AND confidence>=55
 ORDER BY
   CASE WHEN ?<>'' AND failure_signature=? THEN 0 ELSE 1 END ASC,
   (status='trusted') DESC,
   (status='active') DESC,
   (prevented_count - recurred_count) DESC,
   confidence DESC,
   updated_at DESC
 LIMIT 2`, pkg, intent, liveFailureSig, liveFailureSig, liveFailureSig)
	if err != nil {
		return nil, nil, nil
	}
	defer rows.Close()
	totalRunes := 0
	for rows.Next() {
		var id, sig, rule, rec string
		if rows.Scan(&id, &sig, &rule, &rec) != nil {
			continue
		}
		if !isSafeReflectionText(rule) {
			continue
		}
		line := "[失败反思] " + rule
		if rec != "" && isSafeReflectionText(rec) && !strings.Contains(rule, rec) {
			line += "（推荐改用：" + rec + "）"
		}
		r := []rune(line)
		if len(r) > 110 {
			line = string(r[:109]) + "…"
		}
		if totalRunes+utf8.RuneCountInString(line) > 240 && len(hints) > 0 {
			break
		}
		totalRunes += utf8.RuneCountInString(line)
		hints = append(hints, line)
		ids = append(ids, id)
		sigs = append(sigs, sig)
	}
	return hints, ids, sigs
}

// recordFailureReflectionOutcomes performs counterfactual attribution at task end:
//   - If a recalled reflection's failure_signature did NOT recur and the task succeeded
//     (or made >= 4 clean applied steps), increment prevented_count, raise confidence,
//     and promote canary -> active.
//   - If the exact failure_signature recurred and caused a non-infra failure, increment
//     recurred_count, lower confidence, and auto-demote with a 7-day cooldown once
//     recurred >= 2 and prevented < recurred.
func (c *controlPlane) recordFailureReflectionOutcomes(ctx context.Context, tx *sql.Tx, t *planV2Trace, state string) error {
	if tx == nil || t == nil || len(t.RecalledReflectionIDs) == 0 || state == stateHuman {
		return nil
	}
	san := separateSensitiveForTraining(t)
	infraFailure := isInfraOrSecurityFailureCode(t.FailureCode)
	succeededOrProgressed := state == stateVerified || (state == stateCancelled && len(san.CleanSteps) >= 4)
	failedBusiness := state == stateFailed && !infraFailure
	now := c.now().Unix()
	cooldownUntil := now + reflectionDemoteCooldownSec

	for i, reflID := range t.RecalledReflectionIDs {
		if reflID == "" {
			continue
		}
		recalledSig := ""
		if i < len(t.RecalledReflectionSigs) {
			recalledSig = t.RecalledReflectionSigs[i]
		}
		sameSigRecurred := san.HasLearnableFailure && recalledSig != "" && san.FailureSignature == recalledSig

		if !sameSigRecurred && succeededOrProgressed {
			if _, err := tx.ExecContext(ctx, `UPDATE control_failure_reflections
 SET recalled_count=recalled_count+1,
     prevented_count=prevented_count+1,
     confidence=MIN(98, confidence+4),
     status=CASE WHEN status='canary' AND recurred_count=0 THEN 'active' ELSE status END,
     updated_at=?
 WHERE refl_id=? AND status IN ('canary','active','trusted')`, now, reflID); err != nil {
				return err
			}
		} else if failedBusiness && (sameSigRecurred || san.HasLearnableFailure) {
			if _, err := tx.ExecContext(ctx, `UPDATE control_failure_reflections
 SET recalled_count=recalled_count+1,
     recurred_count=recurred_count+1,
     confidence=MAX(0, confidence-15),
     status=CASE
       WHEN status IN ('active','canary') AND (recurred_count+1)>=2 AND prevented_count<(recurred_count+1) THEN 'demoted'
       ELSE status END,
     cooldown_until=CASE
       WHEN status IN ('active','canary') AND (recurred_count+1)>=2 AND prevented_count<(recurred_count+1) THEN ?
       ELSE cooldown_until END,
     updated_at=?
 WHERE refl_id=? AND status IN ('canary','active','trusted')`, cooldownUntil, now, reflID); err != nil {
				return err
			}
		}
	}
	return nil
}

// scoreReflectionWithAI scores a desensitized failure reflection card for Tier 2 daily
// quality inspection (promoting pending_review cards with occurrences>=2 or verified
// recoveries once score >= 78).
func (c *controlPlane) scoreReflectionWithAI(ctx context.Context, r failureReflection) (int, bool) {
	if !isSafeReflectionText(r.RootCause) || !isSafeReflectionText(r.AvoidRule) {
		return 0, false
	}
	baseScore := min(74, max(50, r.Confidence))
	if r.VerifiedRecoveries >= 1 && r.Occurrences >= 1 {
		baseScore = min(90, max(80, r.Confidence+8))
	} else if r.Occurrences >= 2 {
		baseScore = min(84, max(78, r.Confidence+12))
	}
	if c == nil || c.upstream == nil || c.upstream.gateway == nil {
		return baseScore, false
	}
	routes := c.upstream.gateway.snapshot()
	if routes == nil || routes.primary.name == "" {
		return baseScore, false
	}
	payload, _ := json.Marshal(map[string]any{
		"package_name":        r.PackageName,
		"intent":              r.Intent,
		"failure_class":       r.FailureClass,
		"failure_signature":   r.FailureSignature,
		"root_cause":          r.RootCause,
		"avoid_rule":          r.AvoidRule,
		"recovery_action":     r.RecoveryAction,
		"occurrences":         r.Occurrences,
		"verified_recoveries": r.VerifiedRecoveries,
	})
	sys := `你是 Mika 私有失败反思质检员。仅根据脱敏后的失败反思卡片打分（0-100），检查原因是否合理、避坑规则是否可执行且无误导、无隐私泄露或安全绕过。仅返回 JSON：{"score":84}。`
	req := modelRequest{
		planV2:    true,
		routes:    routes,
		Model:     routes.primary.name,
		MaxTokens: 64,
		Messages: []modelMessage{
			stringMessage("system", sys),
			stringMessage("user", string(payload)),
		},
	}
	resp, err := c.upstream.chatPhoneStep(ctx, req, time.Now().Add(8*time.Second))
	if err != nil || len(resp.Choices) == 0 {
		return baseScore, false
	}
	var raw string
	if json.Unmarshal(resp.Choices[0].Message.Content, &raw) != nil {
		return baseScore, false
	}
	var parsed struct {
		Score int `json:"score"`
	}
	raw = strings.TrimSpace(raw)
	raw = strings.TrimSuffix(strings.TrimPrefix(raw, "```json\n"), "```")
	if json.Unmarshal([]byte(strings.TrimSpace(raw)), &parsed) != nil || parsed.Score < 0 || parsed.Score > 100 {
		return baseScore, false
	}
	return parsed.Score, true
}

func (c *controlPlane) sampleReflectionSpotCheck(ctx context.Context, limit int) ([]failureReflection, error) {
	rows, err := c.store.db.QueryContext(ctx, `SELECT refl_id,package_name,app_version,intent,failure_class,failure_signature,
 root_cause,avoid_rule,recovery_action,status,confidence,occurrences,verified_recoveries,
 recalled_count,prevented_count,recurred_count,ai_score,cooldown_until,created_at,updated_at,last_seen_at
 FROM control_failure_reflections
 WHERE status IN ('active','canary','pending_review','trusted')
 ORDER BY RANDOM() LIMIT ?`, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	items := make([]failureReflection, 0, limit)
	for rows.Next() {
		var r failureReflection
		if err := rows.Scan(&r.ReflID, &r.PackageName, &r.AppVersion, &r.Intent, &r.FailureClass, &r.FailureSignature,
			&r.RootCause, &r.AvoidRule, &r.RecoveryAction, &r.Status, &r.Confidence, &r.Occurrences, &r.VerifiedRecoveries,
			&r.RecalledCount, &r.PreventedCount, &r.RecurredCount, &r.AIScore, &r.CooldownUntil, &r.CreatedAt, &r.UpdatedAt, &r.LastSeenAt); err != nil {
			return nil, err
		}
		if r.RecalledCount > 0 {
			r.PreventionRate = float64(r.PreventedCount) / float64(r.RecalledCount)
		}
		items = append(items, r)
	}
	return items, rows.Err()
}

func (c *controlPlane) applyReflectionSpotCheck(ctx context.Context, reflID, decision string) (map[string]any, int) {
	tx, err := c.store.db.BeginTx(ctx, nil)
	if err != nil {
		return map[string]any{"error": "TRAINER_UNAVAILABLE"}, 503
	}
	defer tx.Rollback()

	var priorStatus string
	var conf int
	err = tx.QueryRowContext(ctx, `SELECT status, confidence FROM control_failure_reflections WHERE refl_id=?`, reflID).
		Scan(&priorStatus, &conf)
	if err == sql.ErrNoRows {
		return map[string]any{"error": "REFLECTION_NOT_FOUND"}, 404
	}
	if err != nil {
		return map[string]any{"error": "TRAINER_UNAVAILABLE"}, 503
	}

	now := c.now().Unix()
	nextStatus := "trusted"
	nextConf := max(conf, 95)
	if decision == "ban_rollback" {
		nextStatus = "banned"
		nextConf = 0
	}
	if _, err = tx.ExecContext(ctx, `UPDATE control_failure_reflections
 SET status=?, confidence=?, cooldown_until=0, updated_at=? WHERE refl_id=?`,
		nextStatus, nextConf, now, reflID); err != nil {
		return map[string]any{"error": "TRAINER_UNAVAILABLE"}, 503
	}
	if err = trainerEvent(ctx, tx, reflID, 1, "spot_check_"+decision, priorStatus, nextStatus, nextConf, now, "", 0); err != nil {
		return map[string]any{"error": "TRAINER_UNAVAILABLE"}, 503
	}
	if err = tx.Commit(); err != nil {
		return map[string]any{"error": "TRAINER_UNAVAILABLE"}, 503
	}
	return map[string]any{
		"refl_id":      reflID,
		"prior_status": priorStatus,
		"status":       nextStatus,
		"confidence":   nextConf,
	}, 200
}
