package main

import (
	"context"
	"net/http"
	"path/filepath"
	"testing"
	"time"
)

func TestStage4AntiBanSyncAndRiskControlPrecision(t *testing.T) {
	cfg := defaultPlanV2RuntimeConfig()
	if cfg.ConfigVersion != 3 {
		t.Fatalf("expected ConfigVersion=3, got %d", cfg.ConfigVersion)
	}
	ab := cfg.AntiBan
	if ab == nil {
		t.Fatal("expected non-nil anti_ban_profile")
	}
	if ab.BrowsePaceMinMs != 2000 || ab.BrowsePaceMaxMs != 6000 {
		t.Fatalf("expected 2-6s click interval, got %d..%d", ab.BrowsePaceMinMs, ab.BrowsePaceMaxMs)
	}
	for name, pair := range map[string][2]int64{
		"hesitation":    {ab.HesitationMinMs, ab.HesitationMaxMs},
		"delivery_read": {ab.DeliveryReadMinMs, ab.DeliveryReadMaxMs},
		"post_delivery": {ab.PostDeliveryMinMs, ab.PostDeliveryMaxMs},
		"batch_rest":    {ab.BatchRestMinMs, ab.BatchRestMaxMs},
		"skip_dwell":    {ab.SkipDetailDwellMinMs, ab.SkipDetailDwellMaxMs},
	} {
		if pair[0] != 4000 || pair[1] != 10000 {
			t.Fatalf("%s expected unified 4-10s simulated wait, got %d..%d", name, pair[0], pair[1])
		}
	}

	// False-positive cases: JD duty description, negation, long paragraph (> 60 runes).
	benignScreens := []*planV2Input{
		{
			Package:  "com.hpbr.bosszhipin",
			Controls: []planV2Node{{Text: "岗位职责：负责账号异常申诉工单的处理与客户沟通"}},
		},
		{
			Package:  "com.hpbr.bosszhipin",
			Controls: []planV2Node{{Text: "系统检测完成，没有发现账号异常"}},
		},
		{
			Package: "com.hpbr.bosszhipin",
			Controls: []planV2Node{{
				Text: "这是一段超过六十个字的详细岗位描述正文内容，里面提到工作职责包括协助风控团队分析账号异常日志、优化C++后台服务稳定性以及编写自动化监控脚本，绝不应当误判为平台弹窗风控。",
			}},
		},
	}
	for i, screen := range benignScreens {
		if isRiskControlScreen(screen) {
			t.Fatalf("benign screen #%d falsely triggered isRiskControlScreen: %q", i, screen.Controls[0].Text)
		}
	}

	// Genuine short risk-control / CAPTCHA modals MUST still trigger immediately.
	realRiskScreens := []*planV2Input{
		{
			Package:  "com.hpbr.bosszhipin",
			Controls: []planV2Node{{Text: "账号异常，请完成安全验证"}},
		},
		{
			Package:  "com.hpbr.bosszhipin",
			Controls: []planV2Node{{Text: "请向右滑动完成验证"}},
		},
		{
			Package:  "com.hpbr.bosszhipin",
			Controls: []planV2Node{{Text: "操作过于频繁，请稍后再试"}},
		},
	}
	for i, screen := range realRiskScreens {
		if !isRiskControlScreen(screen) {
			t.Fatalf("real risk screen #%d failed to trigger isRiskControlScreen: %q", i, screen.Controls[0].Text)
		}
	}
}

