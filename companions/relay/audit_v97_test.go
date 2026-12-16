package main

import (
	"context"
	"path/filepath"
	"testing"
	"time"
)

// TestP0_2_PreflightAndNoChangeSupportNewGestures verifies double_tap, drag, multi_touch, home
// are accepted by requiresPreflight() and acceptsNoChange() instead of triggering 409 deadlocks.
func TestP0_2_PreflightAndNoChangeSupportNewGestures(t *testing.T) {
	for _, act := range []string{"double_tap", "drag", "multi_touch", "home"} {
		p := planV2Pending{Action: act, Checked: true}
		if !p.requiresPreflight() {
			t.Fatalf("expected requiresPreflight()=true for %s", act)
		}
		if !p.acceptsNoChange(&planV2Receipt{Reason: "NOT_ISSUED"}) {
			t.Fatalf("expected acceptsNoChange(NOT_ISSUED)=true for %s", act)
		}
		if !p.acceptsNoChange(&planV2Receipt{Reason: "NO_EFFECT"}) {
			t.Fatalf("expected acceptsNoChange(NO_EFFECT)=true for %s", act)
		}
	}
}

// TestP0_1_PureVisionCoordinatesEnforceProtectedTarget verifies that pure-vision (x, y)
// gestures without target_ref reverse-lookup in.Controls and block S1/S2 when overrides are OFF,
// while allowing execution when owner enables S1+S2+S3 overrides.
func TestP0_1_PureVisionCoordinatesEnforceProtectedTarget(t *testing.T) {
	c := &controlPlane{redeemKey: []byte("test-key")}
	in := &planV2Input{
		perceptionV33: perceptionV33{Level: "L2"},
		Package:       "com.example.shop",
		Capabilities:  []string{"tap", "drag", "multi_touch"},
		Controls: []planV2Node{
			{Ref: "e1", Role: "Button", Text: "确认支付", Bounds: []int{400, 800, 900, 920}, Clickable: true},
			{Ref: "e2", Role: "TextView", Text: "商品详情", Bounds: []int{50, 100, 500, 220}, Clickable: true},
		},
	}
	run := &planV2Run{Offered: in}
	xPay, yPay := 650, 860
	code := c.checkPlanV2Action(in, run, planV2Action{Type: "tap", X: &xPay, Y: &yPay})
	if code != "PROTECTED_TARGET" {
		t.Fatalf("expected PROTECTED_TARGET for pure-vision tap on payment button, got %q", code)
	}
	// Ordinary button coordinate passes cleanly.
	xNorm, yNorm := 200, 150
	if code := c.checkPlanV2Action(in, run, planV2Action{Type: "tap", X: &xNorm, Y: &yNorm}); code != "" {
		t.Fatalf("expected ordinary pure-vision tap allowed, got %q", code)
	}
	// When owner enables S1+S2+S3 overrides, payment coordinate is allowed.
	in.SafetyOverrideS1, in.SafetyOverrideS2, in.SafetyOverrideS3 = true, true, true
	if code := c.checkPlanV2Action(in, run, planV2Action{Type: "tap", X: &xPay, Y: &yPay}); code != "" {
		t.Fatalf("expected S1+S2+S3 override to allow payment tap, got %q", code)
	}
}

