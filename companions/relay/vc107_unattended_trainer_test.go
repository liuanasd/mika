package main

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestReflectorDoesNotFalseTriggerAfterSwipeOrNewPage(t *testing.T) {
	// Case 1: Two taps near each other on steps 13 & 15, followed by a DIFFERENT tap on step 16
	// must NOT keep phantom-triggering repeated_tap_region on step 16!
	trPhantom := &planV2Trace{
		Steps: []planV2TraceStep{
			{Number: 13, ActionType: "tap", HasTapXY: true, TapX: 865, TapY: 128, Result: "APPLIED"},
			{Number: 14, ActionType: "back", Result: "APPLIED"},
			{Number: 15, ActionType: "tap", HasTapXY: true, TapX: 875, TapY: 80, Result: "APPLIED"},
			{Number: 16, ActionType: "tap", HasTapXY: true, TapX: 470, TapY: 265, Result: "APPLIED"},
		},
	}
	if trig := detectReflectionTrigger(trPhantom); trig.Triggered {
		t.Fatalf("expected no phantom trigger on unrelated step 16, got %+v", trig)
	}

	// Case 2: Tapping the same screen slot (470,265) AFTER an intervening swipe/scroll
	// (new job card scrolled into the same screen slot) must NOT trigger repeated_tap_region!
	trAfterSwipe := &planV2Trace{
		Steps: []planV2TraceStep{
			{Number: 10, ActionType: "tap", HasTapXY: true, TapX: 470, TapY: 250, Result: "APPLIED"},
			{Number: 11, ActionType: "back", Result: "APPLIED"},
			{Number: 12, ActionType: "swipe", Result: "APPLIED"},
			{Number: 13, ActionType: "tap", HasTapXY: true, TapX: 470, TapY: 260, Result: "APPLIED"},
		},
	}
	if trig := detectReflectionTrigger(trAfterSwipe); trig.Triggered {
		t.Fatalf("expected no repeated_tap_region after intervening swipe, got %+v", trig)
	}

	// Case 3: Genuine back-to-same-item loop without scroll/swipe MUST still trigger!
	trRealLoop := &planV2Trace{
		Steps: []planV2TraceStep{
			{Number: 10, ActionType: "tap", HasTapXY: true, TapX: 470, TapY: 250, Result: "APPLIED"},
			{Number: 11, ActionType: "back", Result: "APPLIED"},
			{Number: 12, ActionType: "tap", HasTapXY: true, TapX: 475, TapY: 265, Result: "APPLIED"},
		},
	}
	trig := detectReflectionTrigger(trRealLoop)
	if !trig.Triggered || trig.Reason != "repeated_tap_region" || trig.ForbiddenTap == nil {
		t.Fatalf("expected genuine repeat tap loop to trigger, got %+v", trig)
	}
}

func TestDynamicImageBudget3Normal5OnReflect(t *testing.T) {
	normal := planV2ImageBudgets(reflectionTrigger{}, &planV2Trace{})
	if len(normal) != 3 || normal[0] != 3 || normal[1] != 2 || normal[2] != 1 {
		t.Fatalf("normal image budget want [3 2 1], got %v", normal)
	}
	onReflect := planV2ImageBudgets(reflectionTrigger{Triggered: true, Reason: "repeated_tap_region"}, &planV2Trace{})
	if len(onReflect) != 4 || onReflect[0] != 5 {
		t.Fatalf("reflect image budget want [5 3 2 1], got %v", onReflect)
	}
	onUnchanged := planV2ImageBudgets(reflectionTrigger{}, &planV2Trace{Unchanged: true})
	if len(onUnchanged) != 4 || onUnchanged[0] != 5 {
		t.Fatalf("unchanged image budget want [5 3 2 1], got %v", onUnchanged)
	}
}

