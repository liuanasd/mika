package main

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"strings"
)

// Layered Long-Term Memory (L1 / L2 / L3) strictly within VPS SQLite WAL & 64 MiB MemoryMax:
//   - L1 Working Memory: in-memory planV2VisionCache (<= 8 MiB) + control_plan_v2_facts/stages
//   - L2 Golden Trajectories & User Demonstrations: control_memory_demos (bounded <= 12 steps / 2 KiB)
//   - L3 Distilled Deterministic Rules: control_trainer_experiences + control_app_aliases
//
// Anti-Pollution Invariants:
//   1. Write gate: ONLY VERIFIED_DONE clean runs or user_demo sequences that drove a verified run
//      may write active L2 demos or count toward L3 promotion. Failed/stalled runs NEVER promote active!
//   2. Privacy gate: ALL trajectories pass through separateSensitiveForTraining before touching L2/L3.
//   3. Real-time failure down-weighting: Every recalled L2 demo & L3 experience updates hits/successes/failures
//      at task completion; cards with failures >= 2 and success_rate < 50% are immediately demoted.

const memoryLayersSchema = `
CREATE TABLE IF NOT EXISTS control_memory_demos (
 demo_id TEXT PRIMARY KEY,
 source TEXT NOT NULL CHECK(source IN ('golden_run','user_demo')),
 tenant_id TEXT NOT NULL DEFAULT '',
 device_id TEXT NOT NULL DEFAULT '',
 package_name TEXT NOT NULL,
 app_version TEXT NOT NULL,
 intent TEXT NOT NULL,
 goal_pattern TEXT NOT NULL,
 steps_json TEXT NOT NULL CHECK(json_valid(steps_json)),
 status TEXT NOT NULL DEFAULT 'active' CHECK(status IN ('pending_review','active','trusted','demoted','banned')),
 confidence INTEGER NOT NULL DEFAULT 75,
 hits INTEGER NOT NULL DEFAULT 0,
 successes INTEGER NOT NULL DEFAULT 0,
 failures INTEGER NOT NULL DEFAULT 0,
 created_at INTEGER NOT NULL,
 updated_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS memory_demos_recall
 ON control_memory_demos(package_name, intent, status, confidence DESC, updated_at DESC);
`

// planV2DemoStep represents one desensitized structural navigation step
// captured either from a verified golden run or a 1-2 step user demonstration.
type planV2DemoStep struct {
	ActionType     string `json:"action_type"`
	AppPackage     string `json:"app_package,omitempty"`
	TargetResource string `json:"target_resource,omitempty"`
	Role           string `json:"role,omitempty"`
	Label          string `json:"label,omitempty"`
	X              int    `json:"x,omitempty"`
	Y              int    `json:"y,omitempty"`
}

func sanitizeUserDemoSteps(raw []planV2DemoStep) []planV2DemoStep {
	if len(raw) == 0 {
		return nil
	}
	limit := min(len(raw), 3)
	out := make([]planV2DemoStep, 0, limit)
	for _, st := range raw {
		if len(out) >= limit {
			break
		}
		switch st.ActionType {
		case "tap", "scroll", "swipe", "back", "open_app", "long_press", "double_tap":
		default:
			continue
		}
		if st.AppPackage != "" && (trainingSensitivePkg.MatchString(st.AppPackage) || !packagePattern.MatchString(st.AppPackage)) {
			continue
		}
		if planV2LiveProtected.MatchString(st.Label + " " + st.TargetResource) {
			continue
		}
		res := sanitizeResourceForTraining(st.AppPackage, st.TargetResource)
		// Quantize user demo coordinates to coarse 50x50 grid and strip freeform text labels
		// so L2 demonstrations contain strictly structural navigation hints without PII.
		x, y := 0, 0
		if st.X >= 0 && st.X <= 1000 && st.Y >= 0 && st.Y <= 1000 && (st.X > 0 || st.Y > 0) {
			x = (st.X / 50) * 50
			y = (st.Y / 50) * 50
			if res == "" {
				res = quantizeTapGrid(st.X, st.Y)
			}
		}
		out = append(out, planV2DemoStep{
			ActionType:     st.ActionType,
			AppPackage:     st.AppPackage,
			TargetResource: res,
			Role:           strings.TrimSpace(st.Role),
			X:              x,
			Y:              y,
		})
	}
	return out
}