// TestP0_3_PureVisionCycleMACAndVisualPageHash verifies pure-vision coordinates produce
// non-empty navigation MACs and empty-tree L2 screenshots hash image bytes instead of false Unchanged.
func TestP0_3_PureVisionCycleMACAndVisualPageHash(t *testing.T) {
	c := &controlPlane{redeemKey: []byte("test-key")}
	tr := &planV2Trace{TaskID: "task_11111111111111111111111111111111", Revision: 1, PageMAC: "pmac1"}
	x, y := 500, 600
	in := &planV2Input{TaskID: tr.TaskID, Package: "com.game.canvas", Version: "1", perceptionV33: perceptionV33{Level: "L2", Image: transientJPEG("frame_a_bytes")}}
	mac := c.planV2NavigationMAC(tr, in, planV2Action{Type: "tap", X: &x, Y: &y})
	if mac == "" {
		t.Fatalf("expected non-empty navigation MAC for pure-vision tap")
	}
	c.markPlanV2Progress(in, tr)
	in2 := &planV2Input{TaskID: tr.TaskID, Package: "com.game.canvas", Version: "1", perceptionV33: perceptionV33{Level: "L2", Image: transientJPEG("frame_b_bytes")}, Receipt: &planV2Receipt{ActionID: "act_1", Result: "APPLIED"}}
	c.markPlanV2Progress(in2, tr)
	if tr.Unchanged {
		t.Fatalf("expected distinct L2 screenshots with empty Controls to have Unchanged=false")
	}
}

// TestCap1_FuzzyAppMatchAndCrystallize verifies seed + SQLite alias matching and crystallization.
func TestCap1_FuzzyAppMatchAndCrystallize(t *testing.T) {
	store, err := openControlStore(context.Background(), filepath.Join(t.TempDir(), "control.db"), "owner-secret")
	if err != nil {
		t.Fatalf("openControlStore: %v", err)
	}
	defer store.db.Close()
	c := newControlPlane(store, "owner-secret", "https://example.invalid", "", nil)
	catalog := []planV2CatalogApp{
		{Package: "com.xingin.xhs", Label: "小红书"},
		{Package: "tv.danmaku.bili", Label: "哔哩哔哩"},
		{Package: "com.example.custom", Label: "极速笔记"},
	}
	app, alias, src, ok := c.resolveFuzzyApp(context.Background(), "帮我打开 XHS 搜一下露营攻略", catalog, false)
	if !ok || app.Package != "com.xingin.xhs" || src != "seed" || alias != "xhs" {
		t.Fatalf("expected seed match for XHS -> com.xingin.xhs, got ok=%v pkg=%s src=%s alias=%s", ok, app.Package, src, alias)
	}
	// Crystallize a custom alias and verify Tier 2 SQLite cache hit.
	tx, err := store.db.BeginTx(context.Background(), nil)
	if err != nil {
		t.Fatalf("begin tx: %v", err)
	}
	if err := c.crystallizeAppAlias(context.Background(), tx, "速记本", "com.example.custom", "llm"); err != nil {
		t.Fatalf("crystallizeAppAlias: %v", err)
	}
	if err := tx.Commit(); err != nil {
		t.Fatalf("commit: %v", err)
	}
	app2, _, src2, ok2 := c.resolveFuzzyApp(context.Background(), "打开速记本看看", catalog, false)
	if !ok2 || app2.Package != "com.example.custom" || src2 != "cache" {
		t.Fatalf("expected SQLite cache match for 速记本, got ok=%v pkg=%s src=%s", ok2, app2.Package, src2)
	}
}

