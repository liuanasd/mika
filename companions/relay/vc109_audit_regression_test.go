package main

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func setupVC109TestPlane(t *testing.T) (*controlPlane, *controlStore) {
	t.Helper()
	ctx := context.Background()
	st, err := openControlStore(ctx, t.TempDir()+"/control.db", strings.Repeat("k", 32))
	if err != nil {
		t.Fatalf("openControlStore: %v", err)
	}
	t.Cleanup(func() { _ = st.db.Close() })
	c := newControlPlane(st, strings.Repeat("o", 32), "https://relay.example", "", nil)
	if _, err := st.db.ExecContext(ctx, `INSERT OR IGNORE INTO control_workflows(id,version,contract,active)
 VALUES('general_explore',1,X'7B7D',1)`); err != nil {
		t.Fatal(err)
	}
	return c, st
}

// T05 (P1-04): Prohibition / read-only query MUST override positive delivery words,
// and pure-vision bottom CTA delivery taps MUST be blocked by exploreFenceBlocks.
func TestVC109ReadOnlyGoalOverridesPositiveDeliveryWords(t *testing.T) {
	readOnlyGoals := []string{
		"查看我的投递记录，严禁点击立即沟通",
		"打开BOSS直聘浏览C++岗位，不要投递不要发消息",
		"查询申请记录和已沟通列表",
		"浏览招聘信息，do not apply or send messages",
	}
	for _, g := range readOnlyGoals {
		if !isReadOnlyGoal(g) {
			t.Fatalf("expected isReadOnlyGoal=true for %q", g)
		}
	}
	writeGoals := []string{
		"在BOSS直聘搜索C++实习生并点击立即沟通投递40次",
		"打开BOSS直聘，投递c++和linux相关的岗位，投递45次或者运行半小时，立即沟通为一次，不能重复投递同一个公司，招呼语已经写好了。",
		"帮我发消息回复招聘者，不要重复发送给同一个人",
	}
	for _, g := range writeGoals {
		if isReadOnlyGoal(g) {
			t.Fatalf("expected isReadOnlyGoal=false for %q", g)
		}
		if enter, budget, reason := shouldEnterExploreMode(g, true); !enter || budget < 30 || budget > 40 || reason != "default_write_explore" {
			t.Fatalf("expected default_write_explore (30-40) for %q, got enter=%v budget=%d reason=%s", g, enter, budget, reason)
		}
	}

	// Pure-vision bottom CTA tap in read-only explore mode must be blocked even with empty Controls.
	x, y := 625, 954
	in := &planV2Input{
		Goal:    "浏览BOSS直聘C++岗位，严禁投递",
		Package: "com.hpbr.bosszhipin",
	}
	trExplore := &planV2Trace{Explore: &planV2ExploreState{Active: true, Budget: 12}}
	act := planV2Action{
		Type:    "tap",
		X:       &x,
		Y:       &y,
		summary: "点击底部立即沟通发起投递",
	}
	if blocked, _ := exploreFenceBlocks(in, trExplore, act); !blocked {
		t.Fatal("expected exploreFenceBlocks to block pure-vision bottom CTA delivery tap during read-only explore")
	}
	// Normal card tap in middle of screen without write cues stays allowed.
	my := 420
	browseAct := planV2Action{
		Type:    "tap",
		X:       &x,
		Y:       &my,
		summary: "点击查看这条C++岗位详情",
	}
	if blocked, _ := exploreFenceBlocks(in, trExplore, browseAct); blocked {
		t.Fatal("expected exploreFenceBlocks to allow ordinary read-only card tap")
	}
	// Default write-authorized exploration (WriteAllowed=true) must NOT block authorized delivery tap.
	trWriteExplore := &planV2Trace{Explore: &planV2ExploreState{Active: true, Budget: 40, WriteAllowed: true}}
	if blocked, _ := exploreFenceBlocks(in, trWriteExplore, act); blocked {
		t.Fatal("expected default write-authorized explore to allow delivery tap")
	}
}

