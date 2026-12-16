package main

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"mime"
	"net/http"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"
)

// Mobile-Agent-E inspired private experience cards (Tips + Shortcuts) stored
// 100% locally in VPS SQLite (`control_trainer_experiences`), with:
//   - Tier 1: Immediate post-task distillation of positive Shortcuts & negative pitfall Tips.
//   - Tier 2: Daily low-peak AI quality scoring, promotion & stale-card demotion.
//   - Tier 3: Human random spot-check API (`GET/POST /trainer/spot-check` & `/api/v1/trainer/spot-check`).

type trainerExperience struct {
	ExpID          string  `json:"exp_id"`
	ExpType        string  `json:"exp_type"` // "tip" | "shortcut"
	PackageName    string  `json:"package_name"`
	AppVersion     string  `json:"app_version"`
	Intent         string  `json:"intent"`
	TriggerFeature string  `json:"trigger_feature"`
	Content        string  `json:"content"`
	Status         string  `json:"status"` // pending_review | active | trusted | banned | demoted
	Confidence     int     `json:"confidence"`
	Hits           int     `json:"hits"`
	Successes      int     `json:"successes"`
	Failures       int     `json:"failures"`
	HitRate        float64 `json:"hit_rate"`
	AIScore        int     `json:"ai_score"`
	CreatedAt      int64   `json:"created_at"`
	UpdatedAt      int64   `json:"updated_at"`
}

func experienceID(expType, pkg, intent, trigger string) string {
	h := sha256.Sum256([]byte(fmt.Sprintf("mika-exp-v1|%s|%s|%s|%s", expType, pkg, intent, trigger)))
	return expType + "_" + hex.EncodeToString(h[:])[:14]
}

// upsertTrainerExperience inserts or refreshes a desensitized Tip/Shortcut card.
// Permanently banned cards are never resurrected.
func upsertTrainerExperience(
	ctx context.Context, tx *sql.Tx,
	expType, pkg, appVersion, intent, trigger, content, desiredStatus string,
	confidence int, now int64,
) (created bool, err error) {
	if (expType != "tip" && expType != "shortcut") || pkg == "" || intent == "" || content == "" {
		return false, nil
	}
	id := experienceID(expType, pkg, intent, trigger)
	var existingStatus string
	var existingConf int
	err = tx.QueryRowContext(ctx, `SELECT status, confidence FROM control_trainer_experiences WHERE exp_id=?`, id).
		Scan(&existingStatus, &existingConf)
	if err == sql.ErrNoRows {
		if _, e := tx.ExecContext(ctx, `INSERT INTO control_trainer_experiences
 (exp_id,exp_type,package_name,app_version,intent,trigger_feature,content,status,confidence,created_at,updated_at)
 VALUES(?,?,?,?,?,?,?,?,?,?,?)`,
			id, expType, pkg, appVersion, intent, trigger, content, desiredStatus, confidence, now, now); e != nil {
			return false, e
		}
		return true, nil
	}
	if err != nil {
		return false, err
	}
	// Never overwrite a human-approved trusted card or resurrect a human-banned card.
	// P2-05: also never let an unverified pending_review candidate overwrite an already active card.
	if existingStatus == "banned" || existingStatus == "trusted" ||
		(existingStatus == "active" && desiredStatus != "active") {
		return false, nil
	}
	nextStatus := existingStatus
	if existingStatus == "pending_review" && desiredStatus == "active" {
		nextStatus = "active"
	}
	nextConf := max(existingConf, confidence)
	_, err = tx.ExecContext(ctx, `UPDATE control_trainer_experiences
 SET app_version=?, content=?, status=?, confidence=?, updated_at=? WHERE exp_id=?`,
		appVersion, content, nextStatus, nextConf, now, id)
	return false, err
}

// recallTrainerExperiences returns at most 2 active/trusted Tip + Shortcut hints
// for (package_name, intent) to feed directly into the live planner prompt.
func recallTrainerExperiences(ctx context.Context, tx *sql.Tx, pkg, intent string) []string {
	hints, _ := recallTrainerExperiencesWithIDs(ctx, tx, pkg, intent)
	return hints
}