func TestStage4DurableHoldSurvives45MinutesInOrchestrationCleanup(t *testing.T) {
	ctx := context.Background()
	store, err := openControlStore(ctx, filepath.Join(t.TempDir(), "control.db"), "stage4-test-key-0123456789abcdef")
	if err != nil {
		t.Fatalf("openControlStore: %v", err)
	}
	defer store.db.Close()

	base := time.Date(2026, 12, 17, 10, 0, 0, 0, time.UTC)
	taskID := "task_durable_hold_45m"
	seedRunningTask(t, store, taskID, "dev_stage4")
	if _, err := store.db.ExecContext(ctx, `UPDATE control_tasks SET status='PAUSED_FOR_HUMAN' WHERE id=?`, taskID); err != nil {
		t.Fatalf("update status: %v", err)
	}
	// Durable hold granted 4 hours (240 minutes).
	tx, err := store.db.BeginTx(ctx, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err := storeHumanHoldTx(ctx, tx, taskID, "captcha", "", base, 4*time.Hour); err != nil {
		tx.Rollback()
		t.Fatalf("storeHumanHoldTx: %v", err)
	}
	if err := tx.Commit(); err != nil {
		t.Fatal(err)
	}

	// At +45 minutes (> legacy 30m defaultHumanHoldTimeout), task MUST NOT be circuit-broken!
	expired, err := circuitBreakExpiredHolds(ctx, store.db, base.Add(45*time.Minute))
	if err != nil {
		t.Fatalf("circuitBreakExpiredHolds(+45m): %v", err)
	}
	if expired != 0 {
		t.Fatalf("expected 0 expired holds at +45m for 4h durable hold, got %d", expired)
	}
	var status string
	if err := store.db.QueryRowContext(ctx, `SELECT status FROM control_tasks WHERE id=?`, taskID).Scan(&status); err != nil {
		t.Fatal(err)
	}
	if status != stateHuman {
		t.Fatalf("expected task to remain PAUSED_FOR_HUMAN at +45m, got %s", status)
	}

	// At +4h1m (> 4h timeout_at), task MUST expire cleanly.
	expired, err = circuitBreakExpiredHolds(ctx, store.db, base.Add(4*time.Hour+time.Minute))
	if err != nil {
		t.Fatalf("circuitBreakExpiredHolds(+4h1m): %v", err)
	}
	if expired != 1 {
		t.Fatalf("expected 1 expired hold at +4h1m, got %d", expired)
	}
}

func TestStage4DynamicAppAppendAndSteeringResetCounters(t *testing.T) {
	ctx := context.Background()
	store, err := openControlStore(ctx, filepath.Join(t.TempDir(), "control.db"), "stage4-test-key-0123456789abcdef")
	if err != nil {
		t.Fatalf("openControlStore: %v", err)
	}
	defer store.db.Close()

	base := time.Date(2026, 12, 17, 11, 0, 0, 0, time.UTC)
	cp := &controlPlane{
		store:     store,
		redeemKey: []byte("stage4-test-secret-0123456789abc"),
		now:       func() time.Time { return base },
	}
	taskID := "task_stage4_dyn_steer"
	seedRunningTask(t, store, taskID, "dev_stage4_dyn")
	if _, err := store.db.ExecContext(ctx,
		`INSERT INTO control_plan_v2(task_id,trace_json,state,step_no,pending_json,binding_hash) VALUES(?,'{}','RUNNING',1,'{}',?)`,
		taskID, digest("bind"),
	); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.ExecContext(ctx,
		`INSERT INTO control_general_routes(task_id,task_key,app_package,anchor,action,forbid_json) VALUES(?,'tk_stage4','com.android.settings','root','open_app','[]')`,
		taskID,
	); err != nil {
		t.Fatal(err)
	}

	app1 := planV2App{Package: "com.android.settings", Label: "设置", Version: "1", Signer: "sig1"}
	app2 := planV2App{Package: "com.hpbr.bosszhipin", Label: "BOSS直聘", Version: "14", Signer: "sig2"}
	in1 := &planV2Input{
		TaskID: taskID, Step: 1, Goal: "打开应用并查找内容", Package: app1.Package,
		Apps: []planV2App{app1}, Capabilities: []string{"tap", "open_app", "wait"},
	}
	run := &planV2Run{
		Step:    1,
		Created: base.Unix(),
		Trace: planV2Trace{
			TaskID: taskID, State: stateRunning, Revision: 1, Durable: true,
			ConsecutiveWaits: 3, ConsecutiveNoEffect: 2, ConsecutiveReflections: 2,
			Unchanged: true, PagePeriod: 2, PageCycleSince: 2,
			Steps: []planV2TraceStep{{Number: 1, ActionType: "open_app", Result: "APPLIED"}},
		},
		Session: &planV2Session{
			ID: "cp_initial_01", ExpiresAt: base.Add(2 * time.Hour).Unix(),
			Tree: planV2GoalTree{Original: in1.Goal, Apps: 1, Scope: cp.planV2Scope(in1)},
		},
		Pending: planV2Pending{ID: "act_01", Action: "open_app", Checked: true, Checkpoint: &planV2Checkpoint{ReadyAt: base.UnixMilli() - 1000}},
	}
	sealedTree, err := cp.sealPlanV2Memory(run.Trace, "tree", run.Session.ID, run.Session.Tree)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.ExecContext(ctx,
		`INSERT INTO control_plan_v2_checkpoint(task_id,checkpoint_id,goal_revision_id,step_no,page_mac,expires_at,replans,goal_tree) VALUES(?,?,?,?,?,?,?,?)`,
		taskID, run.Session.ID, 1, 1, "mac0", run.Session.ExpiresAt, 0, sealedTree,
	); err != nil {
		t.Fatal(err)
	}

	// 1. Dynamic app append WITHOUT RevisionNote: must succeed (no PLAN_CHANGED_OR_EXPIRED) when prefix matches.
	inDyn := &planV2Input{
		TaskID: taskID, Step: 2, Goal: in1.Goal, Package: app2.Package,
		CheckpointID: run.Session.ID, GoalRevision: 1,
		Apps: []planV2App{app1, app2}, Capabilities: []string{"tap", "open_app", "wait"},
		Receipt: &planV2Receipt{ActionID: "act_01", Result: "APPLIED"},
	}
	req, _ := http.NewRequest("POST", "/api/v1/agent/step", nil)
	tx, err := store.db.BeginTx(ctx, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err := cp.matchPlanV2Session(ctx, tx, req, inDyn, run); err != nil {
		tx.Rollback()
		t.Fatalf("dynamic app append without RevisionNote failed unexpectedly: %v", err)
	}
	if err := cp.advancePlanV2Session(ctx, tx, inDyn, run); err != nil {
		tx.Rollback()
		t.Fatalf("advancePlanV2Session dynamic append failed: %v", err)
	}
	if run.Session.Tree.Apps != 2 {
		tx.Rollback()
		t.Fatalf("expected Tree.Apps updated to 2 after dynamic append, got %d", run.Session.Tree.Apps)
	}

	// 2. Live steering (RevisionNote != "") with client sending CURRENT GoalRevision=1 (never pre-incremented):
	// Relay increments Revision to 2 AND resets ConsecutiveWaits / ConsecutiveNoEffect / ConsecutiveReflections / PagePeriod.
	inSteer := &planV2Input{
		TaskID: taskID, Step: 2, Goal: in1.Goal, Package: app2.Package,
		CheckpointID: run.Session.ID, GoalRevision: 1, RevisionNote: "改去查C++后端岗位",
		Apps: []planV2App{app1, app2}, Capabilities: []string{"tap", "open_app", "wait"},
		Receipt: &planV2Receipt{ActionID: "act_01", Result: "APPLIED"},
	}
	if err := cp.advancePlanV2Session(ctx, tx, inSteer, run); err != nil {
		tx.Rollback()
		t.Fatalf("advancePlanV2Session steering failed: %v", err)
	}
	tx.Rollback()

	if run.Trace.Revision != 2 {
		t.Fatalf("expected Relay to increment Revision to 2, got %d", run.Trace.Revision)
	}
	if run.Trace.ConsecutiveWaits != 0 || run.Trace.ConsecutiveNoEffect != 0 || run.Trace.ConsecutiveReflections != 0 || run.Trace.Unchanged || run.Trace.PagePeriod != 0 {
		t.Fatalf("expected steering to reset all stall/wait counters, got waits=%d noEffect=%d refl=%d unchanged=%v period=%d",
			run.Trace.ConsecutiveWaits, run.Trace.ConsecutiveNoEffect, run.Trace.ConsecutiveReflections, run.Trace.Unchanged, run.Trace.PagePeriod)
	}
}