func formatUserDemoSummary(demos []planV2DemoStep) string {
	if len(demos) == 0 {
		return ""
	}
	parts := make([]string, 0, len(demos))
	for i, d := range demos {
		desc := d.ActionType
		if d.Label != "" {
			desc += "(" + d.Label + ")"
		} else if d.TargetResource != "" {
			desc += "(" + d.TargetResource + ")"
		} else if d.X > 0 || d.Y > 0 {
			desc += fmt.Sprintf("(%d,%d)", d.X, d.Y)
		}
		parts = append(parts, fmt.Sprintf("示范%d:%s", i+1, desc))
	}
	return "用户刚刚亲自示范了以下操作：" + strings.Join(parts, " → ") + "。请沿此路径继续完成目标。"
}

func demoIDFor(source, tenantID, deviceID, pkg, intent, stepsJSON string) string {
	h := sha256.Sum256([]byte("mika-l2-demo-v2|" + source + "|" + tenantID + "|" + deviceID + "|" + pkg + "|" + intent + "|" + stepsJSON))
	return "demo_" + hex.EncodeToString(h[:])[:14]
}

// recallMemoryDemos queries L2 golden trajectories / user demonstrations strictly scoped
// to (tenantID, deviceID, pkg, intent) so private demonstrations NEVER cross tenants or devices.
func recallMemoryDemos(ctx context.Context, tx *sql.Tx, tenantID, deviceID, pkg, intent string) ([]string, []string) {
	if tx == nil || tenantID == "" || deviceID == "" || pkg == "" || intent == "" {
		return nil, nil
	}
	rows, err := tx.QueryContext(ctx, `SELECT demo_id, source, steps_json FROM control_memory_demos
 WHERE tenant_id=? AND device_id=? AND package_name=? AND intent=? AND status IN ('trusted','active') AND confidence>=55
 ORDER BY (status='trusted') DESC, (source='user_demo') DESC, confidence DESC, updated_at DESC LIMIT 2`, tenantID, deviceID, pkg, intent)
	if err != nil {
		return nil, nil
	}
	defer rows.Close()
	var hints, ids []string
	for rows.Next() {
		var id, src, raw string
		if rows.Scan(&id, &src, &raw) != nil {
			continue
		}
		var steps []planV2DemoStep
		if json.Unmarshal([]byte(raw), &steps) != nil || len(steps) == 0 {
			continue
		}
		seq := make([]string, 0, len(steps))
		for _, s := range steps {
			if s.Label != "" {
				seq = append(seq, s.ActionType+":"+s.Label)
			} else if s.TargetResource != "" {
				seq = append(seq, s.ActionType+":"+s.TargetResource)
			} else {
				seq = append(seq, s.ActionType)
			}
		}
		prefix := "[L2黄金路径] "
		if src == "user_demo" {
			prefix = "[L2用户示范] "
		}
		hints = append(hints, prefix+strings.Join(seq, " → "))
		ids = append(ids, id)
	}
	return hints, ids
}

// saveVerifiedGoldenDemo enforces the strict L2 anti-pollution write gate:
// ONLY clean VERIFIED_DONE trajectories (zero unresolved stalls) or user demos
// that led to verified completion may enter control_memory_demos.
// saveVerifiedGoldenDemo enforces the strict L2 consent, tenant/device isolation, and
// anti-pollution write gate: ONLY consented (trainerConsent distill), clean VERIFIED_DONE
// trajectories (zero unresolved stalls, zero holds) may enter control_memory_demos.
func (c *controlPlane) saveVerifiedGoldenDemo(ctx context.Context, tx *sql.Tx, t *planV2Trace) error {
	return c.saveVerifiedGoldenDemoInternal(ctx, tx, t, true)
}

