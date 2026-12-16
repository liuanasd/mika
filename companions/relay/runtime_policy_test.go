package main

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestRuntimePolicyHotReloadAndClamping(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "runtime-policy.json")
	store := &runtimePolicyStore{}
	t0 := time.Date(2026, 12, 16, 10, 0, 0, 0, time.UTC)

	// 1. Missing file returns safe defaults with anti_ban_profile & perception_profile.
	def := store.get(path, t0)
	if def.AntiBan == nil || def.Perception == nil {
		t.Fatalf("expected non-nil anti_ban_profile and perception_profile in default config")
	}
	if def.AntiBan.PostDeliveryMinMs != 25000 || def.AntiBan.BatchSize != 4 || def.AntiBan.HourlySoftCap != 25 {
		t.Fatalf("unexpected default anti_ban_profile: %+v", *def.AntiBan)
	}

	// 2. Write override file with out-of-range values to verify clamping + valid overrides.
	payload := `{
		"config_version": 7,
		"max_local_retries": 30,
		"anti_ban_profile": {
			"post_delivery_min_ms": 32000,
			"post_delivery_max_ms": 68000,
			"batch_size": 3,
			"hourly_soft_cap": 999,
			"extra_risk_keywords": ["风控验证", "风控验证", "异常登录"],
			"extra_delivery_labels": ["马上沟通"]
		},
		"perception_profile": {
			"l2_max_bytes": 90000,
			"prefer_shell_touch": true
		}
	}`
	if err := os.WriteFile(path, []byte(payload), 0o600); err != nil {
		t.Fatal(err)
	}
	got := store.get(path, t0.Add(10*time.Second))
	if got.ConfigVersion != 7 || got.MaxLocalRetries != 30 {
		t.Fatalf("expected reloaded version=7 retries=30, got %+v", got)
	}
	if got.AntiBan.PostDeliveryMinMs != 32000 || got.AntiBan.PostDeliveryMaxMs != 68000 || got.AntiBan.BatchSize != 3 {
		t.Fatalf("unexpected reloaded anti_ban_profile: %+v", *got.AntiBan)
	}
	if got.AntiBan.HourlySoftCap != 100 {
		t.Fatalf("expected hourly_soft_cap clamped to 100, got %d", got.AntiBan.HourlySoftCap)
	}
	if len(got.AntiBan.ExtraRiskKeywords) != 2 || got.AntiBan.ExtraRiskKeywords[0] != "风控验证" {
		t.Fatalf("expected deduplicated extra_risk_keywords, got %v", got.AntiBan.ExtraRiskKeywords)
	}
	if got.Perception.L2MaxBytes != 90000 {
		t.Fatalf("expected l2_max_bytes=90000, got %d", got.Perception.L2MaxBytes)
	}

	// 3. Hot-reload on mtime/size update.
	payload2 := `{"config_version": 8, "anti_ban_profile": {"post_delivery_min_ms": 40000, "post_delivery_max_ms": 75000}}`
	if err := os.WriteFile(path, []byte(payload2), 0o600); err != nil {
		t.Fatal(err)
	}
	future := time.Now().Add(2 * time.Second)
	_ = os.Chtimes(path, future, future)
	got2 := store.get(path, t0.Add(20*time.Second))
	if got2.ConfigVersion != 8 || got2.AntiBan.PostDeliveryMinMs != 40000 {
		t.Fatalf("expected hot-reloaded version=8 post_delivery_min_ms=40000, got %+v / %+v", got2, *got2.AntiBan)
	}
}