func recallTrainerExperiencesWithIDs(ctx context.Context, tx *sql.Tx, pkg, intent string) ([]string, []string) {
	if tx == nil || pkg == "" || intent == "" {
		return nil, nil
	}
	rows, err := tx.QueryContext(ctx, `SELECT exp_id, exp_type, content FROM control_trainer_experiences
 WHERE package_name=? AND intent=? AND status IN ('trusted','active') AND confidence>=50
 ORDER BY (status='trusted') DESC, confidence DESC, updated_at DESC LIMIT 2`, pkg, intent)
	if err != nil {
		return nil, nil
	}
	defer rows.Close()
	var out, ids []string
	for rows.Next() {
		var id, typ, content string
		if rows.Scan(&id, &typ, &content) == nil && content != "" {
			prefix := "[经验快捷路径] "
			if typ == "tip" {
				prefix = "[避坑提示] "
			}
			out = append(out, prefix+content)
			ids = append(ids, id)
		}
	}
	return out, ids
}

type dailyInspectStats struct {
	Reviewed int `json:"reviewed"`
	Promoted int `json:"promoted"`
	Demoted  int `json:"demoted"`
	AIScored int `json:"ai_scored"`
}

// scoreExperienceWithAI scores a strictly desensitized structural Tip/Shortcut card
// (zero raw user text, zero PII) via the configured gateway model, falling back to
// deterministic structural scoring when no model gateway is active.
func (c *controlPlane) scoreExperienceWithAI(ctx context.Context, exp trainerExperience) (int, bool) {
	// Deterministic baseline score: when no AI gateway is active, only high-evidence
	// cards (confidence >= 72) auto-pass; low-evidence cards stay pending/demoted rather
	// than being unconditionally rubber-stamped to active (fixes P0-4).
	baseScore := min(70, max(45, exp.Confidence))
	if exp.Confidence >= 72 && exp.PackageName != "" && exp.Intent != "" && exp.Content != "" && !planV2Secret.MatchString(exp.Content) {
		baseScore = min(90, max(76, exp.Confidence+6))
	}
	if c == nil || c.upstream == nil || c.upstream.gateway == nil {
		return baseScore, false
	}
	routes := c.upstream.gateway.snapshot()
	if routes == nil || routes.primary.name == "" {
		return baseScore, false
	}
	payload, _ := json.Marshal(map[string]any{
		"exp_type":        exp.ExpType,
		"package_name":    exp.PackageName,
		"intent":          exp.Intent,
		"trigger_feature": exp.TriggerFeature,
		"content":         exp.Content,
		"confidence":      exp.Confidence,
	})
	sys := `你是 Mika 私有经验质检员。仅根据脱敏后的 App 结构化经验卡片打分（0-100），检查是否清晰可执行、无误导、无隐私泄露。仅返回 JSON：{"score":85}。`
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

// runDailyTrainerInspection implements Tier 2: daily low-peak clustering, AI quality
// review of pending_review desensitized experiences, promotion of high-quality cards,
// and automatic demotion of stale cards whose recent hit success rate has degraded.
func (c *controlPlane) runDailyTrainerInspection(ctx context.Context) (dailyInspectStats, error) {
	var stats dailyInspectStats
	if c == nil || c.store == nil || c.store.db == nil {
		return stats, nil
	}
	// First run a fresh trajectory scan under full production witness/consent enforcement.
	_, _ = c.runPrivateAutoTrainerCycle(ctx)

	rows, err := c.store.db.QueryContext(ctx, `SELECT exp_id,exp_type,package_name,app_version,intent,trigger_feature,content,status,confidence,hits,successes,failures,ai_score,created_at,updated_at
 FROM control_trainer_experiences WHERE status='pending_review' ORDER BY updated_at DESC LIMIT 12`)
	if err != nil {
		return stats, err
	}
	var pending []trainerExperience
	for rows.Next() {
		var e trainerExperience
		if rows.Scan(&e.ExpID, &e.ExpType, &e.PackageName, &e.AppVersion, &e.Intent, &e.TriggerFeature, &e.Content,
			&e.Status, &e.Confidence, &e.Hits, &e.Successes, &e.Failures, &e.AIScore, &e.CreatedAt, &e.UpdatedAt) == nil {
			pending = append(pending, e)
		}
	}
	rows.Close()

	type decision struct {
		expID   string
		score   int
		promote bool
	}
	var decisions []decision
	for _, exp := range pending {
		score, usedAI := c.scoreExperienceWithAI(ctx, exp)
		stats.Reviewed++
		if usedAI {
			stats.AIScored++
		}
		decisions = append(decisions, decision{expID: exp.ExpID, score: score, promote: score >= 75})
	}

	type reflDecision struct {
		reflID string
		score  int
		status string
	}
	var reflDecisions []reflDecision
	if rrows, rerr := c.store.db.QueryContext(ctx, `SELECT refl_id,package_name,app_version,intent,failure_class,failure_signature,
 root_cause,avoid_rule,recovery_action,status,confidence,occurrences,verified_recoveries,
 recalled_count,prevented_count,recurred_count,ai_score,cooldown_until,created_at,updated_at,last_seen_at
 FROM control_failure_reflections
 WHERE status='pending_review' AND (occurrences>=2 OR verified_recoveries>=1)
 ORDER BY updated_at DESC LIMIT 8`); rerr == nil {
		var pendingRefls []failureReflection
		for rrows.Next() {
			var r failureReflection
			if rrows.Scan(&r.ReflID, &r.PackageName, &r.AppVersion, &r.Intent, &r.FailureClass, &r.FailureSignature,
				&r.RootCause, &r.AvoidRule, &r.RecoveryAction, &r.Status, &r.Confidence, &r.Occurrences, &r.VerifiedRecoveries,
				&r.RecalledCount, &r.PreventedCount, &r.RecurredCount, &r.AIScore, &r.CooldownUntil, &r.CreatedAt, &r.UpdatedAt, &r.LastSeenAt) == nil {
				pendingRefls = append(pendingRefls, r)
			}
		}
		rrows.Close()
		for _, r := range pendingRefls {
			score, usedAI := c.scoreReflectionWithAI(ctx, r)
			stats.Reviewed++
			if usedAI {
				stats.AIScored++
			}
			nextSt := "pending_review"
			if score >= 78 {
				nextSt = "active"
			} else if score < 60 {
				nextSt = "demoted"
			}
			reflDecisions = append(reflDecisions, reflDecision{reflID: r.ReflID, score: score, status: nextSt})
		}
	}

	tx, err := c.store.db.BeginTx(ctx, nil)
	if err != nil {
		return stats, err
	}
	defer tx.Rollback()
	now := c.now().Unix()

	for _, rd := range reflDecisions {
		cooldown := int64(0)
		if rd.status == "active" {
			stats.Promoted++
		} else if rd.status == "demoted" {
			stats.Demoted++
			cooldown = now + reflectionDemoteCooldownSec
		}
		if _, e := tx.ExecContext(ctx, `UPDATE control_failure_reflections
 SET status=?, ai_score=?, confidence=MAX(confidence, ?), cooldown_until=?, updated_at=?
 WHERE refl_id=? AND status='pending_review'`, rd.status, rd.score, rd.score, cooldown, now, rd.reflID); e != nil {
			return stats, e
		}
	}

	for _, d := range decisions {
		nextStatus := "demoted"
		if d.promote {
			nextStatus = "active"
			stats.Promoted++
		} else {
			stats.Demoted++
		}
		if _, e := tx.ExecContext(ctx, `UPDATE control_trainer_experiences
 SET status=?, ai_score=?, confidence=MAX(confidence, ?), updated_at=?
 WHERE exp_id=? AND status='pending_review'`, nextStatus, d.score, d.score, now, d.expID); e != nil {
			return stats, e
		}
	}

	// Demote stale active (non-trusted) experiences whose recent hit success rate degraded below 40%.
	res, err := tx.ExecContext(ctx, `UPDATE control_trainer_experiences
 SET status='demoted', updated_at=?
 WHERE status='active' AND hits>=4 AND (successes*100/hits)<40`, now)
	if err != nil {
		return stats, err
	}
	if n, _ := res.RowsAffected(); n > 0 {
		stats.Demoted += int(n)
	}

	dayStart := now / 86400 * 86400
	jobID := fmt.Sprintf("daily_inspect_%s", time.Unix(dayStart, 0).UTC().Format("20060102"))
	statsJSON, _ := json.Marshal(stats)
	_, err = tx.ExecContext(ctx, `INSERT INTO control_learning_jobs
 (job_id,window_from_ts,window_to_ts,status,stats_json,created_at,completed_at)
 VALUES(?,?,?,'COMPLETED',?,?,?)
 ON CONFLICT(job_id) DO UPDATE SET status='COMPLETED', stats_json=excluded.stats_json, completed_at=excluded.completed_at`,
		jobID, dayStart, dayStart+86400, string(statsJSON), now, now)
	if err != nil {
		return stats, err
	}
	if err = tx.Commit(); err != nil {
		return stats, err
	}
	log.Printf("private_daily_inspector reviewed=%d ai_scored=%d promoted=%d demoted=%d",
		stats.Reviewed, stats.AIScored, stats.Promoted, stats.Demoted)
	return stats, nil
}

// serveTrainerSpotCheck implements Tier 3: loopback-only private human random spot-check API.
//
//	GET  /trainer/spot-check?limit=5 -> random 3-5 recent promoted/pending desensitized experiences
//	POST /trainer/spot-check         -> {"exp_id":"...","decision":"approve"|"ban_rollback","reason":"..."}
func (c *controlPlane) serveTrainerSpotCheck(w http.ResponseWriter, r *http.Request, access trainerAccess) {
	select {
	case c.trainerLane <- struct{}{}:
		defer func() { <-c.trainerLane }()
	default:
		w.Header().Set("Retry-After", "1")
		controlError(w, 503, "TRAINER_BUSY")
		return
	}

	ctx, cancel := context.WithTimeout(r.Context(), 2*time.Second)
	defer cancel()

	if r.Method == http.MethodGet {
		limit := 5
		if raw := r.URL.Query().Get("limit"); raw != "" {
			if n, err := strconv.Atoi(raw); err == nil {
				limit = max(3, min(5, n))
			}
		}
		items, err := c.sampleTrainerSpotCheck(ctx, limit)
		if err != nil {
			controlError(w, 503, "TRAINER_UNAVAILABLE")
			return
		}
		summary, sumErr := c.trainerSpotCheckSummary(ctx)
		if sumErr != nil {
			controlError(w, 503, "TRAINER_UNAVAILABLE")
			return
		}
		refls, _ := c.sampleReflectionSpotCheck(ctx, limit)
		writeJSON(w, 200, map[string]any{
			"sampled_count": len(items),
			"items":         items,
			"reflections":   refls,
			"summary":       summary,
		})
		return
	}

	// POST: approve (lock trusted) or ban_rollback (permanently ban + immediate rollback).
	if access != trainerOperator && access != trainerReviewer {
		controlError(w, 403, "TRAINER_SCOPE")
		return
	}
	mt, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if err != nil || mt != "application/json" {
		controlError(w, 415, "JSON_REQUIRED")
		return
	}
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, trainerMaxBody))
	if err != nil || !objectJSON(body, trainerMaxBody) || !utf8.Valid(body) {
		controlError(w, 400, "INVALID_REQUEST")
		return
	}
	var req struct {
		ExpID    string `json:"exp_id"`
		Decision string `json:"decision"`
		Reason   string `json:"reason"`
	}
	if json.Unmarshal(body, &req) != nil || req.ExpID == "" ||
		(req.Decision != "approve" && req.Decision != "ban_rollback") {
		controlError(w, 400, "INVALID_SPOT_CHECK_DECISION")
		return
	}
	var res map[string]any
	var status int
	if strings.HasPrefix(req.ExpID, "refl_") {
		res, status = c.applyReflectionSpotCheck(ctx, req.ExpID, req.Decision)
	} else {
		res, status = c.applyTrainerSpotCheck(ctx, req.ExpID, req.Decision)
	}
	if status >= 400 {
		controlError(w, status, res["error"].(string))
		return
	}
	writeJSON(w, status, res)
}