// TestCap3_ExploreBudgetAndReadOnlyFence verifies default explore mode (30-40 budget) and read-only write fence.
func TestCap3_ExploreBudgetAndReadOnlyFence(t *testing.T) {
	if got := clampExploreBudget(3); got != 30 {
		t.Fatalf("expected min explore budget 30, got %d", got)
	}
	if got := clampExploreBudget(99); got != 40 {
		t.Fatalf("expected max explore budget 40, got %d", got)
	}
	if enter, budget, reason := shouldEnterExploreMode("打开系统设置查看剩余存储空间", true); !enter || budget < 30 || budget > 40 || reason != "readonly_explore" {
		t.Fatalf("expected default readonly_explore without trigger keywords and budget 30-40, got enter=%v budget=%d reason=%s", enter, budget, reason)
	}
	if enter, budget, reason := shouldEnterExploreMode("打开系统设置", true); !enter || budget < 30 || budget > 40 || reason != "default_write_explore" {
		t.Fatalf("expected default explore without trigger keywords and budget 30-40, got enter=%v budget=%d reason=%s", enter, budget, reason)
	}
	if enter, budget, reason := shouldEnterExploreMode("在BOSS直聘搜索C++实习生并点击立即沟通投递40次", false); !enter || budget != 40 || reason != "default_write_explore" {
		t.Fatalf("expected write task to enter default_write_explore with budget 40, got enter=%v budget=%d reason=%s", enter, budget, reason)
	}
	tr := &planV2Trace{Explore: &planV2ExploreState{Active: true, Budget: 35, Used: 2}}
	in := &planV2Input{
		Controls: []planV2Node{
			{Ref: "e1", Role: "Button", Text: "删除全部", Bounds: []int{100, 100, 300, 200}, Clickable: true},
			{Ref: "e2", Role: "EditText", Text: "搜索职位", Bounds: []int{100, 300, 800, 400}, Editable: true},
		},
	}
	xDel, yDel := 200, 150
	if blocked, _ := exploreFenceBlocks(in, tr, planV2Action{Type: "tap", X: &xDel, Y: &yDel}); !blocked {
		t.Fatalf("expected explore read-only fence to block pure-vision tap on 删除全部")
	}
	xSearch, ySearch := 400, 350
	if blocked, _ := exploreFenceBlocks(in, tr, planV2Action{Type: "input_text", X: &xSearch, Y: &ySearch, Text: "C++"}); blocked {
		t.Fatalf("expected explore mode to allow search input_text")
	}
}

