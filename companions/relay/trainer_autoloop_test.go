package main

import (
	"context"
	"encoding/json"
	"strings"
	"testing"
)

func TestCheckPlanV2ActionAllowsTapOnEditableNode(t *testing.T) {
	c := &controlPlane{}
	in := &planV2Input{
		Package: "com.android.chrome",
		Controls: []planV2Node{
			{Ref: "e1", Role: "EditText", Resource: "com.android.chrome:id/url_bar", Clickable: false, Editable: true},
		},
	}
	in.Level = "L1"
	run := &planV2Run{Offered: in}
	if code := c.checkPlanV2Action(in, run, planV2Action{Type: "tap", Ref: "e1"}); code != "" {
		t.Fatalf("expected tap on editable-only node to be allowed, got %q", code)
	}
	in2 := &planV2Input{
		Package: "com.android.chrome",
		Controls: []planV2Node{
			{Ref: "e2", Role: "TextView", Surface: "disabled", Clickable: false, Editable: false},
		},
	}
	in2.Level = "L1"
	run2 := &planV2Run{Offered: in2}
	if code := c.checkPlanV2Action(in2, run2, planV2Action{Type: "tap", Ref: "e2"}); code != "NOT_CLICKABLE" {
		t.Fatalf("expected tap on non-clickable non-editable node to return NOT_CLICKABLE, got %q", code)
	}
}

func TestTrainerIntentClassifiesRecruitmentAndInput(t *testing.T) {
	if got := trainerIntent("打开BOSS直聘搜索C++实习生并点击立即沟通投递"); got != "recruitment" {
		t.Fatalf("expected recruitment intent, got %q", got)
	}
	if got := trainerIntent("在搜索框输入2026年薪资15000"); got != "search" && got != "input" {
		t.Fatalf("expected search/input intent, got %q", got)
	}
}

func TestPrivateAutoTrainerCollectDistillPromoteAndRecall(t *testing.T) {
	ctx := context.Background()
	store, err := openControlStore(ctx, t.TempDir()+"/control.db", strings.Repeat("k", 32))
	if err != nil {
		t.Fatalf("openControlStore: %v", err)
	}
	defer store.db.Close()

	c := newControlPlane(store, strings.Repeat("o", 32), "https://relay.example", "", nil)

	// Seed user, device, workflow using exact openControlStore schema.
	_, err = store.db.ExecContext(ctx, `INSERT INTO control_users(id) VALUES('u1')`)
	if err != nil {
		t.Fatalf("seed user: %v", err)
	}
	_, err = store.db.ExecContext(ctx, `INSERT INTO control_devices(id,user_id,fingerprint_hash,token_hash,revoked,tenant_id) VALUES('dev1','u1','fp1','th1',0,'default')`)
	if err != nil {
		t.Fatalf("seed device: %v", err)
	}
	_, err = store.db.ExecContext(ctx, `INSERT OR IGNORE INTO control_workflows(id,version,contract,active) VALUES('general_explore',1,X'7B7D',1)`)
	if err != nil {
		t.Fatalf("seed workflow: %v", err)
	}

	signer := strings.Repeat("a", 64)
	seedVerifiedRun := func(taskID string) {
		_, e := store.db.ExecContext(ctx, `INSERT INTO control_tasks(id,device_id,request_id,request_hash,workflow_id,workflow_version,input,status,created_at,quota_day,tenant_id)
 VALUES(?,'dev1',?,'rh','general_explore',1,'{}','VERIFIED_DONE',1000,'2026-12-14','default')`, taskID, "req_"+taskID)
		if e != nil {
			t.Fatalf("seed task %s: %v", taskID, e)
		}
		tr := planV2Trace{
			TaskID:             taskID,
			TenantID:           "default",
			DeviceID:           "dev1",
			State:              stateVerified,
			Confirmed:          true,
			Durable:            true,
			Revision:           1,
			EntryPackage:       "com.hpbr.bosszhipin",
			EntryVersion:       "1301010",
			EntrySigningDigest: signer,
			AppPackage:         "com.hpbr.bosszhipin",
			AppVersion:         "1301010",
			SigningDigest:      signer,
			ExperienceV1:       true,
			ExperienceOn:       true,
			ExperienceEpoch:    0,
			TrainerContext:     &trainerContext{ROM: "OriginOS", Scope: "third_party", AndroidAPI: 36, Intent: "recruitment"},
			Steps: []planV2TraceStep{
				{Number: 1, ActionType: "open_app", Result: "APPLIED", AppPackage: "com.hpbr.bosszhipin", EvidenceID: "act_" + strings.Repeat("1", 32)},
				{Number: 2, ActionType: "tap", Result: "APPLIED", AppPackage: "com.hpbr.bosszhipin", EvidenceID: "act_" + strings.Repeat("2", 32)},
				{Number: 3, ActionType: "finish", Result: "VERIFIED", AppPackage: "com.hpbr.bosszhipin", EvidenceID: "act_" + strings.Repeat("3", 32)},
			},
		}
		raw, _ := json.Marshal(tr)
		_, e = store.db.ExecContext(ctx, `INSERT INTO control_plan_v2(task_id,state,trace_json,step_no,pending_json,binding_hash,invalidated) VALUES(?,?,?,3,'{}',?,0)`,
			taskID, stateVerified, string(raw), strings.Repeat("b", 64))
		if e != nil {
			t.Fatalf("seed plan_v2 %s: %v", taskID, e)
		}
		for _, kind := range []string{"knowledge", "strategies"} {
			_, e = store.db.ExecContext(ctx, `INSERT INTO control_trainer_runs(task_id,asset_id,version,kind,package_name,rom_family,android_api,app_version,hit,outcome,burst_executed,burst_broken,regression,tenant_id,device_id,signing_digest)
 VALUES(?,'',0,?,'com.hpbr.bosszhipin','OriginOS',36,'1301010',0,'VERIFIED_DONE',0,0,0,'default','dev1',?)`, taskID, kind, signer)
			if e != nil {
				t.Fatalf("seed trainer_run %s/%s: %v", taskID, kind, e)
			}
		}
	}

	// Run 1 -> distills canary cards
	seedVerifiedRun("task_" + strings.Repeat("1", 32))
	s1, err := c.runPrivateAutoTrainerCycleInternal(ctx, false)
	if err != nil {
		t.Fatalf("cycle 1: %v", err)
	}
	if s1.VerifiedRuns != 1 || s1.CreatedAssets != 2 || s1.PromotedAssets != 0 {
		t.Fatalf("unexpected cycle 1 stats: %+v", s1)
	}

	// Run 2 -> promotes canary -> active
	seedVerifiedRun("task_" + strings.Repeat("2", 32))
	s2, err := c.runPrivateAutoTrainerCycleInternal(ctx, false)
	if err != nil {
		t.Fatalf("cycle 2: %v", err)
	}
	if s2.VerifiedRuns != 2 || s2.PromotedAssets != 2 {
		t.Fatalf("unexpected cycle 2 stats: %+v", s2)
	}

	// Verify control_learning_jobs recorded COMPLETED job
	var jobCount int
	if err = store.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM control_learning_jobs WHERE status='COMPLETED'`).Scan(&jobCount); err != nil || jobCount != 1 {
		t.Fatalf("expected 1 completed learning job, got %d (err=%v)", jobCount, err)
	}

	// Verify distilled assets exist as active recruitment/dedup_list cards ready for trainerRecall!
	var activeCount int
	if err = store.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM control_trainer_assets
 WHERE package_name='com.hpbr.bosszhipin' AND intent='recruitment' AND hint='dedup_list' AND status='active' AND confidence>=65`).Scan(&activeCount); err != nil || activeCount != 2 {
		t.Fatalf("expected 2 active recruitment assets (knowledge+strategies), got %d (err=%v)", activeCount, err)
	}
}