// T06 (P1-03): Explicit human confirmation/takeover prompts and pure-vision security cues
// must NEVER be overridden by unattendedAutoRecover.
func TestVC109HumanTakeoverNotOverriddenByAutoRecover(t *testing.T) {
	c := &controlPlane{}
	for _, msg := range []string{
		"需要用户本人确认后才能继续",
		"请人工接管并授权隐私协议",
		"请您亲自选择后继续",
		"requires manual confirmation to proceed",
	} {
		if !isSecurityOrAuthSummary(msg) {
			t.Fatalf("expected isSecurityOrAuthSummary=true for %q", msg)
		}
	}

	in := &planV2Input{
		TaskID:       "task_" + strings.Repeat("d", 32),
		Step:         12,
		Package:      "com.hpbr.bosszhipin",
		Capabilities: []string{"tap", "swipe", "back", "home", "open_app", "fail"},
		Apps:         []planV2App{{Package: "com.hpbr.bosszhipin", Version: "14.0", Label: "BOSS直聘"}},
	}
	run := &planV2Run{
		Session: &planV2Session{},
		Trace: planV2Trace{
			AppPackage:       "com.hpbr.bosszhipin",
			reflectionAdvice: "当前纯视觉画面弹出滑块验证码，请交由用户人工完成验证",
			Steps: []planV2TraceStep{
				{Number: 11, ActionType: "tap", AppPackage: "com.hpbr.bosszhipin", Result: "NO_CHANGE"},
			},
		},
	}
	if act, ok := c.unattendedAutoRecover(in, run, "sustained_stall"); ok {
		t.Fatalf("expected pure-vision security reflectionAdvice to block auto-recovery, got %+v", act)
	}
}

