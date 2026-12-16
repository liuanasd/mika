package main

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"log"
	"strings"
	"time"
)

const (
	autoTrainerInitialDelay  = 5 * time.Second
	autoTrainerInterval      = 15 * time.Minute
	autoTrainerDebounce      = 3 * time.Second
	dailyInspectCheckPeriod  = 1 * time.Hour
	dailyInspectLowPeakHour  = 3 // 03:00 local/server low-peak window
)

type autoTrainerStats struct {
	RunsScanned            int `json:"runs_scanned"`
	VerifiedRuns           int `json:"verified_runs"`
	StepsTotal             int `json:"steps_total"`
	StepsStrippedSensitive int `json:"steps_stripped_sensitive"`
	StepsKeptClean         int `json:"steps_kept_clean"`
	Groups                 int `json:"groups"`
	CreatedAssets          int `json:"created_assets"`
	PromotedAssets         int `json:"promoted_assets"`
	CreatedTips            int `json:"created_tips"`
	CreatedShortcuts       int `json:"created_shortcuts"`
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
// collect -> intelligent privacy separation -> distill -> promote -> feedback loop
// inside Relay's 64 MiB memory budget.
func (c *controlPlane) runPrivateAutoTrainer(ctx context.Context) {
	initial := time.NewTimer(autoTrainerInitialDelay)
	defer initial.Stop()
	ticker := time.NewTicker(autoTrainerInterval)
	defer ticker.Stop()
	dailyTicker := time.NewTicker(dailyInspectCheckPeriod)
	defer dailyTicker.Stop()
	lastDailyDay := ""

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
		if stats.RunsScanned > 0 || stats.CreatedAssets > 0 || stats.PromotedAssets > 0 || stats.CreatedTips > 0 || stats.CreatedShortcuts > 0 || trigger == "startup" || trigger == "task_collected" {
			log.Printf("private_auto_trainer trigger=%s runs=%d verified=%d steps_total=%d stripped_sensitive=%d kept_clean=%d groups=%d created=%d promoted=%d tips=%d shortcuts=%d",
				trigger, stats.RunsScanned, stats.VerifiedRuns, stats.StepsTotal, stats.StepsStrippedSensitive, stats.StepsKeptClean, stats.Groups, stats.CreatedAssets, stats.PromotedAssets, stats.CreatedTips, stats.CreatedShortcuts)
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
		case <-dailyTicker.C:
			now := c.now()
			today := now.Format("20060102")
			if now.Hour() == dailyInspectLowPeakHour && lastDailyDay != today {
				lastDailyDay = today
				inspCtx, cancel := context.WithTimeout(ctx, 30*time.Second)
				_, _ = c.runDailyTrainerInspection(inspCtx)
				cancel()
			}
		case <-c.trainerWake:
			debounce := time.NewTimer(autoTrainerDebounce)
			select {
			case <-ctx.Done():
				debounce.Stop()
				return
			case <-debounce.C:
			}
			run("task_collected")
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
	cleanRunCount   int
	verifiedCount   int
	usedSearchNav   int
	usedScroll      int
	usedBacktrack   int
	multiStep       int
	hadReplan       int
	hadNoEffectTap  int
	hadPopupDetour  int
	hadRetrySuccess int
	pitfallResource string
	shortcutAnchors []string
	visualHotspots  []string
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
	if agg.usedSearchNav > 0 {
		return "search_entry"
	}
	if agg.usedBacktrack > 0 && agg.usedBacktrack*2 >= agg.cleanRunCount {
		return "backtrack"
	}
	if agg.usedScroll > 0 && agg.multiStep > 0 {
		return "verify_detail"
	}
	return "row_title"
}

func chooseAutoRoute(agg *autoTrainerGroupAgg) string {
	if agg.hadReplan > 0 && agg.hadReplan*2 >= agg.cleanRunCount {
		return "adaptive"
	}
	return "primary"
}

// runPrivateAutoTrainerCycle scans eligible anonymous trajectories in SQLite,
// intelligently separates and strips all sensitive/private steps via
// separateSensitiveForTraining, distills closed-vocabulary knowledge/strategy
// cards from the remaining clean non-sensitive steps, records transparent
// separation & training metrics in control_learning_jobs, and feeds the cards
// directly back into trainerRecall.
func (c *controlPlane) runPrivateAutoTrainerCycle(ctx context.Context) (autoTrainerStats, error) {
	// Strictly enforce external independent witness head (knowledgeHeadOK) alongside
	// planLearningEnabled, revocation, epoch & privacy separation per TRAINER_API.md.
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
	if requireWitness {
		gateSQL = planLearningEnabled + ` AND ` + knowledgeHeadOK
	}

	var enabled bool
	if err = tx.QueryRowContext(ctx, `SELECT `+gateSQL).Scan(&enabled); err != nil || !enabled {
		return stats, err
	}

	// Scan ALL non-invalidated, experience-enabled plan_v2 trajectories (including
	// tasks that encountered a hold or safety override during execution) so our
	// sanitizer can separate sensitive steps and train cleanly on non-sensitive steps!
	rows, err := tx.QueryContext(ctx, `SELECT p.task_id, p.trace_json
 FROM control_plan_v2 p
 WHERE p.invalidated=0
   AND COALESCE(json_extract(p.trace_json,'$.ExperienceV1'),0)=1
   AND COALESCE(json_extract(p.trace_json,'$.ExperienceOn'),0)=1
   AND EXISTS(
     SELECT 1 FROM control_devices d
     WHERE d.id=json_extract(p.trace_json,'$.DeviceID')
       AND d.tenant_id=json_extract(p.trace_json,'$.TenantID')
       AND d.revoked=0
   )
   AND COALESCE((SELECT CASE WHEN x.enabled=1 THEN x.epoch ELSE -1 END
     FROM control_device_experience x
     WHERE x.device_id=json_extract(p.trace_json,'$.DeviceID')
       AND x.tenant_id=json_extract(p.trace_json,'$.TenantID')),0)
     =COALESCE(json_extract(p.trace_json,'$.ExperienceEpoch'),0)
 ORDER BY p.rowid DESC LIMIT 250`)
	if err != nil {
		return stats, err
	}
	type rawTrace struct {
		taskID    string
		traceJSON string
	}
	var traces []rawTrace
	for rows.Next() {
		var rt rawTrace
		if err = rows.Scan(&rt.taskID, &rt.traceJSON); err != nil {
			rows.Close()
			return stats, err
		}
		traces = append(traces, rt)
	}
	rows.Close()
	if err = rows.Err(); err != nil {
		return stats, err
	}

	groups := make(map[autoTrainerGroupKey]*autoTrainerGroupAgg)
	for _, rt := range traces {
		var tr planV2Trace
		if json.Unmarshal([]byte(rt.traceJSON), &tr) != nil {
			continue
		}
		// P2-06: long-running durable sessions trim tr.Steps to the last 12 entries while
		// preserving full step receipts in control_plan_v2_ledger. Rehydrate up to 200 steps
		// so multi-stage trajectories are distilled completely within the 64 MiB memory cap.
		if tr.ArchivedSteps > 0 {
			if ledgerSteps := loadLedgerStepsForTrainer(ctx, tx, rt.taskID, 200); len(ledgerSteps) > len(tr.Steps) {
				tr.Steps = ledgerSteps
			}
		}
		targetPkg, targetVer := effectiveTargetPackage(&tr)
		if targetPkg == "" || !packagePattern.MatchString(targetPkg) || planV2Dashboard(targetPkg) || !trainerVersion.MatchString(targetVer) {
			continue
		}
		san := separateSensitiveForTraining(&tr)
		stats.RunsScanned++
		stats.StepsTotal += san.TotalSteps
		stats.StepsStrippedSensitive += san.StrippedSteps
		stats.StepsKeptClean += len(san.CleanSteps)

		// Require either a clean verified completion OR >= 2 clean non-sensitive applied steps.
		if !san.CompletedClean && len(san.CleanSteps) < 2 {
			continue
		}
		rom, api, scope, intent := "OriginOS", 36, "third_party", ""
		if tr.TrainerContext != nil {
			if trainerROM(tr.TrainerContext.ROM) {
				rom = tr.TrainerContext.ROM
			}
			if tr.TrainerContext.AndroidAPI >= 23 && tr.TrainerContext.AndroidAPI <= 100 {
				api = tr.TrainerContext.AndroidAPI
			}
			if tr.TrainerContext.Scope == "system" || tr.TrainerContext.Scope == "third_party" {
				scope = tr.TrainerContext.Scope
			}
			intent = tr.TrainerContext.Intent
		}
		if len(trainerVocabulary[intent]) == 0 {
			switch {
			case targetPkg == "com.hpbr.bosszhipin":
				intent = "recruitment"
			case san.UsedSearchNav:
				intent = "search"
			default:
				intent = "navigation"
			}
		}

		k := autoTrainerGroupKey{
			pkg:        targetPkg,
			appVersion: targetVer,
			rom:        rom,
			androidAPI: api,
			scope:      scope,
			intent:     intent,
		}
		agg := groups[k]
		if agg == nil {
			agg = &autoTrainerGroupAgg{}
			groups[k] = agg
		}
		agg.cleanRunCount++
		if san.CompletedClean {
			agg.verifiedCount++
			stats.VerifiedRuns++
		}
		if san.MultiStep {
			agg.multiStep++
		}
		if san.UsedSearchNav {
			agg.usedSearchNav++
		}
		if san.UsedScroll {
			agg.usedScroll++
		}
		if san.UsedBacktrack {
			agg.usedBacktrack++
		}
		if san.HadReplan {
			agg.hadReplan++
		}
		if san.HadNoEffectTap {
			agg.hadNoEffectTap++
			if agg.pitfallResource == "" && san.PitfallResource != "" {
				agg.pitfallResource = san.PitfallResource
			}
		}
		if san.HadPopupDetour {
			agg.hadPopupDetour++
		}
		if san.HadRetrySuccess {
			agg.hadRetrySuccess++
		}
		// P2-05: positive Shortcut anchors and visual hotspots MUST come strictly from
		// independently verified completions (VERIFIED_DONE), never from failed/stalled runs.
		if san.CompletedClean {
			if len(agg.shortcutAnchors) == 0 && len(san.ShortcutResources) > 0 {
				agg.shortcutAnchors = san.ShortcutResources
			}
			if len(agg.visualHotspots) == 0 && len(san.VisualHotspots) > 0 {
				agg.visualHotspots = san.VisualHotspots
			}
		}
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
		// Anti-pollution gate (P0-4): NEVER auto-promote failed/stalled runs to active.
		// Only >= 2 independently verified clean runs may auto-promote.
		if agg.verifiedCount >= 2 {
			desiredStatus = "active"
		}
		desiredConf := min(95, 58+16*min(1, agg.verifiedCount)+5*max(0, agg.verifiedCount-1)+2*min(3, agg.cleanRunCount))
		// Mobile-Agent-E Tier 1 distillation:
		// 1) Positive Shortcut card strictly from verified clean completions (auto-promotes at >= 2 verified).
		//    Failed runs can only contribute pitfall Tips, never positive Shortcuts.
		if agg.verifiedCount > 0 {
			shortcutTrigger := k.intent + ":path"
			shortcutText := trainerHints[hint]
			if len(agg.shortcutAnchors) > 0 {
				shortcutText += "（常用结构入口：" + fmt.Sprintf("%v", agg.shortcutAnchors) + "）"
			} else if len(agg.visualHotspots) > 0 {
				shortcutText += "（高频视觉热区：" + strings.Join(agg.visualHotspots, ",") + "）"
			}
			expStatus := "pending_review"
			if agg.verifiedCount >= 2 {
				expStatus = "active"
			}
			if created, e := upsertTrainerExperience(ctx, tx, "shortcut", k.pkg, k.appVersion, k.intent, shortcutTrigger, shortcutText, expStatus, desiredConf, now); e != nil {
				return stats, e
			} else if created {
				stats.CreatedShortcuts++
			}
		}
		// 2) Negative pitfall-avoidance Tip card from failed-tap / popup-detour / retry-success traces.
		// Require verified completion before promoting directly to active; unverified pitfalls stay pending_review.
		if agg.hadNoEffectTap > 0 || agg.hadPopupDetour > 0 || agg.hadRetrySuccess > 0 {
			tipTrigger := k.intent + ":pitfall"
			tipText := trainerHints["tip_popup_close"]
			if agg.hadNoEffectTap > 0 {
				tipText = trainerHints["tip_tap_offset"]
				if agg.pitfallResource != "" {
					tipTrigger = k.intent + ":no_effect:" + agg.pitfallResource
				}
			}
			tipStatus := "pending_review"
			if agg.verifiedCount > 0 && agg.hadRetrySuccess > 0 {
				tipStatus = "active"
			}
			if created, e := upsertTrainerExperience(ctx, tx, "tip", k.pkg, k.appVersion, k.intent, tipTrigger, tipText, tipStatus, max(62, desiredConf), now); e != nil {
				return stats, e
			} else if created {
				stats.CreatedTips++
			}
		}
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

// loadLedgerStepsForTrainer reads up to maxSteps archived+recent step receipts from
// control_plan_v2_ledger for long-running durable tasks whose trace_json Steps slice
// was trimmed to the last 12 entries.
func loadLedgerStepsForTrainer(ctx context.Context, tx *sql.Tx, taskID string, maxSteps int) []planV2TraceStep {
	if tx == nil || taskID == "" || maxSteps <= 0 {
		return nil
	}
	rows, err := tx.QueryContext(ctx, `SELECT receipt_json FROM control_plan_v2_ledger
 WHERE task_id=? ORDER BY step_no ASC LIMIT ?`, taskID, maxSteps)
	if err != nil {
		return nil
	}
	defer rows.Close()
	out := make([]planV2TraceStep, 0, 32)
	for rows.Next() {
		var raw string
		if rows.Scan(&raw) != nil {
			continue
		}
		var st planV2TraceStep
		if json.Unmarshal([]byte(raw), &st) == nil && st.ActionType != "" {
			out = append(out, st)
		}
	}
	return out
}
