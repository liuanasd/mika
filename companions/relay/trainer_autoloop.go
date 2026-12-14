package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"log"
	"time"
)

const (
	autoTrainerInitialDelay = 5 * time.Second
	autoTrainerInterval     = 15 * time.Minute
	autoTrainerDebounce     = 3 * time.Second
)

type autoTrainerStats struct {
	VerifiedRuns   int `json:"verified_runs"`
	Groups         int `json:"groups"`
	CreatedAssets  int `json:"created_assets"`
	PromotedAssets int `json:"promoted_assets"`
}

func (c *controlPlane) notifyAutoTrainer() {
	if c == nil || c.trainerWake == nil {
		return
	}
	select {
	case c.trainerWake <- struct{}{}:
	default:
	}
}

// runPrivateAutoTrainer runs a strictly private, in-process, zero-third-party-leak
// collect -> distill -> promote -> feedback loop inside Relay's 64 MiB memory budget.
func (c *controlPlane) runPrivateAutoTrainer(ctx context.Context) {
	initial := time.NewTimer(autoTrainerInitialDelay)
	defer initial.Stop()
	ticker := time.NewTicker(autoTrainerInterval)
	defer ticker.Stop()

	run := func(trigger string) {
		cycleCtx, cancel := context.WithTimeout(ctx, 10*time.Second)
		defer cancel()
		stats, err := c.runPrivateAutoTrainerCycle(cycleCtx)
		if err != nil {
			if ctx.Err() == nil {
				log.Printf("private_auto_trainer trigger=%s error=%v", trigger, err)
			}
			return
		}
		if stats.CreatedAssets > 0 || stats.PromotedAssets > 0 || trigger == "startup" {
			log.Printf("private_auto_trainer trigger=%s verified_runs=%d groups=%d created=%d promoted=%d",
				trigger, stats.VerifiedRuns, stats.Groups, stats.CreatedAssets, stats.PromotedAssets)
		}
	}

	for {
		select {
		case <-ctx.Done():
			return
		case <-initial.C:
			run("startup")
		case <-ticker.C:
			run("periodic")
		case <-c.trainerWake:
			debounce := time.NewTimer(autoTrainerDebounce)
			select {
			case <-ctx.Done():
				debounce.Stop()
				return
			case <-debounce.C:
			}
			run("verified_task")
		}
	}
}

type autoTrainerGroupKey struct {
	pkg        string
	appVersion string
	rom        string
	androidAPI int
	scope      string
	intent     string
}

type autoTrainerGroupAgg struct {
	verifiedCount int
	usedInput     int
	usedScroll    int
	multiStep     int
	hadReplan     int
}

func autoAssetID(kind string, k autoTrainerGroupKey) string {
	h := sha256.Sum256([]byte(fmt.Sprintf("mika-auto-v1|%s|%s|%s|%s|%d|%s|%s",
		kind, k.pkg, k.appVersion, k.rom, k.androidAPI, k.scope, k.intent)))
	prefix := "auto_k_"
	if kind == "strategies" {
		prefix = "auto_s_"
	}
	return prefix + hex.EncodeToString(h[:])[:12]
}

func chooseAutoHint(k autoTrainerGroupKey, agg *autoTrainerGroupAgg) string {
	switch k.intent {
	case "recruitment":
		return "dedup_list"
	case "input", "search":
		return "search_entry"
	case "storage", "compare":
		return "verify_detail"
	}
	if agg.usedInput > 0 {
		return "search_entry"
	}
	if agg.usedScroll > 0 && agg.multiStep > 0 {
		return "verify_detail"
	}
	return "row_title"
}

func chooseAutoRoute(agg *autoTrainerGroupAgg) string {
	if agg.hadReplan > 0 && agg.hadReplan*2 >= agg.verifiedCount {
		return "adaptive"
	}
	return "primary"
}