// T07 (P1-07): Decoupled anti-ban wait returns explicit wait(duration_ms) without LLM,
// keeps effectful actions strictly within 75s TTL, and allows long wait receipts without
// incrementing ConsecutiveWaits.
func TestVC109DecoupledAntiBanWaitAndStrictEffectTTL(t *testing.T) {
	c, st := setupVC109TestPlane(t)
	ctx := context.Background()
	now := time.Unix(1_700_000_000, 0)
	c.now = func() time.Time { return now }

	if _, err := st.db.ExecContext(ctx, `INSERT INTO control_users(id) VALUES('u_p107')`); err != nil {
		t.Fatal(err)
	}
	if _, err := st.db.ExecContext(ctx, `INSERT INTO control_devices(id,user_id,fingerprint_hash,token_hash,revoked,tenant_id)
 VALUES('dev_p107','u_p107','fp107','th107',0,'default'),('dev_p107_b','u_p107','fp107b','th107b',0,'default')`); err != nil {
		t.Fatal(err)
	}

	// 1) proposeV2 with AntiBanCooldownMs=45000 returns wait(45000) directly without upstream LLM!
	in := &planV2Input{
		TaskID:            "task_" + strings.Repeat("e", 32),
		Step:              5,
		Package:           "com.hpbr.bosszhipin",
		Capabilities:      []string{"tap", "wait", "fail"},
		AntiBanCooldownMs: 45_000,
	}
	run := &planV2Run{
		Session: &planV2Session{ExpiresAt: now.Add(8 * time.Hour).Unix()},
		Trace:   planV2Trace{TaskID: in.TaskID, TenantID: "default", DeviceID: "dev_p107", ProgressNote: "已投递1个"},
	}
	act, err := c.proposeV2(ctx, nil, controlIdentity{}, in, run)
	if err != nil {
		t.Fatalf("proposeV2 anti-ban wait: %v", err)
	}
	if act.Type != "wait" || act.DurationMs != 45_000 || run.Pending.WaitDurationMs != 45_000 {
		t.Fatalf("expected wait(45000), got act=%+v pending.WaitDurationMs=%d", act, run.Pending.WaitDurationMs)
	}

	// Helper to create task + checkpoint + step rows for receivePlanV2 tests.
	insertTask := func(devID, tid, cpID, actID string) {
		if _, err := st.db.ExecContext(ctx, `INSERT INTO control_tasks(id,device_id,request_id,request_hash,workflow_id,workflow_version,input,status,created_at,quota_day,tenant_id)
 VALUES(?,?,?,'rh','general_explore',1,'{}','RUNNING',?,'2026-12-16','default')`, tid, devID, "req_"+tid, now.Unix()); err != nil {
			t.Fatal(err)
		}
		if _, err := st.db.ExecContext(ctx, `INSERT INTO control_plan_v2(task_id,trace_json,state,step_no,pending_json,binding_hash,invalidated)
 VALUES(?,?,'RUNNING',1,'{}',?,0)`, tid, `{}`, strings.Repeat("e", 64)); err != nil {
			t.Fatal(err)
		}
		if _, err := st.db.ExecContext(ctx, `INSERT INTO control_plan_v2_checkpoint(task_id,checkpoint_id,goal_revision_id,step_no,page_mac,expires_at,replans,goal_tree)
 VALUES(?,?,1,1,'',?,0,X'7B7D')`, tid, cpID, now.Add(8*time.Hour).Unix()); err != nil {
			t.Fatal(err)
		}
		if _, err := st.db.ExecContext(ctx, `INSERT INTO control_steps(task_id,step_id,request_hash,started_at,finished)
 VALUES(?,?,'rh',?,1)`, tid, actID, now.Unix()); err != nil {
			t.Fatal(err)
		}
	}

	// 2) Effectful tap receipt arriving at +100s MUST exceed strict 75s window -> UNKNOWN!
	tidTap := "task_" + strings.Repeat("1", 32)
	cpTap := "cp_" + strings.Repeat("1", 32)
	actTap := "act_" + strings.Repeat("1", 32)
	insertTask("dev_p107", tidTap, cpTap, actTap)
	tx1, _ := st.db.BeginTx(ctx, nil)
	defer tx1.Rollback()
	tapRun := &planV2Run{
		Session: &planV2Session{ID: cpTap, ExpiresAt: now.Add(8 * time.Hour).Unix()},
		Step:    1,
		Created: now.Unix(),
		Trace:   planV2Trace{TaskID: tidTap, TenantID: "default", DeviceID: "dev_p107", AppPackage: "com.hpbr.bosszhipin", AppVersion: "14.0", State: stateRunning, StepLimit: 200, Durable: true, Revision: 1},
		Pending: planV2Pending{ID: actTap, Action: "tap", Checked: true, IssuedAt: now.Add(-100 * time.Second).UnixMilli()},
	}
	tapIn := &planV2Input{
		TaskID:  tidTap,
		Step:    2,
		Package: "com.hpbr.bosszhipin",
		Version: "14.0",
		Apps:    []planV2App{{Package: "com.hpbr.bosszhipin", Version: "14.0", Label: "BOSS", Signer: strings.Repeat("a", 64)}},
		Receipt: &planV2Receipt{ActionID: tapRun.Pending.ID, Result: "APPLIED"},
	}
	if err := c.receivePlanV2(ctx, tx1, tapIn, tapRun); err != nil {
		t.Fatalf("receivePlanV2 tap: %v", err)
	}
	_ = tx1.Rollback()
	if tapRun.Trace.State != planV2Unknown {
		t.Fatalf("expected effectful tap at +100s to become UNKNOWN under strict 75s TTL, got %s", tapRun.Trace.State)
	}

	// 3) Explicit anti-ban wait(120000ms) receipt arriving at +130s MUST succeed and NOT increment ConsecutiveWaits!
	tidWait := "task_" + strings.Repeat("2", 32)
	cpWait := "cp_" + strings.Repeat("2", 32)
	actWait := "act_" + strings.Repeat("2", 32)
	insertTask("dev_p107_b", tidWait, cpWait, actWait)
	tx2, _ := st.db.BeginTx(ctx, nil)
	defer tx2.Rollback()
	waitRun := &planV2Run{
		Session: &planV2Session{ID: cpWait, ExpiresAt: now.Add(8 * time.Hour).Unix()},
		Step:    1,
		Created: now.Unix(),
		Trace:   planV2Trace{TaskID: tidWait, TenantID: "default", DeviceID: "dev_p107_b", AppPackage: "com.hpbr.bosszhipin", AppVersion: "14.0", State: stateRunning, StepLimit: 200, Durable: true, Revision: 1},
		Pending: planV2Pending{ID: actWait, Action: "wait", WaitDurationMs: 120_000, IssuedAt: now.Add(-130 * time.Second).UnixMilli()},
	}
	waitIn := &planV2Input{
		TaskID:  tidWait,
		Step:    2,
		Package: "com.hpbr.bosszhipin",
		Version: "14.0",
		Apps:    []planV2App{{Package: "com.hpbr.bosszhipin", Version: "14.0", Label: "BOSS", Signer: strings.Repeat("a", 64)}},
		Receipt: &planV2Receipt{ActionID: waitRun.Pending.ID, Result: "APPLIED"},
	}
	if err := c.receivePlanV2(ctx, tx2, waitIn, waitRun); err != nil {
		t.Fatalf("receivePlanV2 wait: %v", err)
	}
	_ = tx2.Rollback()
	if waitRun.Trace.State != stateRunning || waitRun.Trace.ConsecutiveWaits != 0 {
		t.Fatalf("expected explicit anti-ban wait at +130s to stay RUNNING with ConsecutiveWaits=0, got state=%s waits=%d",
			waitRun.Trace.State, waitRun.Trace.ConsecutiveWaits)
	}
}