func (c *controlPlane) trainerSpotCheckSummary(ctx context.Context) (map[string]any, error) {
	out := map[string]any{
		"experiences_total":   0,
		"experiences_active":  0,
		"experiences_pending": 0,
		"experiences_trusted": 0,
		"experiences_banned":  0,
		"assets_total":        0,
		"memory_demos_total":  0,
		"learning_jobs_total": 0,
	}
	if c == nil || c.store == nil || c.store.db == nil {
		return out, nil
	}
	var expTotal, expActive, expPending, expTrusted, expBanned int
	if err := c.store.db.QueryRowContext(ctx, `SELECT
 COUNT(*),
 COALESCE(SUM(CASE WHEN status='active' THEN 1 ELSE 0 END),0),
 COALESCE(SUM(CASE WHEN status='pending_review' THEN 1 ELSE 0 END),0),
 COALESCE(SUM(CASE WHEN status='trusted' THEN 1 ELSE 0 END),0),
 COALESCE(SUM(CASE WHEN status='banned' THEN 1 ELSE 0 END),0)
 FROM control_trainer_experiences`).Scan(&expTotal, &expActive, &expPending, &expTrusted, &expBanned); err != nil {
		return nil, err
	}
	out["experiences_total"] = expTotal
	out["experiences_active"] = expActive
	out["experiences_pending"] = expPending
	out["experiences_trusted"] = expTrusted
	out["experiences_banned"] = expBanned

	var assetsTotal, demosTotal, jobsTotal int
	if err := c.store.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM control_trainer_assets`).Scan(&assetsTotal); err != nil {
		return nil, err
	}
	if err := c.store.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM control_memory_demos`).Scan(&demosTotal); err != nil {
		return nil, err
	}
	if err := c.store.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM control_learning_jobs`).Scan(&jobsTotal); err != nil {
		return nil, err
	}
	out["assets_total"] = assetsTotal
	out["memory_demos_total"] = demosTotal
	out["learning_jobs_total"] = jobsTotal
	var reflTotal, reflActive, reflCanary, reflPending int
	if err := c.store.db.QueryRowContext(ctx, `SELECT
 COUNT(*),
 COALESCE(SUM(CASE WHEN status IN ('active','trusted') THEN 1 ELSE 0 END),0),
 COALESCE(SUM(CASE WHEN status='canary' THEN 1 ELSE 0 END),0),
 COALESCE(SUM(CASE WHEN status='pending_review' THEN 1 ELSE 0 END),0)
 FROM control_failure_reflections`).Scan(&reflTotal, &reflActive, &reflCanary, &reflPending); err == nil {
		out["reflections_total"] = reflTotal
		out["reflections_active"] = reflActive
		out["reflections_canary"] = reflCanary
		out["reflections_pending"] = reflPending
	}

	var jobID, jobStatus, statsRaw string
	var completedAt int64
	err := c.store.db.QueryRowContext(ctx, `SELECT job_id, status, COALESCE(stats_json,'{}'), COALESCE(completed_at,0)
 FROM control_learning_jobs ORDER BY completed_at DESC, rowid DESC LIMIT 1`).Scan(&jobID, &jobStatus, &statsRaw, &completedAt)
	if err == nil {
		var parsed any
		if json.Unmarshal([]byte(statsRaw), &parsed) != nil {
			parsed = statsRaw
		}
		out["latest_job"] = map[string]any{
			"job_id":       jobID,
			"status":       jobStatus,
			"completed_at": completedAt,
			"stats":        parsed,
		}
	} else if err != sql.ErrNoRows {
		return nil, err
	}
	return out, nil
}

func (c *controlPlane) sampleTrainerSpotCheck(ctx context.Context, limit int) ([]trainerExperience, error) {
	rows, err := c.store.db.QueryContext(ctx, `SELECT exp_id,exp_type,package_name,app_version,intent,trigger_feature,content,status,confidence,hits,successes,failures,ai_score,created_at,updated_at
 FROM control_trainer_experiences
 WHERE status IN ('active','pending_review','trusted')
 ORDER BY RANDOM() LIMIT ?`, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	items := make([]trainerExperience, 0, limit)
	for rows.Next() {
		var e trainerExperience
		if err := rows.Scan(&e.ExpID, &e.ExpType, &e.PackageName, &e.AppVersion, &e.Intent, &e.TriggerFeature, &e.Content,
			&e.Status, &e.Confidence, &e.Hits, &e.Successes, &e.Failures, &e.AIScore, &e.CreatedAt, &e.UpdatedAt); err != nil {
			return nil, err
		}
		if e.Hits > 0 {
			e.HitRate = float64(e.Successes) / float64(e.Hits)
		}
		items = append(items, e)
	}
	return items, rows.Err()
}

func (c *controlPlane) applyTrainerSpotCheck(ctx context.Context, expID, decision string) (map[string]any, int) {
	tx, err := c.store.db.BeginTx(ctx, nil)
	if err != nil {
		return map[string]any{"error": "TRAINER_UNAVAILABLE"}, 503
	}
	defer tx.Rollback()

	var pkg, intent, priorStatus string
	var conf int
	err = tx.QueryRowContext(ctx, `SELECT package_name, intent, status, confidence FROM control_trainer_experiences WHERE exp_id=?`, expID).
		Scan(&pkg, &intent, &priorStatus, &conf)
	if err == sql.ErrNoRows {
		return map[string]any{"error": "EXPERIENCE_NOT_FOUND"}, 404
	}
	if err != nil {
		return map[string]any{"error": "TRAINER_UNAVAILABLE"}, 503
	}

	now := c.now().Unix()
	nextStatus := "trusted"
	nextConf := max(conf, 95)
	rolledBackAssets := int64(0)
	if decision == "ban_rollback" {
		nextStatus = "banned"
		nextConf = 0
		// Immediately roll back any active/canary trainer asset linked to this package+intent.
		if res, e := tx.ExecContext(ctx, `UPDATE control_trainer_assets SET status='retired', confidence=0
 WHERE package_name=? AND intent=? AND status IN ('active','canary')`, pkg, intent); e == nil {
			rolledBackAssets, _ = res.RowsAffected()
		}
	}
	if _, err = tx.ExecContext(ctx, `UPDATE control_trainer_experiences SET status=?, confidence=?, updated_at=? WHERE exp_id=?`,
		nextStatus, nextConf, now, expID); err != nil {
		return map[string]any{"error": "TRAINER_UNAVAILABLE"}, 503
	}
	if err = trainerEvent(ctx, tx, expID, 1, "spot_check_"+decision, priorStatus, nextStatus, nextConf, now, "", 0); err != nil {
		return map[string]any{"error": "TRAINER_UNAVAILABLE"}, 503
	}
	if err = tx.Commit(); err != nil {
		return map[string]any{"error": "TRAINER_UNAVAILABLE"}, 503
	}
	return map[string]any{
		"exp_id":             expID,
		"decision":           decision,
		"prior_status":       priorStatus,
		"status":             nextStatus,
		"confidence":         nextConf,
		"rolled_back_assets": rolledBackAssets,
	}, 200
}