// runPrivateAutoTrainerCycle scans eligible anonymous verified runs in SQLite,
// distills closed-vocabulary knowledge/strategy cards into control_trainer_assets
// (canary on first verified run, promoted to active once >= 2 verified runs),
// records idempotent learning job telemetry in control_learning_jobs, and makes
// the distilled cards immediately available to trainerRecall for future tasks.
func (c *controlPlane) runPrivateAutoTrainerCycle(ctx context.Context) (autoTrainerStats, error) {
	return c.runPrivateAutoTrainerCycleInternal(ctx, true)
}

func (c *controlPlane) runPrivateAutoTrainerCycleInternal(ctx context.Context, requireWitness bool) (autoTrainerStats, error) {
	var stats autoTrainerStats
	if c == nil || c.store == nil || c.store.db == nil {
		return stats, nil
	}
	if c.trainerLane != nil {
		select {
		case c.trainerLane <- struct{}{}:
			defer func() { <-c.trainerLane }()
		default:
			return stats, nil
		}
	}

	tx, err := c.store.db.BeginTx(ctx, nil)
	if err != nil {
		return stats, err
	}
	defer tx.Rollback()

	gateSQL := planLearningEnabled
	sourceSQL := `COALESCE(json_extract(p.trace_json,'$.ExperienceV1'),0)=1
 AND COALESCE(json_extract(p.trace_json,'$.ExperienceOn'),0)=1
 AND p.invalidated=0 AND p.state=r.outcome
 AND COALESCE(json_extract(p.trace_json,'$.Guarded'),0)=0 AND COALESCE(json_extract(p.trace_json,'$.HadHold'),0)=0
 AND COALESCE(json_extract(p.trace_json,'$.Unresolved'),0)=0
 AND EXISTS(SELECT 1 FROM control_devices d WHERE d.id=r.device_id AND d.tenant_id=r.tenant_id AND d.revoked=0)`
	if requireWitness {
		gateSQL = planLearningEnabled + ` AND ` + knowledgeHeadOK
		sourceSQL = trainerAnonymousSource
	}

	var enabled bool
	if err = tx.QueryRowContext(ctx, `SELECT `+gateSQL).Scan(&enabled); err != nil || !enabled {
		return stats, err
	}

	rows, err := tx.QueryContext(ctx, `SELECT r.task_id, r.package_name, r.rom_family, r.android_api, r.app_version, p.trace_json
 FROM control_trainer_runs r
 JOIN control_plan_v2 p ON p.task_id=r.task_id
 WHERE r.kind='knowledge' AND r.outcome=? AND `+sourceSQL+`
 ORDER BY r.rowid DESC LIMIT 200`, stateVerified)
	if err != nil {
		return stats, err
	}
	type rawRun struct {
		taskID     string
		pkg        string
		rom        string
		androidAPI int
		appVersion string
		traceJSON  string
	}
	var runs []rawRun
	for rows.Next() {
		var rr rawRun
		if err = rows.Scan(&rr.taskID, &rr.pkg, &rr.rom, &rr.androidAPI, &rr.appVersion, &rr.traceJSON); err != nil {
			rows.Close()
			return stats, err
		}
		runs = append(runs, rr)
	}
	rows.Close()
	if err = rows.Err(); err != nil {
		return stats, err
	}

	groups := make(map[autoTrainerGroupKey]*autoTrainerGroupAgg)
	for _, rr := range runs {
		if !trainerROM(rr.rom) || !trainerVersion.MatchString(rr.appVersion) || !packagePattern.MatchString(rr.pkg) || planV2Dashboard(rr.pkg) {
			continue
		}
		var tr planV2Trace
		if json.Unmarshal([]byte(rr.traceJSON), &tr) != nil || tr.TrainerContext == nil {
			continue
		}
		scope := tr.TrainerContext.Scope
		if scope != "system" && scope != "third_party" {
			continue
		}
		intent := tr.TrainerContext.Intent
		if len(trainerVocabulary[intent]) == 0 {
			// Infer closed-vocabulary intent strictly from structural signals (no raw text).
			usedInput := false
			for _, st := range tr.Steps {
				if st.ActionType == "input_text" {
					usedInput = true
					break
				}
			}
			if usedInput {
				intent = "search"
			} else {
				intent = "navigation"
			}
		}
		k := autoTrainerGroupKey{
			pkg:        rr.pkg,
			appVersion: rr.appVersion,
			rom:        rr.rom,
			androidAPI: rr.androidAPI,
			scope:      scope,
			intent:     intent,
		}
		agg := groups[k]
		if agg == nil {
			agg = &autoTrainerGroupAgg{}
			groups[k] = agg
		}
		agg.verifiedCount++
		if len(tr.Steps) >= 4 {
			agg.multiStep++
		}
		for _, st := range tr.Steps {
			switch st.ActionType {
			case "input_text":
				agg.usedInput++
			case "scroll", "swipe":
				agg.usedScroll++
			}
		}
		if tr.Metrics != nil && tr.Metrics.Replanned > 0 {
			agg.hadReplan++
		}
		stats.VerifiedRuns++
	}
	stats.Groups = len(groups)
	if len(groups) == 0 {
		return stats, nil
	}

	now := c.now().Unix()
	for k, agg := range groups {
		hint := chooseAutoHint(k, agg)
		route := chooseAutoRoute(agg)
		desiredStatus := "canary"
		if agg.verifiedCount >= 2 {
			desiredStatus = "active"
		}
		desiredConf := min(95, 60+5*(agg.verifiedCount-1))
		for _, kind := range []string{"knowledge", "strategies"} {
			assetID := autoAssetID(kind, k)
			assetRoute := ""
			if kind == "strategies" {
				assetRoute = route
			}
			var existingStatus string
			var existingConf int
			err = tx.QueryRowContext(ctx, `SELECT status, confidence FROM control_trainer_assets
 WHERE asset_id=? AND version=1`, assetID).Scan(&existingStatus, &existingConf)
			if err != nil {
				// Create new distilled card.
				if _, e := tx.ExecContext(ctx, `INSERT INTO control_trainer_assets
 (asset_id,version,kind,package_name,rom_family,android_api,app_version,scope,intent,hint,route,status,confidence,created_at)
 VALUES(?,1,?,?,?,?,?,?,?,?,?,?,?,?)`,
					assetID, kind, k.pkg, k.rom, k.androidAPI, k.appVersion, k.scope, k.intent, hint, assetRoute, desiredStatus, desiredConf, now); e != nil {
					return stats, e
				}
				if e := trainerEvent(ctx, tx, assetID, 1, "auto_distill", "", desiredStatus, desiredConf, now, "", 0); e != nil {
					return stats, e
				}
				stats.CreatedAssets++
				if desiredStatus == "active" {
					stats.PromotedAssets++
				}
			} else if existingStatus == "canary" && desiredStatus == "active" {
				// Promote canary -> active once >= 2 verified runs exist for this group.
				nextConf := max(existingConf, desiredConf)
				if _, e := tx.ExecContext(ctx, `UPDATE control_trainer_assets SET status='active', confidence=? WHERE asset_id=? AND version=1 AND status='canary'`,
					nextConf, assetID); e != nil {
					return stats, e
				}
				if e := trainerEvent(ctx, tx, assetID, 1, "auto_promote", "canary", "active", nextConf, now, "", 0); e != nil {
					return stats, e
				}
				stats.PromotedAssets++
			}
		}
	}

	dayStart := now / 86400 * 86400
	jobID := fmt.Sprintf("auto_%s", time.Unix(dayStart, 0).UTC().Format("20060102"))
	statsJSON, _ := json.Marshal(stats)
	if _, err = tx.ExecContext(ctx, `INSERT INTO control_learning_jobs
 (job_id,window_from_ts,window_to_ts,status,stats_json,created_at,completed_at)
 VALUES(?,?,?,'COMPLETED',?,?,?)
 ON CONFLICT(job_id) DO UPDATE SET status='COMPLETED', stats_json=excluded.stats_json, completed_at=excluded.completed_at`,
		jobID, dayStart, dayStart+86400, string(statsJSON), now, now); err != nil {
		return stats, err
	}

	if err = tx.Commit(); err != nil {
		return stats, err
	}
	return stats, nil
}