// T08 (P1-05): Production auto-trainer & golden demo MUST require independent witness (knowledgeHeadOK).
func TestVC109TrainerEnforcesIndependentWitnessInProduction(t *testing.T) {
	c, st := setupVC109TestPlane(t)
	ctx := context.Background()
	if _, err := st.db.ExecContext(ctx, `INSERT INTO control_users(id) VALUES('u_w1')`); err != nil {
		t.Fatal(err)
	}
	if _, err := st.db.ExecContext(ctx, `INSERT INTO control_devices(id,user_id,fingerprint_hash,token_hash,revoked,tenant_id)
 VALUES('dev_w1','u_w1','fpw1','thw1',0,'default')`); err != nil {
		t.Fatal(err)
	}
	tid := "task_" + strings.Repeat("f", 32)
	tr := planV2Trace{
		TaskID: tid, TenantID: "default", DeviceID: "dev_w1", State: stateVerified,
		Revision: 1, ExperienceV1: true, ExperienceOn: true, ExperienceEpoch: 0,
		AppPackage: "com.hpbr.bosszhipin", AppVersion: "14.010",
		Steps: []planV2TraceStep{
			{Number: 1, ActionType: "swipe", AppPackage: "com.hpbr.bosszhipin", Result: "APPLIED"},
			{Number: 2, ActionType: "tap", AppPackage: "com.hpbr.bosszhipin", Result: "APPLIED", TapX: 500, TapY: 500, HasTapXY: true},
		},
	}
	raw, _ := json.Marshal(tr)
	if _, err := st.db.ExecContext(ctx, `INSERT INTO control_tasks(id,device_id,request_id,request_hash,workflow_id,workflow_version,input,status,created_at,quota_day,tenant_id)
 VALUES(?,'dev_w1','req_w1','rh','general_explore',1,'{}','VERIFIED_DONE',1000,'2026-12-16','default')`, tid); err != nil {
		t.Fatal(err)
	}
	if _, err := st.db.ExecContext(ctx, `INSERT INTO control_plan_v2(task_id,trace_json,state,step_no,pending_json,binding_hash,invalidated)
 VALUES(?,?,'VERIFIED_DONE',2,'{}',?,0)`, tid, string(raw), strings.Repeat("f", 64)); err != nil {
		t.Fatal(err)
	}

	// Without configured independent witness file, production runPrivateAutoTrainerCycle MUST skip distillation.
	stats, err := c.runPrivateAutoTrainerCycle(ctx)
	if err != nil {
		t.Fatalf("runPrivateAutoTrainerCycle: %v", err)
	}
	if stats.RunsScanned != 0 || stats.CreatedShortcuts != 0 || stats.CreatedAssets != 0 {
		t.Fatalf("expected 0 runs distilled without valid independent witness, got %+v", stats)
	}

	// Production saveVerifiedGoldenDemo MUST also enforce witness and skip insert.
	tx, _ := st.db.BeginTx(ctx, nil)
	if err := c.saveVerifiedGoldenDemo(ctx, tx, &tr); err != nil {
		t.Fatalf("saveVerifiedGoldenDemo: %v", err)
	}
	_ = tx.Commit()
	var demoCnt int
	_ = st.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM control_memory_demos`).Scan(&demoCnt)
	if demoCnt != 0 {
		t.Fatalf("expected 0 golden demos saved without valid independent witness, got %d", demoCnt)
	}
}

// T09 (P1-06): Tenant + device isolation for L2 golden demos, consent gate on recallDesensitizedAppTips,
// and coordinate quantization + label stripping in sanitizeUserDemoSteps.
func TestVC109TenantAndDeviceIsolationForMemoryDemosAndAppTips(t *testing.T) {
	c, st := setupVC109TestPlane(t)
	ctx := context.Background()
	if _, err := st.db.ExecContext(ctx, `INSERT INTO control_users(id) VALUES('u_iso1'),('u_iso2')`); err != nil {
		t.Fatal(err)
	}
	if _, err := st.db.ExecContext(ctx, `INSERT INTO control_devices(id,user_id,fingerprint_hash,token_hash,revoked,tenant_id)
 VALUES('dev_A','u_iso1','fpA','thA',0,'tenant_A'),('dev_B','u_iso2','fpB','thB',0,'tenant_B')`); err != nil {
		t.Fatal(err)
	}

	// Verify sanitizeUserDemoSteps quantizes coordinates to 50x50 grid and strips freeform Label!
	cleanDemo := sanitizeUserDemoSteps([]planV2DemoStep{
		{ActionType: "tap", AppPackage: "com.hpbr.bosszhipin", X: 473, Y: 819, Label: "张三 13800138000 简历"},
	})
	if len(cleanDemo) != 1 || cleanDemo[0].Label != "" || cleanDemo[0].X != 450 || cleanDemo[0].Y != 800 {
		t.Fatalf("expected quantized 50x50 coords and empty Label, got %+v", cleanDemo)
	}

	tx, _ := st.db.BeginTx(ctx, nil)
	trA := planV2Trace{
		TaskID: "task_" + strings.Repeat("3", 32), TenantID: "tenant_A", DeviceID: "dev_A",
		State: stateVerified, Revision: 1, ExperienceV1: true, ExperienceOn: true,
		AppPackage: "com.hpbr.bosszhipin", AppVersion: "14.0",
		Steps: []planV2TraceStep{
			{Number: 1, ActionType: "swipe", AppPackage: "com.hpbr.bosszhipin", Result: "APPLIED"},
			{Number: 2, ActionType: "tap", AppPackage: "com.hpbr.bosszhipin", Result: "APPLIED", TapX: 600, TapY: 950, HasTapXY: true},
		},
	}
	if err := c.saveVerifiedGoldenDemoInternal(ctx, tx, &trA, false); err != nil {
		t.Fatalf("saveVerifiedGoldenDemoInternal: %v", err)
	}
	// Same tenant + device recalls demo; different device or tenant MUST NOT recall it!
	own, _ := recallMemoryDemos(ctx, tx, "tenant_A", "dev_A", "com.hpbr.bosszhipin", "recruitment")
	otherDev, _ := recallMemoryDemos(ctx, tx, "tenant_A", "dev_OTHER", "com.hpbr.bosszhipin", "recruitment")
	otherTenant, _ := recallMemoryDemos(ctx, tx, "tenant_B", "dev_B", "com.hpbr.bosszhipin", "recruitment")
	_ = tx.Commit()
	if len(own) != 1 {
		t.Fatalf("expected dev_A to recall its own golden demo, got %d", len(own))
	}
	if len(otherDev) != 0 || len(otherTenant) != 0 {
		t.Fatalf("cross-device/tenant leak detected: otherDev=%d otherTenant=%d", len(otherDev), len(otherTenant))
	}

	// recallDesensitizedAppTips MUST return empty when ExperienceOn=false or HadHold=true!
	txExp, _ := st.db.BeginTx(ctx, nil)
	_, _ = upsertTrainerExperience(ctx, txExp, "shortcut", "com.hpbr.bosszhipin", "14.0", "recruitment", "recruitment:path", "安全快捷路径", "active", 90, 1000)
	_ = txExp.Commit()

	runOptOut := &planV2Run{Trace: planV2Trace{TenantID: "tenant_A", DeviceID: "dev_A", ExperienceV1: true, ExperienceOn: false}}
	c.recallDesensitizedAppTips(ctx, &planV2Input{Package: "com.hpbr.bosszhipin"}, runOptOut)
	if len(runOptOut.Trace.recalledTips) != 0 {
		t.Fatalf("opted-out run must not recall desensitized tips, got %v", runOptOut.Trace.recalledTips)
	}
	runHeld := &planV2Run{Trace: planV2Trace{TenantID: "tenant_A", DeviceID: "dev_A", ExperienceV1: true, ExperienceOn: true, HadHold: true}}
	c.recallDesensitizedAppTips(ctx, &planV2Input{Package: "com.hpbr.bosszhipin"}, runHeld)
	if len(runHeld.Trace.recalledTips) != 0 {
		t.Fatalf("held run must not recall desensitized tips, got %v", runHeld.Trace.recalledTips)
	}
}

// T11 (P2-01): Durable checkpoint hold on 422 INVALID_PLAN_REPLY / MODEL_PROPOSAL_REJECTED.
func TestVC109HeldCheckpoint422HoldBehavior(t *testing.T) {
	c, _ := setupVC109TestPlane(t)
	now := time.Unix(1_700_000_000, 0)
	c.now = func() time.Time { return now }

	run := &planV2Run{
		Session: &planV2Session{ID: "cp_" + strings.Repeat("4", 32), ExpiresAt: now.Add(8 * time.Hour).Unix(), Replans: 0},
		Step:    1,
		Created: now.Unix(),
		Trace:   planV2Trace{State: stateRunning, Durable: true, StepLimit: 2048, Metrics: &planV2Metrics{Version: 1}},
		Pending: planV2Pending{
			ID:         "act_" + strings.Repeat("4", 32),
			Checkpoint: &planV2Checkpoint{StartedAt: now.UnixMilli(), Observation: strings.Repeat("a", 64)},
		},
	}
	if !c.holdPlanV2(run, planV2Error{422, "INVALID_PLAN_REPLY"}) {
		t.Fatal("expected durable session holdPlanV2 to hold 422 INVALID_PLAN_REPLY")
	}
	if run.Pending.Checkpoint.Cause != "INVALID_PLAN_REPLY" {
		t.Fatalf("unexpected checkpoint cause: %s", run.Pending.Checkpoint.Cause)
	}
	// Security / capability 422 must NEVER be held!
	run2 := *run
	run2.Pending.Checkpoint = &planV2Checkpoint{StartedAt: now.UnixMilli(), Observation: strings.Repeat("a", 64)}
	if c.holdPlanV2(&run2, planV2Error{422, "CAPABILITY_NOT_OFFERED"}) {
		t.Fatal("capability 422 must never be held for checkpoint replan")
	}
}

// T13 (P2-05): Failed runs must NOT create positive shortcuts or overwrite active card content.
func TestVC109FailedRunsDoNotCreateOrOverwriteActiveShortcuts(t *testing.T) {
	c, st := setupVC109TestPlane(t)
	ctx := context.Background()
	if _, err := st.db.ExecContext(ctx, `INSERT INTO control_users(id) VALUES('u_p205')`); err != nil {
		t.Fatal(err)
	}
	if _, err := st.db.ExecContext(ctx, `INSERT INTO control_devices(id,user_id,fingerprint_hash,token_hash,revoked,tenant_id)
 VALUES('dev_p205','u_p205','fp205','th205',0,'default')`); err != nil {
		t.Fatal(err)
	}
	// Seed an active shortcut card first.
	txSeed, _ := st.db.BeginTx(ctx, nil)
	if _, err := upsertTrainerExperience(ctx, txSeed, "shortcut", "com.hpbr.bosszhipin", "14.0", "recruitment", "recruitment:path", "VERIFIED_GOLD_SHORTCUT", "active", 88, 900); err != nil {
		t.Fatal(err)
	}
	// Attempt to upsert a pending_review candidate onto the same active key -> MUST NOT overwrite content!
	if _, err := upsertTrainerExperience(ctx, txSeed, "shortcut", "com.hpbr.bosszhipin", "14.0", "recruitment", "recruitment:path", "FAILED_NOISY_CANDIDATE", "pending_review", 95, 1000); err != nil {
		t.Fatal(err)
	}
	_ = txSeed.Commit()

	var content string
	_ = st.db.QueryRowContext(ctx, `SELECT content FROM control_trainer_experiences WHERE trigger_feature='recruitment:path'`).Scan(&content)
	if content != "VERIFIED_GOLD_SHORTCUT" {
		t.Fatalf("active shortcut content was overwritten by pending_review: %q", content)
	}

	// Insert ONLY a FAILED pure-vision run with visual hotspots for another app -> MUST create 0 shortcuts!
	tid := "task_" + strings.Repeat("5", 32)
	trFail := planV2Trace{
		TaskID: tid, TenantID: "default", DeviceID: "dev_p205", State: stateFailed,
		Revision: 1, ExperienceV1: true, ExperienceOn: true,
		AppPackage: "com.example.failedapp", AppVersion: "1.0",
		Steps: []planV2TraceStep{
			{Number: 1, ActionType: "tap", AppPackage: "com.example.failedapp", Result: "APPLIED", TapX: 400, TapY: 500, HasTapXY: true, HadImage: true},
			{Number: 2, ActionType: "swipe", AppPackage: "com.example.failedapp", Result: "APPLIED", HadImage: true},
			{Number: 3, ActionType: "tap", AppPackage: "com.example.failedapp", Result: "APPLIED", TapX: 405, TapY: 510, HasTapXY: true, HadImage: true},
		},
	}
	raw, _ := json.Marshal(trFail)
	if _, err := st.db.ExecContext(ctx, `INSERT INTO control_tasks(id,device_id,request_id,request_hash,workflow_id,workflow_version,input,status,created_at,quota_day,tenant_id)
 VALUES(?,'dev_p205','req_f','rh','general_explore',1,'{}','FAILED',1000,'2026-12-16','default')`, tid); err != nil {
		t.Fatal(err)
	}
	if _, err := st.db.ExecContext(ctx, `INSERT INTO control_plan_v2(task_id,trace_json,state,step_no,pending_json,binding_hash,invalidated)
 VALUES(?,?,'FAILED',3,'{}',?,0)`, tid, string(raw), strings.Repeat("5", 64)); err != nil {
		t.Fatal(err)
	}
	stats, err := c.runPrivateAutoTrainerCycleInternal(ctx, false)
	if err != nil {
		t.Fatalf("runPrivateAutoTrainerCycleInternal: %v", err)
	}
	if stats.CreatedShortcuts != 0 {
		t.Fatalf("failed-only run must never create positive shortcuts, got %+v", stats)
	}
}

// T14 (P2-06): Long-running durable session trainer reads full trajectory from control_plan_v2_ledger
// beyond the trimmed 12-step slice in trace_json.
func TestVC109LongRunTrainerReadsFullLedgerBeyond12Steps(t *testing.T) {
	c, st := setupVC109TestPlane(t)
	ctx := context.Background()
	if _, err := st.db.ExecContext(ctx, `INSERT INTO control_users(id) VALUES('u_p206')`); err != nil {
		t.Fatal(err)
	}
	if _, err := st.db.ExecContext(ctx, `INSERT INTO control_devices(id,user_id,fingerprint_hash,token_hash,revoked,tenant_id)
 VALUES('dev_p206','u_p206','fp206','th206',0,'default')`); err != nil {
		t.Fatal(err)
	}
	tid := "task_" + strings.Repeat("6", 32)
	if _, err := st.db.ExecContext(ctx, `INSERT INTO control_tasks(id,device_id,request_id,request_hash,workflow_id,workflow_version,input,status,created_at,quota_day,tenant_id)
 VALUES(?,'dev_p206','req_l','rh','general_explore',1,'{}','VERIFIED_DONE',1000,'2026-12-16','default')`, tid); err != nil {
		t.Fatal(err)
	}
	// Trace has ArchivedSteps=20 and only the last 2 steps in trace_json, while ledger has 25 full steps.
	tr := planV2Trace{
		TaskID: tid, TenantID: "default", DeviceID: "dev_p206", State: stateVerified,
		Revision: 1, ExperienceV1: true, ExperienceOn: true, ArchivedSteps: 23,
		EntryPackage: "com.wangzan101.mika.dev", AppPackage: "com.hpbr.bosszhipin", AppVersion: "14.0",
		Steps: []planV2TraceStep{
			{Number: 24, ActionType: "tap", AppPackage: "com.hpbr.bosszhipin", Result: "APPLIED", TapX: 600, TapY: 950, HasTapXY: true},
			{Number: 25, ActionType: "finish", AppPackage: "com.hpbr.bosszhipin", Result: "VERIFIED"},
		},
	}
	raw, _ := json.Marshal(tr)
	if _, err := st.db.ExecContext(ctx, `INSERT INTO control_plan_v2(task_id,trace_json,state,step_no,pending_json,binding_hash,invalidated)
 VALUES(?,?,'VERIFIED_DONE',15,'{}',?,0)`, tid, string(raw), strings.Repeat("6", 64)); err != nil {
		t.Fatal(err)
	}
	if _, err := st.db.ExecContext(ctx, `INSERT INTO control_plan_v2_checkpoint(task_id,checkpoint_id,goal_revision_id,step_no,page_mac,expires_at,replans,goal_tree)
 VALUES(?,?,1,25,'',9999999999,0,X'7B7D')`, tid, "cp_"+strings.Repeat("6", 32)); err != nil {
		t.Fatal(err)
	}
	for i := 1; i <= 25; i++ {
		stStep := planV2TraceStep{
			Number:     i,
			ActionType: "swipe",
			AppPackage: "com.hpbr.bosszhipin",
			Result:     "APPLIED",
			EvidenceID: "act_" + strings.Repeat("0", 30) + string(rune('a'+i%26)) + string(rune('a'+i/26)),
		}
		if i == 25 {
			stStep.ActionType = "finish"
			stStep.Result = "VERIFIED"
		}
		if _, err := st.db.ExecContext(ctx, `INSERT INTO control_steps(task_id,step_id,request_hash,started_at,finished)
 VALUES(?,?,'rh',1000,1)`, tid, stStep.EvidenceID); err != nil {
			t.Fatal(err)
		}
		b, _ := json.Marshal(stStep)
		if _, err := st.db.ExecContext(ctx, `INSERT INTO control_plan_v2_ledger(task_id,step_no,goal_revision_id,action_id,receipt_json)
 VALUES(?,?,1,?,?)`, tid, i, stStep.EvidenceID, string(b)); err != nil {
			t.Fatal(err)
		}
	}

	stats, err := c.runPrivateAutoTrainerCycleInternal(ctx, false)
	if err != nil {
		t.Fatalf("runPrivateAutoTrainerCycleInternal: %v", err)
	}
	if stats.StepsTotal < 25 {
		t.Fatalf("expected trainer to rehydrate all 25 ledger steps (not trimmed 2), got StepsTotal=%d", stats.StepsTotal)
	}
}

// T15: trainerSpotCheckSummary must return SQL errors instead of silently returning zeros.
func TestVC109SpotCheckSummarySurfacesSQLErrors(t *testing.T) {
	c, st := setupVC109TestPlane(t)
	_ = st.db.Close()

	if _, err := c.trainerSpotCheckSummary(context.Background()); err == nil {
		t.Fatal("expected trainerSpotCheckSummary to return error on closed DB")
	}
	req := httptest.NewRequest(http.MethodGet, "/trainer/spot-check?limit=5", nil)
	w := httptest.NewRecorder()
	c.serveTrainerSpotCheck(w, req, trainerOperator)
	if w.Code != 503 {
		t.Fatalf("expected 503 TRAINER_UNAVAILABLE when DB fails, got %d body=%s", w.Code, w.Body.String())
	}
}