func TestUnattendedStallAutoRecoveryEscalation(t *testing.T) {
	c := &controlPlane{}
	in := &planV2Input{
		TaskID:       "task_" + strings.Repeat("a", 32),
		Step:         20,
		Package:      "com.hpbr.bosszhipin",
		Capabilities: []string{"tap", "swipe", "back", "home", "open_app", "fail"},
		Apps:         []planV2App{{Package: "com.hpbr.bosszhipin", Version: "14.0", Label: "BOSS直聘"}},
	}
	run := &planV2Run{
		Session: &planV2Session{},
		Trace: planV2Trace{
			EntryPackage:           "com.wangzan101.mika.dev",
			AppPackage:             "com.hpbr.bosszhipin",
			StepLimit:              200,
			ConsecutiveNoEffect:    4,
			ConsecutiveReflections: 3,
			Steps: []planV2TraceStep{
				{Number: 19, ActionType: "tap", AppPackage: "com.hpbr.bosszhipin", Result: "NO_CHANGE"},
			},
		},
	}

	// Tier L1: swipe("up")
	act1, ok1 := c.unattendedAutoRecover(in, run, "sustained_stall")
	if !ok1 || act1.Type != "swipe" || act1.Direction != "up" {
		t.Fatalf("L1 recovery want swipe(up), got ok=%v act=%+v", ok1, act1)
	}

	// Tier L2: back (after swipe didn't unblock)
	run.Trace.Steps = append(run.Trace.Steps, planV2TraceStep{Number: 20, ActionType: "swipe", AppPackage: "com.hpbr.bosszhipin", Result: "NO_CHANGE"})
	act2, ok2 := c.unattendedAutoRecover(in, run, "sustained_stall")
	if !ok2 || act2.Type != "back" {
		t.Fatalf("L2 recovery want back, got ok=%v act=%+v", ok2, act2)
	}

	// Tier L3a: home (because current foreground IS targetPkg; Android skips same-pkg open_app)
	run.Trace.Steps = append(run.Trace.Steps, planV2TraceStep{Number: 21, ActionType: "back", AppPackage: "com.hpbr.bosszhipin", Result: "NO_CHANGE"})
	act3a, ok3a := c.unattendedAutoRecover(in, run, "sustained_stall")
	if !ok3a || act3a.Type != "home" {
		t.Fatalf("L3a recovery want home, got ok=%v act=%+v", ok3a, act3a)
	}

	// Tier L3b: open_app(com.hpbr.bosszhipin) once on launcher
	launcherIn := *in
	launcherIn.Package = "com.bbk.launcher2"
	run.Trace.Steps = append(run.Trace.Steps, planV2TraceStep{Number: 22, ActionType: "home", AppPackage: "com.hpbr.bosszhipin", Result: "APPLIED"})
	act3b, ok3b := c.unattendedAutoRecover(&launcherIn, run, "sustained_stall")
	if !ok3b || act3b.Type != "open_app" || act3b.Package != "com.hpbr.bosszhipin" {
		t.Fatalf("L3b recovery want open_app(com.hpbr.bosszhipin), got ok=%v act=%+v", ok3b, act3b)
	}

	// Exhausted after L3b open_app -> must escalate to human!
	run.Trace.Steps = append(run.Trace.Steps, planV2TraceStep{Number: 23, ActionType: "open_app", AppPackage: "com.bbk.launcher2", Result: "NO_CHANGE"})
	if act4, ok4 := c.unattendedAutoRecover(in, run, "sustained_stall"); ok4 {
		t.Fatalf("expected recovery exhaustion after L3b open_app, got %+v", act4)
	}

	// Real risk-control / login screen MUST NEVER auto-recover!
	riskIn := *in
	riskIn.Controls = []planV2Node{{Text: "请完成滑块验证以继续使用"}}
	run.Trace.Steps = []planV2TraceStep{{Number: 19, ActionType: "tap", AppPackage: "com.hpbr.bosszhipin"}}
	if actRisk, okRisk := c.unattendedAutoRecover(&riskIn, run, "sustained_stall"); okRisk {
		t.Fatalf("risk-control screen must never auto-recover, got %+v", actRisk)
	}
	if !isSecurityOrAuthSummary("页面弹出滑块验证码，请人工验证") {
		t.Fatal("expected security summary check to detect captcha/slider")
	}
	if isSecurityOrAuthSummary("当前列表页未能找到更多符合条件的卡片") {
		t.Fatal("ordinary non-security fail summary should not be flagged as security gate")
	}
}