// TestCap4_LayeredMemoryWriteGateAndFailureDemotion verifies P0-4 fixes:
// 1. Failed runs NEVER write L2 golden demos
// 2. Verified runs write L2 golden/user demos
// 3. Repeated failures on recalled L2 demos & L3 experiences auto-demote them immediately.
func TestCap4_LayeredMemoryWriteGateAndFailureDemotion(t *testing.T) {
	store, err := openControlStore(context.Background(), filepath.Join(t.TempDir(), "control.db"), "owner-secret")
	if err != nil {
		t.Fatalf("openControlStore: %v", err)
	}
	defer store.db.Close()
	c := newControlPlane(store, "owner-secret", "https://example.invalid", "", nil)
	ctx := context.Background()

	// Seed an active L3 experience and an active L2 demo.
	tx, _ := store.db.BeginTx(ctx, nil)
	now := time.Now().Unix()
	created, err := upsertTrainerExperience(ctx, tx, "shortcut", "com.example.app", "1", "search", "search:path", "点击搜索框", "active", 80, now)
	if err != nil || !created {
		t.Fatalf("upsertTrainerExperience: created=%v err=%v", created, err)
	}
	expHints, expIDs := recallTrainerExperiencesWithIDs(ctx, tx, "com.example.app", "search")
	if len(expHints) != 1 || len(expIDs) != 1 {
		t.Fatalf("expected 1 recalled experience, got %d / %d", len(expHints), len(expIDs))
	}
	// Failed run must NOT write L2 golden demo, and 2 failed runs must auto-demote L3 experience.
	failedTrace := &planV2Trace{
		State:            stateFailed,
		FailureCode:      "NO_PROGRESS",
		EntryPackage:     "com.example.app",
		EntryVersion:     "1",
		TrainerExpIntent: "search",
		RecalledExpIDs:   expIDs,
		Steps: []planV2TraceStep{
			{ActionType: "tap", AppPackage: "com.example.app", TargetResource: "com.example.app:id/btn", Result: "APPLIED"},
			{ActionType: "tap", AppPackage: "com.example.app", TargetResource: "com.example.app:id/btn2", Result: "APPLIED"},
		},
	}
	if err := c.recordMemoryOutcomes(ctx, tx, failedTrace, stateFailed); err != nil {
		t.Fatalf("recordMemoryOutcomes #1: %v", err)
	}
	if err := c.recordMemoryOutcomes(ctx, tx, failedTrace, stateFailed); err != nil {
		t.Fatalf("recordMemoryOutcomes #2: %v", err)
	}
	var expStatus string
	var hits, failures int
	if err := tx.QueryRowContext(ctx, `SELECT status, hits, failures FROM control_trainer_experiences WHERE exp_id=?`, expIDs[0]).
		Scan(&expStatus, &hits, &failures); err != nil {
		t.Fatalf("query exp: %v", err)
	}
	if expStatus != "demoted" || hits != 2 || failures != 2 {
		t.Fatalf("expected auto-demoted experience after 2 failures, got status=%s hits=%d failures=%d", expStatus, hits, failures)
	}
	var demoCount int
	_ = tx.QueryRowContext(ctx, `SELECT COUNT(*) FROM control_memory_demos`).Scan(&demoCount)
	if demoCount != 0 {
		t.Fatalf("failed trace must NOT write L2 memory demo, got %d", demoCount)
	}

	// Verified run with user demo writes L2 memory cleanly (scoped by tenant+device & consent).
	if _, err := tx.ExecContext(ctx, `INSERT OR IGNORE INTO control_users(id) VALUES('u_v97')`); err != nil {
		t.Fatal(err)
	}
	if _, err := tx.ExecContext(ctx, `INSERT OR IGNORE INTO control_devices(id,user_id,fingerprint_hash,token_hash,revoked,tenant_id)
 VALUES('dev_v97','u_v97','fpv97','thv97',0,'default')`); err != nil {
		t.Fatal(err)
	}
	verifiedTrace := &planV2Trace{
		Revision:         1,
		TenantID:         "default",
		DeviceID:         "dev_v97",
		ExperienceV1:     true,
		ExperienceOn:     true,
		State:            stateVerified,
		EntryPackage:     "com.example.app",
		EntryVersion:     "1",
		TrainerExpIntent: "search",
		UserDemos:        []planV2DemoStep{{ActionType: "tap", AppPackage: "com.example.app", TargetResource: "com.example.app:id/filter_btn"}},
		Steps: []planV2TraceStep{
			{ActionType: "open_app", AppPackage: "com.example.app", Result: "APPLIED"},
			{ActionType: "tap", AppPackage: "com.example.app", TargetResource: "com.example.app:id/search_btn", Result: "APPLIED"},
		},
	}
	if err := c.saveVerifiedGoldenDemoInternal(ctx, tx, verifiedTrace, false); err != nil {
		t.Fatalf("saveVerifiedGoldenDemoInternal verified: %v", err)
	}
	demos, demoIDs := recallMemoryDemos(ctx, tx, "default", "dev_v97", "com.example.app", "search")
	if len(demos) == 0 || len(demoIDs) == 0 {
		t.Fatalf("expected recalled L2 demo after verified run")
	}
	_ = tx.Commit()
}

// TestP1_1_VisionCacheTurnByteAccounting verifies Turns are accounted in totalBytes and cleaned on Delete.
func TestP1_1_VisionCacheTurnByteAccounting(t *testing.T) {
	vc := newPlanV2VisionCache(time.Now)
	vc.PutTurn("task_1", cachedTurnMemory{Step: 1, UserSummary: "app=demo", ThoughtSummary: "checking list", ActionSummary: `{"action_type":"swipe"}`})
	tasks, _, bytes := vc.Stats()
	if tasks != 1 || bytes <= 0 {
		t.Fatalf("expected non-zero byte accounting for Turns, got tasks=%d bytes=%d", tasks, bytes)
	}
	vc.Delete("task_1")
	tasks, _, bytes = vc.Stats()
	if tasks != 0 || bytes != 0 {
		t.Fatalf("expected zero bytes after Delete, got tasks=%d bytes=%d", tasks, bytes)
	}
}