func (c *controlPlane) saveVerifiedGoldenDemoInternal(ctx context.Context, tx *sql.Tx, t *planV2Trace, requireWitness bool) error {
	if tx == nil || t == nil || t.State != stateVerified || t.HadHold {
		return nil
	}
	if t.TenantID == "" || t.DeviceID == "" {
		return nil
	}
	if !c.trainerConsentInternal(ctx, tx, t, "distill", requireWitness) {
		return nil
	}
	targetPkg, targetVer := effectiveTargetPackage(t)
	if targetPkg == "" || planV2Dashboard(targetPkg) || trainingSensitivePkg.MatchString(targetPkg) {
		return nil
	}
	intent := t.TrainerExpIntent
	if intent == "" && t.TrainerContext != nil {
		intent = t.TrainerContext.Intent
	}
	if intent == "" {
		if targetPkg == "com.hpbr.bosszhipin" {
			intent = "recruitment"
		} else {
			intent = "navigation"
		}
	}
	now := c.now().Unix()

	// 1. Persist verified user demonstration strictly scoped to (tenant_id, device_id).
	if len(t.UserDemos) > 0 {
		clean := sanitizeUserDemoSteps(t.UserDemos)
		if len(clean) > 0 {
			b, err := json.Marshal(clean)
			if err == nil && len(b) <= 2048 {
				id := demoIDFor("user_demo", t.TenantID, t.DeviceID, targetPkg, intent, string(b))
				_, err = tx.ExecContext(ctx, `INSERT INTO control_memory_demos
 (demo_id,source,tenant_id,device_id,package_name,app_version,intent,goal_pattern,steps_json,status,confidence,created_at,updated_at)
 VALUES(?,'user_demo',?,?,?,?,?,?,?,'active',88,?,?)
 ON CONFLICT(demo_id) DO UPDATE SET
  confidence=CASE WHEN status='banned' THEN confidence ELSE MIN(98, confidence+4) END,
  status=CASE WHEN status IN ('banned','trusted') THEN status ELSE 'active' END,
  updated_at=excluded.updated_at`,
					id, t.TenantID, t.DeviceID, targetPkg, targetVer, intent, intent+":user_demo", string(b), now, now)
				if err != nil {
					return err
				}
			}
		}
	}

	// 2. Persist clean golden trajectory only if zero sustained stall and >= 2 clean structural steps.
	if t.ConsecutiveNoEffect > 0 || t.HadHold {
		return nil
	}
	san := separateSensitiveForTraining(t)
	if !san.CompletedClean || len(san.CleanSteps) < 2 {
		return nil
	}
	limit := min(len(san.CleanSteps), 12)
	steps := make([]planV2DemoStep, 0, limit)
	for _, st := range san.CleanSteps[:limit] {
		res := st.TargetResource
		if res == "" && st.TapGrid != "" {
			res = st.TapGrid
		}
		steps = append(steps, planV2DemoStep{
			ActionType:     st.ActionType,
			AppPackage:     st.AppPackage,
			TargetResource: res,
		})
	}
	b, err := json.Marshal(steps)
	if err != nil || len(b) > 2048 {
		return nil
	}
	id := demoIDFor("golden_run", t.TenantID, t.DeviceID, targetPkg, intent, string(b))
	_, err = tx.ExecContext(ctx, `INSERT INTO control_memory_demos
 (demo_id,source,tenant_id,device_id,package_name,app_version,intent,goal_pattern,steps_json,status,confidence,created_at,updated_at)
 VALUES(?,'golden_run',?,?,?,?,?,?,?,'active',78,?,?)
 ON CONFLICT(demo_id) DO UPDATE SET
  confidence=CASE WHEN status='banned' THEN confidence ELSE MIN(96, confidence+3) END,
  updated_at=excluded.updated_at`,
		id, t.TenantID, t.DeviceID, targetPkg, targetVer, intent, intent+":golden", string(b), now, now)
	return err
}