func TestAutoTrainerDistillsDashboardStartedPureVisionRuns(t *testing.T) {
	ctx := context.Background()
	st, err := openControlStore(ctx, t.TempDir()+"/control.db", strings.Repeat("k", 32))
	if err != nil {
		t.Fatalf("openControlStore: %v", err)
	}
	defer st.db.Close()
	c := newControlPlane(st, strings.Repeat("o", 32), "https://relay.example", "", nil)

	if _, err := st.db.ExecContext(ctx, `INSERT INTO control_users(id) VALUES('u_vc107')`); err != nil {
		t.Fatal(err)
	}
	if _, err := st.db.ExecContext(ctx, `INSERT INTO control_devices(id,user_id,fingerprint_hash,token_hash,revoked,tenant_id)
 VALUES('dev_vc107','u_vc107','fp107','th107',0,'default')`); err != nil {
		t.Fatal(err)
	}
	if _, err := st.db.ExecContext(ctx, `INSERT OR IGNORE INTO control_workflows(id,version,contract,active)
 VALUES('general_explore',1,X'7B7D',1)`); err != nil {
		t.Fatal(err)
	}

	tx, err := st.db.BeginTx(ctx, nil)
	if err != nil {
		t.Fatal(err)
	}
	// Insert 2 dashboard-started pure-vision BOSS runs (EntryPackage == com.wangzan101.mika.dev,
	// zero A11y TargetResource, pure-vision TapX/TapY + sensitive input_text step that must be stripped).
	for i, tid := range []string{"task_" + strings.Repeat("b", 32), "task_" + strings.Repeat("c", 32)} {
		tr := planV2Trace{
			TaskID: tid, TenantID: "default", DeviceID: "dev_vc107", State: stateVerified,
			Revision: 1, ExperienceV1: true, ExperienceOn: true, ExperienceEpoch: 0,
			EntryPackage: "com.wangzan101.mika.dev", EntryVersion: "0.6.4",
			AppPackage: "com.hpbr.bosszhipin", AppVersion: "14.010",
			Steps: []planV2TraceStep{
				{Number: 1, ActionType: "open_app", AppPackage: "com.wangzan101.mika.dev", Result: "APPLIED", HadImage: true},
				{Number: 2, ActionType: "input_text", AppPackage: "com.hpbr.bosszhipin", Result: "APPLIED", HadImage: true}, // MUST be stripped!
				{Number: 3, ActionType: "tap", AppPackage: "com.hpbr.bosszhipin", Result: "NO_CHANGE", TapX: 470, TapY: 310, HasTapXY: true, HadImage: true},
				{Number: 4, ActionType: "swipe", AppPackage: "com.hpbr.bosszhipin", Result: "APPLIED", HadImage: true},
				{Number: 5, ActionType: "tap", AppPackage: "com.hpbr.bosszhipin", Result: "APPLIED", TapX: 625, TapY: 954, HasTapXY: true, HadImage: true},
				{Number: 6, ActionType: "finish", AppPackage: "com.hpbr.bosszhipin", Result: "VERIFIED", HadImage: true},
			},
		}
		if _, err := tx.ExecContext(ctx, `INSERT INTO control_tasks(id,device_id,request_id,request_hash,workflow_id,workflow_version,input,status,created_at,quota_day,tenant_id)
 VALUES(?,'dev_vc107',?,'rh','general_explore',1,'{}','VERIFIED_DONE',?,'2026-12-16','default')`,
			tid, "req_"+tid, 1000+int64(i)); err != nil {
			t.Fatal(err)
		}
		raw, _ := json.Marshal(tr)
		if _, err := tx.ExecContext(ctx, `INSERT INTO control_plan_v2(task_id,trace_json,state,step_no,pending_json,binding_hash,invalidated)
 VALUES(?,?,'VERIFIED_DONE',6,'{}',?,0)`, tid, string(raw), strings.Repeat("b", 64)); err != nil {
			t.Fatal(err)
		}
		// Also verify L2 golden demo saves under effective target package (com.hpbr.bosszhipin)!
		// (Unit test disables OS-specific Linux witness check; production path strictly enforces witness.)
		if err := c.saveVerifiedGoldenDemoInternal(ctx, tx, &tr, false); err != nil {
			t.Fatalf("saveVerifiedGoldenDemoInternal: %v", err)
		}
	}
	if err := tx.Commit(); err != nil {
		t.Fatal(err)
	}

	// Unit-test distillation (bypassing Linux-only witness file check) MUST distill > 0 cards!
	stats, err := c.runPrivateAutoTrainerCycleInternal(ctx, false)
	if err != nil {
		t.Fatalf("runPrivateAutoTrainerCycle: %v", err)
	}
	if stats.RunsScanned != 2 || stats.VerifiedRuns != 2 || stats.StepsStrippedSensitive < 2 {
		t.Fatalf("unexpected stats: %+v", stats)
	}
	if stats.CreatedShortcuts == 0 || stats.CreatedTips == 0 || stats.CreatedAssets == 0 {
		t.Fatalf("expected non-zero shortcuts/tips/assets from dashboard-started pure-vision runs, got %+v", stats)
	}

	// Verify GET /trainer/spot-check returns items + summary with non-zero counts & target package com.hpbr.bosszhipin.
	req := httptest.NewRequest(http.MethodGet, "/trainer/spot-check?limit=5", nil)
	w := httptest.NewRecorder()
	c.serveTrainerSpotCheck(w, req, trainerOperator)
	if w.Code != 200 {
		t.Fatalf("spot-check status=%d body=%s", w.Code, w.Body.String())
	}
	body := w.Body.String()
	if !strings.Contains(body, "com.hpbr.bosszhipin") || !strings.Contains(body, `"summary"`) || !strings.Contains(body, `"memory_demos_total":1`) {
		t.Fatalf("spot-check missing expected distilled BOSS summary/items: %s", body)
	}
	if strings.Contains(body, "com.wangzan101.mika.dev") {
		t.Fatalf("trainer must never distill dashboard package as target app: %s", body)
	}
}
