package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"image"
	"image/jpeg"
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
	if def.ConfigVersion != 3 || def.AntiBan.BrowsePaceMinMs != 2000 || def.AntiBan.BrowsePaceMaxMs != 6000 ||
		def.AntiBan.PostDeliveryMinMs != 4000 || def.AntiBan.PostDeliveryMaxMs != 10000 ||
		def.AntiBan.BatchRestMinMs != 4000 || def.AntiBan.BatchRestMaxMs != 10000 ||
		def.AntiBan.BatchSize != 4 || def.AntiBan.HourlySoftCap != 15 || !def.AntiBan.RequireJDScrollBeforeDelivery || !def.Perception.PreferShellCapture {
		t.Fatalf("unexpected default anti_ban_profile: %+v perception=%+v", *def.AntiBan, *def.Perception)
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
	if _, err := store.db.Exec(`INSERT INTO control_users(id) VALUES('u_rp')`); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`INSERT INTO control_devices(id,user_id,fingerprint_hash,token_hash,revoked,tenant_id)
		VALUES('dev_rp','u_rp','fprp','thrp',0,'default')`); err != nil {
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
	run2 := &planV2Run{Step: 2, Trace: planV2Trace{
		Revision: 1, TenantID: "default", DeviceID: "dev_rp",
		ExperienceV1: true, ExperienceOn: true, Durable: true, StepLimit: 2048,
	}}
	cp.recallDesensitizedAppTipsInternal(context.Background(), in2, run2, false)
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

func TestDetailScrollGateEnforcesReadBeforeDelivery(t *testing.T) {
	cfg := defaultPlanV2RuntimeConfig()
	in := &planV2Input{
		TaskID:       "task_jd_gate_1",
		Step:         4,
		Package:      "com.hpbr.bosszhipin",
		Capabilities: []string{"tap", "swipe", "back", "wait"},
		Controls: []planV2Node{
			{Ref: "e7", Resource: "com.hpbr.bosszhipin:id/btn_chat", Text: "立即沟通", Clickable: true, Bounds: []int{50, 920, 950, 990}},
		},
	}
	run := &planV2Run{
		Step:    4,
		Offered: in,
		Trace: planV2Trace{
			Steps: []planV2TraceStep{
				{Number: 1, ActionType: "open_app"},
				{Number: 2, ActionType: "tap"},
				{Number: 3, ActionType: "tap"},
			},
		},
	}
	prop := planV2Action{Type: "tap", Ref: "e7", summary: "点击立即沟通"}
	rewritten, enforced := enforceJDReadBeforeDelivery(in, run, prop, cfg)
	if !enforced || rewritten.Type != "swipe" || rewritten.Direction != "up" {
		t.Fatalf("expected zero-scroll btn_chat to be rewritten to JD read swipe, got enforced=%v action=%+v", enforced, rewritten)
	}
	// After 1 swipe reading the JD, autonomous delivery is allowed without human clicking.
	run.Trace.Steps = append(run.Trace.Steps, planV2TraceStep{Number: 4, ActionType: "swipe"})
	next, enforced2 := enforceJDReadBeforeDelivery(in, run, prop, cfg)
	if enforced2 || next.Type != "tap" || next.Ref != "e7" {
		t.Fatalf("expected delivery allowed after JD scroll, got enforced=%v action=%+v", enforced2, next)
	}
	// Pure-vision bottom bar tap without target_ref is also caught before scrolling.
	run.Trace.Steps = run.Trace.Steps[:3]
	px, py := 500, 940
	pvProp := planV2Action{Type: "tap", X: &px, Y: &py, summary: "准备点击底部立即沟通发起投递"}
	pvRewritten, pvEnforced := enforceJDReadBeforeDelivery(in, run, pvProp, cfg)
	if !pvEnforced || pvRewritten.Type != "swipe" {
		t.Fatalf("expected pure-vision zero-scroll delivery tap to be rewritten to swipe, got enforced=%v action=%+v", pvEnforced, pvRewritten)
	}
}

func TestRiskControlScreenImmediateHalt(t *testing.T) {
	risk := &planV2Input{
		Package: "com.hpbr.bosszhipin",
		Controls: []planV2Node{
			{Text: "安全验证"},
			{Text: "请向右滑动完成验证"},
		},
	}
	if !isRiskControlScreen(risk) {
		t.Fatal("expected captcha/security verification screen to trigger isRiskControlScreen")
	}
	normal := &planV2Input{
		Package: "com.hpbr.bosszhipin",
		Controls: []planV2Node{
			{Text: "C++开发实习生"},
			{Text: "立即沟通"},
		},
	}
	if isRiskControlScreen(normal) {
		t.Fatal("did not expect normal job detail screen to trigger isRiskControlScreen")
	}
}

func TestPureVisionL2EmptyControlsAccepted(t *testing.T) {
	var buf bytes.Buffer
	if err := jpeg.Encode(&buf, image.NewRGBA(image.Rect(0, 0, 16, 16)), nil); err != nil {
		t.Fatal(err)
	}
	in := &planV2Input{
		Package:      "com.android.settings",
		Capabilities: []string{"open_app", "tap", "swipe", "drag", "back", "finish"},
		Controls:     nil,
	}
	in.Level = "L2"
	in.Image = transientJPEG(base64.StdEncoding.EncodeToString(buf.Bytes()))
	if code := in.validateV33(); code != "" {
		t.Fatalf("expected Zero-A11y pure-vision L2 frame with 0 controls to pass validateV33, got %q", code)
	}
	inL3 := &planV2Input{
		Package:      "com.android.settings",
		Capabilities: []string{"tap", "back", "finish"},
		Controls:     nil,
	}
	inL3.Level = "L3"
	if code := inL3.validateV33(); code != "INVALID_PERCEPTION" {
		t.Fatalf("expected L3 frame with 0 controls and no image to be rejected, got %q", code)
	}
	inL3.Receipt = &planV2Receipt{ActionID: "act_finish", Result: "VERIFIED"}
	if code := inL3.validateV33(); code != "" {
		t.Fatalf("expected pure-vision terminal VERIFIED receipt round with 0 controls to pass validateV33, got %q", code)
	}
	// Verify standard Skia APP2 ICC_PROFILE segment is accepted while EXIF (APP1) is still rejected.
	raw := buf.Bytes()
	iccSeg := append([]byte{0xff, 0xe2, 0x00, 0x10}, append([]byte("ICC_PROFILE\x00"), 0x01, 0x01)...)
	withICC := append(append([]byte{}, raw[:2]...), append(iccSeg, raw[2:]...)...)
	in.Image = transientJPEG(base64.StdEncoding.EncodeToString(withICC))
	if code := in.validateV33(); code != "" {
		t.Fatalf("expected APP2 ICC_PROFILE JPEG to pass validateV33, got %q", code)
	}
	exifSeg := append([]byte{0xff, 0xe1, 0x00, 0x0a}, []byte("Exif\x00\x00\x00\x00")...)
	withExif := append(append([]byte{}, raw[:2]...), append(exifSeg, raw[2:]...)...)
	in.Image = transientJPEG(base64.StdEncoding.EncodeToString(withExif))
	if code := in.validateV33(); code != "INVALID_PERCEPTION" {
		t.Fatalf("expected EXIF APP1 JPEG to still be rejected, got %q", code)
	}
	// Verify pure-vision finish MAC proof confirms cleanly on the same foreground app/version.
	cp := &controlPlane{redeemKey: []byte("test-redeem-key-32-bytes-long-00")}
	proofIn := &planV2Input{TaskID: "task_pv_1", Package: "com.android.settings", Version: "16"}
	pend := planV2Pending{
		Action: "finish",
		Proof:  cp.planV2MAC("vision-finish-v1", proofIn.TaskID, proofIn.Package, proofIn.Version),
	}
	if !cp.confirmPlanV2(proofIn, pend) {
		t.Fatalf("expected pure-vision finish MAC proof to confirm on matching package/version")
	}
	if cp.confirmPlanV2(&planV2Input{TaskID: "task_pv_1", Package: "com.other.app", Version: "16"}, pend) {
		t.Fatalf("expected pure-vision finish MAC proof to fail on mismatched foreground package")
	}
}
