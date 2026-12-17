package main

import (
	"context"
	"encoding/base64"
	"net/http"
	"path/filepath"
	"strings"
	"testing"
	"time"
	"unicode/utf8"
)

// TestStage6OfflineFiveScenarioBenchmark verifies end-to-end offline replay behavior across
// five representative real-world scenarios without hitting live external services or devices:
// 1. Game small-icon click miss -> NO_EFFECT guidance -> visual black-to-white panel transition.
// 2. Dynamic app launch appended to scope without PLAN_CHANGED_OR_EXPIRED.
// 3. Long-running durable session 45-minute human hold survival + canonical wire receipts.
// 4. Mid-task steering after consecutive waits resets counters and advances revision cleanly.
// 5. Slimmed prompt byte budget + 240-char progress_note preservation + BOSS JD zero false positive.
func TestStage6OfflineFiveScenarioBenchmark(t *testing.T) {
	t.Run("scenario1_game_click_miss_and_visual_transition", func(t *testing.T) {
		cp := &controlPlane{redeemKey: []byte("stage6-bench-key")}
		black := transientJPEG(base64.StdEncoding.EncodeToString([]byte("\xff\xd8\xff\xe0BLACK_GAME_LOBBY\xff\xd9")))
		white := transientJPEG(base64.StdEncoding.EncodeToString([]byte("\xff\xd8\xff\xe0WHITE_MAIL_PANEL\xff\xd9")))
		trace := planV2Trace{
			TaskID: "task_bench_game",
			Steps:  []planV2TraceStep{{Number: 1, ActionType: "tap", Result: "NO_CHANGE", Reason: "NO_EFFECT"}},
		}
		inMiss := &planV2Input{
			TaskID: "task_bench_game", Step: 2, Goal: "打开游戏邮箱并查看未读邮件",
			Package: "com.tencent.tmgp.cf", Version: "1.0",
			Capabilities:  []string{"tap", "swipe", "back", "wait", "finish"},
			perceptionV33: perceptionV33{Level: "L2", Image: black},
		}
		cp.markPlanV2Progress(inMiss, &trace)
		ctxData := planV2ProjectContext(inMiss, trace, "")
		if !strings.Contains(ctxData.Notice, "画面未发生变化") {
			t.Fatalf("expected explicit NO_EFFECT guidance on game miss, got %q", ctxData.Notice)
		}
		// Second tap succeeds and opens mail panel (black -> white image).
		inOpened := &planV2Input{
			TaskID: "task_bench_game", Step: 3, Goal: inMiss.Goal,
			Package: inMiss.Package, Version: inMiss.Version,
			Capabilities:  inMiss.Capabilities,
			Receipt:       &planV2Receipt{ActionID: "act_2", Result: "APPLIED"},
			perceptionV33: perceptionV33{Level: "L2", Image: white},
		}
		cp.markPlanV2Progress(inOpened, &trace)
		if trace.Unchanged {
			t.Fatal("expected Unchanged=false after game lobby -> mail panel visual transition")
		}
	})

	t.Run("scenario2_dynamic_app_launch_no_stale_error", func(t *testing.T) {
		ctx := context.Background()
		store, err := openControlStore(ctx, filepath.Join(t.TempDir(), "bench2.db"), "stage6-key-0123456789abcdef01234")
		if err != nil {
			t.Fatal(err)
		}
		defer store.db.Close()
		base := time.Date(2026, 12, 17, 12, 0, 0, 0, time.UTC)
		cp := &controlPlane{store: store, redeemKey: []byte("stage6-bench-secret"), now: func() time.Time { return base }}
		taskID := "task_bench_dyn"
		seedRunningTask(t, store, taskID, "dev_bench2")
		if _, err := store.db.ExecContext(ctx,
			`INSERT INTO control_plan_v2(task_id,trace_json,state,step_no,pending_json,binding_hash) VALUES(?,'{}','RUNNING',1,'{}',?)`,
			taskID, digest("bench2"),
		); err != nil {
			t.Fatal(err)
		}
		appA := planV2App{Package: "com.android.settings", Label: "设置", Version: "1", Signer: "s1"}
		appB := planV2App{Package: "com.tencent.mm", Label: "微信", Version: "8", Signer: "s2"}
		in1 := &planV2Input{TaskID: taskID, Step: 1, Goal: "先看设置再打开微信", Package: appA.Package, Apps: []planV2App{appA}}
		run := &planV2Run{
			Step: 1, Created: base.Unix(),
			Trace:   planV2Trace{TaskID: taskID, State: stateRunning, Revision: 1, Durable: true, Steps: []planV2TraceStep{{Number: 1, ActionType: "open_app", Result: "APPLIED"}}},
			Session: &planV2Session{ID: "cp_b2", ExpiresAt: base.Add(time.Hour).Unix(), Tree: planV2GoalTree{Original: in1.Goal, Apps: 1, Scope: cp.planV2Scope(in1)}},
			Pending: planV2Pending{ID: "act_b2", Action: "open_app", Checked: true},
		}
		sealed, err := cp.sealPlanV2Memory(run.Trace, "tree", run.Session.ID, run.Session.Tree)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := store.db.ExecContext(ctx, `INSERT INTO control_plan_v2_checkpoint(task_id,checkpoint_id,goal_revision_id,step_no,page_mac,expires_at,replans,goal_tree) VALUES(?,?,?,?,?,?,?,?)`,
			taskID, run.Session.ID, 1, 1, "m", run.Session.ExpiresAt, 0, sealed); err != nil {
			t.Fatal(err)
		}
		in2 := &planV2Input{
			TaskID: taskID, Step: 2, Goal: in1.Goal, Package: appB.Package,
			CheckpointID: run.Session.ID, GoalRevision: 1, Apps: []planV2App{appA, appB},
			Receipt: &planV2Receipt{ActionID: "act_b2", Result: "APPLIED"},
		}
		req, _ := http.NewRequest("POST", "/api/v1/agent/step", nil)
		tx, _ := store.db.BeginTx(ctx, nil)
		defer tx.Rollback()
		if err := cp.matchPlanV2Session(ctx, tx, req, in2, run); err != nil {
			t.Fatalf("dynamic app append should match cleanly, got %v", err)
		}
	})

	t.Run("scenario3_durable_hold_and_canonical_wire_receipt", func(t *testing.T) {
		ctx := context.Background()
		store, err := openControlStore(ctx, filepath.Join(t.TempDir(), "bench3.db"), "stage6-key-0123456789abcdef01234")
		if err != nil {
			t.Fatal(err)
		}
		defer store.db.Close()
		base := time.Date(2026, 12, 17, 13, 0, 0, 0, time.UTC)
		taskID := "task_bench_hold"
		seedRunningTask(t, store, taskID, "dev_bench3")
		_, _ = store.db.ExecContext(ctx, `UPDATE control_tasks SET status='PAUSED_FOR_HUMAN' WHERE id=?`, taskID)
		tx, _ := store.db.BeginTx(ctx, nil)
		if err := storeHumanHoldTx(ctx, tx, taskID, "captcha", "", base, 4*time.Hour); err != nil {
			tx.Rollback()
			t.Fatal(err)
		}
		_ = tx.Commit()
		n, err := circuitBreakExpiredHolds(ctx, store.db, base.Add(90*time.Minute))
		if err != nil || n != 0 {
			t.Fatalf("expected 4h durable hold alive at +90m, got n=%d err=%v", n, err)
		}
		code, src := planV2Reason(&planV2Receipt{Result: "UNKNOWN", Reason: "EFFECT_NOT_OBSERVED"})
		if code != "EFFECT_NOT_OBSERVED" || src != "device_reported" {
			t.Fatalf("unexpected canonical receipt mapping: %s / %s", code, src)
		}
	})

	t.Run("scenario4_live_steering_resets_waits_and_cycles", func(t *testing.T) {
		cp := &controlPlane{redeemKey: []byte("stage6-bench-steer")}
		tr := planV2Trace{
			TaskID: "task_bench_steer", Durable: true, Revision: 2, RevisionStep: 5,
			ConsecutiveWaits: 3, PagePeriod: 2, PageHistory: []string{"a", "b", "a", "b"},
		}
		in := &planV2Input{TaskID: tr.TaskID, Step: 5, Package: "com.hpbr.bosszhipin", Version: "14"}
		cp.markPlanV2Progress(in, &tr)
		if tr.ConsecutiveWaits != 0 || tr.PagePeriod != 0 || tr.Unchanged {
			t.Fatalf("expected steering boundary to reset counters, got waits=%d period=%d unchanged=%v",
				tr.ConsecutiveWaits, tr.PagePeriod, tr.Unchanged)
		}
	})

	t.Run("scenario5_slimmed_prompt_budget_240char_note_and_boss_precision", func(t *testing.T) {
		if utf8.RuneCountInString(planV2Instruction) > 480 {
			t.Fatalf("planV2Instruction grew too large: %d runes", utf8.RuneCountInString(planV2Instruction))
		}
		longNote := "已浏览8个C++实习岗位:[字节跳动-后台、腾讯-PCG、美团-基础架构、米哈游-引擎、网易-游戏服务、快手-推荐系统、小红书-存储、B站-音视频]；已投递3家:[字节、米哈游、小红书]；当前位于职位列表第2屏，准备继续上滑筛选Linux方向。"
		raw := `{"action_type":"swipe","direction":"up","thought_summary":"继续上滑查看下一批C++岗位卡片","progress_note":"` + longNote + `"}`
		frame := &planV2Input{
			Package:       "com.hpbr.bosszhipin",
			Capabilities:  []string{"tap", "swipe", "drag", "back", "wait", "finish"},
			perceptionV33: perceptionV33{Level: "L2"},
		}
		act, err := parsePlanV2ActionForFrame(raw, frame)
		if err != nil {
			t.Fatalf("parsePlanV2Action failed: %v", err)
		}
		if act.progressNote != longNote {
			t.Fatalf("expected 240-char progress_note preserved intact, got %q", act.progressNote)
		}
		if isRiskControlScreen(&planV2Input{
			Package:  "com.hpbr.bosszhipin",
			Controls: []planV2Node{{Text: "岗位职责：负责账号异常申诉工单处理"}},
		}) {
			t.Fatal("expected zero false positive on BOSS JD containing 账号异常")
		}
	})
}