func TestSlimmedPromptTokenBudgetAndDesensitizedAppTipsRecall(t *testing.T) {
	// 1. Verify Step 1 prompt is slimmed well under 2,800 tokens (down from ~4,886).
	in := &planV2Input{
		Goal:    "打开BOSS直聘，投递c++和linux相关的岗位，投递40次或者运行半小时，立即沟通为一次，不能重复投递同一个公司",
		Step:    1,
		Package: "com.wangzan101.mika.dev",
		Capabilities: []string{
			"open_app", "tap", "double_tap", "scroll", "long_press",
			"swipe", "drag", "multi_touch", "input_text", "back", "home", "wait", "finish", "fail",
		},
		Apps: []planV2App{
			{Package: "com.hpbr.bosszhipin", Label: "BOSS直聘"},
		},
	}
	run := &planV2Run{Trace: planV2Trace{Durable: true, StepLimit: 2048}}
	spec := modelRequest{
		Model: "cn:deepseek-v4.1-flash",
		routes: &planV2Routes{
			primary: planV2Capabilities{name: "cn:deepseek-v4.1-flash", window: 16384, output: 1024, vision: true},
		},
	}
	if err := planV2BuildContext(&spec, in, run); err != nil {
		t.Fatalf("planV2BuildContext failed: %v", err)
	}
	toks := planV2InputTokens(spec.Messages)
	if toks >= 2800 {
		t.Fatalf("expected slimmed Step 1 input tokens < 2800, got %d", toks)
	}
	if spec.MaxTokens != 1024 {
		t.Fatalf("expected full max_tokens=1024, got %d", spec.MaxTokens)
	}

	// 2. Verify dynamic foreground-app recall injects desensitized UI tips on Step 2+
	//    and strips android.widget. role prefix on L2 frames.
	store, err := openControlStore(context.Background(), filepath.Join(t.TempDir(), "control.db"), "")
	if err != nil {
		t.Fatal(err)
	}
	defer store.db.Close()
	now := time.Now().Unix()
	if _, err := store.db.Exec(`INSERT INTO control_trainer_experiences
		(exp_id, exp_type, package_name, app_version, intent, trigger_feature, content, status, confidence, hits, successes, failures, ai_score, created_at, updated_at)
		VALUES ('tip_boss_1', 'tip', 'com.hpbr.bosszhipin', '1421010', 'recruitment', 'recruitment:pitfall',
		'避坑提示：列表逐项处理时先核对已沟通标记，避免重复点击同一条目。', 'active', 90, 0, 0, 0, 90, ?, ?)`, now, now); err != nil {
		t.Fatal(err)
	}
	cp := &controlPlane{store: store, now: time.Now}
	in2 := &planV2Input{
		Goal:         in.Goal,
		Step:         2,
		Package:      "com.hpbr.bosszhipin",
		Capabilities: in.Capabilities,
		Controls: []planV2Node{
			{Ref: "e1", Role: "android.widget.TextView", Resource: "com.hpbr.bosszhipin:id/tv_position_name", Text: "C++开发实习生", Bounds: []int{40, 200, 700, 280}},
		},
	}
	in2.Level = "L2"
	run2 := &planV2Run{Step: 2, Trace: planV2Trace{Durable: true, StepLimit: 2048}}
	cp.recallDesensitizedAppTips(context.Background(), in2, run2)
	if len(run2.Trace.recalledTips) == 0 || len(run2.Trace.RecalledExpIDs) != 1 {
		t.Fatalf("expected desensitized BOSS tip recalled dynamically at Step 2, got tips=%v ids=%v",
			run2.Trace.recalledTips, run2.Trace.RecalledExpIDs)
	}
	if err := planV2BuildContext(&spec, in2, run2); err != nil {
		t.Fatalf("planV2BuildContext step 2 failed: %v", err)
	}
	var userBody string
	if err := json.Unmarshal(spec.Messages[len(spec.Messages)-1].Content, &userBody); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(userBody, `"ui_tips"`) || !strings.Contains(userBody, "核对已沟通标记") {
		t.Fatalf("expected ui_tips injected into L2 context, got: %s", userBody)
	}
	if strings.Contains(userBody, "android.widget.TextView") {
		t.Fatalf("expected android.widget. prefix stripped from L2 controls, got: %s", userBody)
	}
}

func TestPlanV2ToolCallsClassifiedAsRecoverablePlanReply(t *testing.T) {
	// Verify that reply correction explicitly forbids tool_calls and that
	// visionRecoverable treats errPlanReply as recoverable.
	if !visionRecoverable(errPlanReply) {
		t.Fatal("expected errPlanReply to be vision-recoverable")
	}
	if !strings.Contains(planV2Syntax, "never tool_calls") || !strings.Contains(planVisionRegionSyntax, "never tool_calls") {
		t.Fatal("expected planV2 syntax strings to explicitly forbid native tool_calls")
	}
	spec := modelRequest{
		planV2:    true,
		Model:     "test-model",
		MaxTokens: 1024,
		routes:    &planV2Routes{primary: planV2Capabilities{name: "test-model", window: 16384, output: 1024}},
		Messages:  []modelMessage{{Role: "system", Content: json.RawMessage(`"sys"`)}, {Role: "user", Content: json.RawMessage(`"u"`)}},
	}
	run := &planV2Run{Offered: &planV2Input{Capabilities: []string{"tap", "wait"}}}
	corrected := planV2ReplyCorrection(spec, run)
	var sys string
	if err := json.Unmarshal(corrected.Messages[0].Content, &sys); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(sys, "without tool_calls/function_call") {
		t.Fatalf("expected planV2ReplyCorrection to instruct against tool_calls, got: %s", sys)
	}
}

func TestMemoryOutcomeIgnoresInfraFailuresAndPreservesActiveExp(t *testing.T) {
	store, err := openControlStore(context.Background(), filepath.Join(t.TempDir(), "mem.db"), "")
	if err != nil {
		t.Fatal(err)
	}
	defer store.db.Close()
	now := time.Now().Unix()
	if _, err := store.db.Exec(`INSERT INTO control_trainer_experiences
		(exp_id, exp_type, package_name, app_version, intent, trigger_feature, content, status, confidence, hits, successes, failures, ai_score, created_at, updated_at)
		VALUES ('exp_boss_keep', 'tip', 'com.hpbr.bosszhipin', '1421010', 'recruitment', 'recruitment:test', '避坑提示：测试保留', 'active', 85, 1, 0, 1, 85, ?, ?)`, now, now); err != nil {
		t.Fatal(err)
	}
	cp := &controlPlane{store: store, now: time.Now}
	tx, err := store.db.Begin()
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()
	tr := &planV2Trace{
		State:          stateFailed,
		FailureCode:    "MODEL_PROPOSAL_REJECTED",
		RecalledExpIDs: []string{"exp_boss_keep"},
	}
	if err := cp.recordMemoryOutcomes(context.Background(), tx, tr, stateFailed); err != nil {
		t.Fatal(err)
	}
	var status string
	var failures int
	if err := tx.QueryRow(`SELECT status, failures FROM control_trainer_experiences WHERE exp_id='exp_boss_keep'`).Scan(&status, &failures); err != nil {
		t.Fatal(err)
	}
	if status != "active" || failures != 1 {
		t.Fatalf("expected MODEL_PROPOSAL_REJECTED not to penalize/demote exp, got status=%s failures=%d", status, failures)
	}
}