// recordMemoryOutcomes closes the real-time feedback loop for BOTH L2 demos and L3 experiences:
//   - Increments hits + successes/failures on terminal completion
//   - Adjusts confidence (+3 on VERIFIED_DONE, -12 on FAILED/NO_PROGRESS)
//   - Immediately demotes active cards with failures >= 2 and success rate < 50%
//   - Writes verified clean trajectories into L2 golden memory
func (c *controlPlane) recordMemoryOutcomes(ctx context.Context, tx *sql.Tx, t *planV2Trace, state string) error {
	if tx == nil || t == nil || state == stateHuman {
		return nil
	}
	if err := c.recordFailureReflectionOutcomes(ctx, tx, t, state); err != nil {
		return err
	}
	if state == stateCancelled {
		return nil
	}
	succeeded := state == stateVerified
	infraFailure := t.FailureCode == "STEP_LIMIT" ||
		t.FailureCode == "MODEL_PROPOSAL_REJECTED" ||
		t.FailureCode == "MODEL_EMPTY_OUTPUT" ||
		t.FailureCode == "INVALID_PLAN_REPLY" ||
		t.FailureCode == "MODEL_CONTEXT_LIMIT" ||
		t.FailureCode == "MODEL_QUOTA_EXHAUSTED" ||
		t.FailureCode == "MODEL_BUDGET_EXHAUSTED" ||
		t.FailureCode == "NEED_HUMAN" ||
		t.FailureCode == "STALL_NEED_HUMAN" ||
		t.FailureCode == "USER_INPUT_NEEDED" ||
		t.FailureCode == "EXPLORE_BUDGET_EXHAUSTED" ||
		strings.HasPrefix(t.FailureCode, "MODEL_UPSTREAM_")
	failed := state == stateFailed && !infraFailure
	now := c.now().Unix()

	// Update L3 experiences (fixes P0-4 dead-code demotion bug!)
	for _, expID := range t.RecalledExpIDs {
		if expID == "" {
			continue
		}
		if succeeded {
			if _, err := tx.ExecContext(ctx, `UPDATE control_trainer_experiences
 SET hits=hits+1, successes=successes+1, confidence=MIN(98, confidence+3), updated_at=?
 WHERE exp_id=? AND status IN ('active','trusted')`, now, expID); err != nil {
				return err
			}
		} else if failed {
			if _, err := tx.ExecContext(ctx, `UPDATE control_trainer_experiences
 SET hits=hits+1, failures=failures+1,
     confidence=MAX(0, confidence-12),
     status=CASE WHEN status='active' AND (failures+1)>=2 AND (successes*2)<(hits+1) THEN 'demoted' ELSE status END,
     updated_at=?
 WHERE exp_id=? AND status IN ('active','trusted')`, now, expID); err != nil {
				return err
			}
		}
	}

	// Update L2 demos
	for _, demoID := range t.RecalledDemoIDs {
		if demoID == "" {
			continue
		}
		if succeeded {
			if _, err := tx.ExecContext(ctx, `UPDATE control_memory_demos
 SET hits=hits+1, successes=successes+1, confidence=MIN(98, confidence+3), updated_at=?
 WHERE demo_id=? AND status IN ('active','trusted')`, now, demoID); err != nil {
				return err
			}
		} else if failed {
			if _, err := tx.ExecContext(ctx, `UPDATE control_memory_demos
 SET hits=hits+1, failures=failures+1,
     confidence=MAX(0, confidence-12),
     status=CASE WHEN status='active' AND (failures+1)>=2 AND (successes*2)<(hits+1) THEN 'demoted' ELSE status END,
     updated_at=?
 WHERE demo_id=? AND status IN ('active','trusted')`, now, demoID); err != nil {
				return err
			}
		}
	}

	if succeeded {
		return c.saveVerifiedGoldenDemo(ctx, tx, t)
	}
	return nil
}