func TestSafetyOverrideAllowsLiveExecutionWhileSanitizerStripsSensitiveStepsForTraining(t *testing.T) {
	// 1. Live execution: without S1/S2/S3 override, protected target is rejected; with S1/S2/S3 override, allowed.
	c := &controlPlane{}
	inDefault := &planV2Input{
		Package: "com.hpbr.bosszhipin",
		Controls: []planV2Node{
			{Ref: "e1", Role: "Button", Text: "确认支付", Resource: "com.hpbr.bosszhipin:id/pay_btn", Clickable: true},
		},
	}
	inDefault.Level = "L1"
	if code := c.checkPlanV2Action(inDefault, &planV2Run{Offered: inDefault}, planV2Action{Type: "tap", Ref: "e1"}); code != "PROTECTED_TARGET" {
		t.Fatalf("expected PROTECTED_TARGET when override is off, got %q", code)
	}

	inOverride := *inDefault
	inOverride.SafetyOverrideS1 = true
	inOverride.SafetyOverrideS2 = true
	inOverride.SafetyOverrideS3 = true
	if code := c.checkPlanV2Action(&inOverride, &planV2Run{Offered: &inOverride}, planV2Action{Type: "tap", Ref: "e1"}); code != "" {
		t.Fatalf("expected sensitive action allowed when S1/S2/S3 override is on, got %q", code)
	}

	// 2. Intelligent privacy separation for training: sensitive steps are stripped, clean navigation steps are kept!
	tr := &planV2Trace{
		EntryPackage:      "com.hpbr.bosszhipin",
		State:             stateHuman,
		HadHold:           true,
		HadSafetyOverride: true,
		Steps: []planV2TraceStep{
			{Number: 1, ActionType: "open_app", AppPackage: "com.hpbr.bosszhipin", Result: "APPLIED"},
			{Number: 2, ActionType: "tap", AppPackage: "com.hpbr.bosszhipin", TargetResource: "com.hpbr.bosszhipin:id/et_search", Result: "APPLIED"},
			{Number: 3, ActionType: "input_text", AppPackage: "com.hpbr.bosszhipin", TargetResource: "com.hpbr.bosszhipin:id/et_search", Result: "APPLIED"},
			{Number: 4, ActionType: "tap", AppPackage: "com.hpbr.bosszhipin", TargetResource: "com.hpbr.bosszhipin:id/password_input", Result: "APPLIED"},
			{Number: 5, ActionType: "tap", AppPackage: "com.hpbr.bosszhipin", TargetResource: "com.hpbr.bosszhipin:id/btn_chat", Result: "APPLIED"},
			{Number: 6, ActionType: "tap", AppPackage: "com.hpbr.bosszhipin", Result: "HELD", Reason: "STOP_PRIVATE_SURFACE"},
		},
	}
	san := separateSensitiveForTraining(tr)
	if san.TotalSteps != 6 || san.StrippedSteps != 3 || len(san.CleanSteps) != 3 {
		t.Fatalf("expected 3 stripped sensitive steps and 3 clean steps, got %+v", san)
	}
	if !san.UsedSearchNav {
		t.Fatalf("expected search navigation feature extracted from clean steps")
	}
	for _, st := range san.CleanSteps {
		if st.ActionType == "input_text" || strings.Contains(st.TargetResource, "password") {
			t.Fatalf("sensitive step leaked into clean training steps: %+v", st)
		}
	}
}
