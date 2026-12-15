package main

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
)

func TestFullChineseCoTAndLocalS1S2Redaction(t *testing.T) {
	// 1. Natural 1-3 sentence Chinese reasoning with numbers, punctuation, reasoning words & context words must pass intact.
	cot := "因为当前页面显示 BOSS 直聘的 C++ 实习生岗位列表（共 15 条），且顶部筛选栏已选中实习，所以我先点击第一条岗位卡片查看详情；如果弹出登录框则按安全底线暂停。"
	got, cls := classifyPlanV2Summary(cot, "C++ 实习生", []modelMessage{stringMessage("user", `{"goal":"投递 C++ 实习生"}`)})
	if cls != "accepted" || got != cot {
		t.Fatalf("expected full Chinese CoT to pass intact, got class=%q text=%q", cls, got)
	}

	// 2. S1/S2 sensitive fields must be locally redacted in-place without discarding the rest of the thought chain.
	sensitive := "看到验证页提示输入密码: Abc123456 和验证码：849201，并显示手机号 13812345678 与卡号 6222021234567890123，因此立即暂停等待机主接管。"
	redacted, cls2 := classifyPlanV2Summary(sensitive, "", nil)
	if cls2 != "accepted" {
		t.Fatalf("expected locally redacted CoT to be accepted, got class=%q", cls2)
	}
	for _, leak := range []string{"Abc123456", "849201", "13812345678", "6222021234567890123"} {
		if strings.Contains(redacted, leak) {
			t.Fatalf("sensitive value %q leaked into thought_summary: %q", leak, redacted)
		}
	}
	if !strings.Contains(redacted, "因此立即暂停等待机主接管") {
		t.Fatalf("non-sensitive reasoning should be preserved after local redaction, got %q", redacted)
	}
}

func TestObserveHiddenFromModelButPreservedForInternalResearch(t *testing.T) {
	in := &planV2Input{
		TaskID:       "task_0123456789abcdef0123456789abcdef",
		Step:         1,
		Goal:         "帮我查找设置中的存储空间",
		Package:      "com.android.settings",
		Capabilities: []string{"open_app", "tap", "double_tap", "long_press", "drag", "multi_touch", "back", "home", "wait", "observe", "finish", "fail"},
		Controls: []planV2Node{
			{Ref: "e1", Role: "TextView", Text: "存储", Clickable: false},
		},
	}
	trace := planV2Trace{TaskID: in.TaskID, webConfig: planV2WebConfig{backend: "public_tech"}}

	// 1. Model grammar must hide "observe" and expose Open-AutoGLM recovery SOP + cloud skills.
	grammar := planV2Grammar(in, trace)
	if strings.Contains(grammar, "\nobserve:") {
		t.Fatalf("expected observe to be hidden from model grammar, got:\n%s", grammar)
	}
	for _, want := range []string{"skill_web_search", "skill_multi_ai_explore", "最多连续 wait 3 次", "double_tap", "drag", "multi_touch", "home"} {
		if !strings.Contains(grammar, want) {
			t.Fatalf("expected grammar to contain %q", want)
		}
	}

	// 2. Projected model capabilities must omit "observe".
	proj := planV2ProjectContext(in, trace, "")
	for _, cap := range proj.Capabilities {
		if cap == "observe" {
			t.Fatalf("projected capabilities should hide observe from model")
		}
	}

	// 3. Internal Capabilities & planV2ActionTypes STILL retain "observe" for yieldPublicResearch.
	hasObserveInTypes := false
	for _, a := range planV2ActionTypes {
		if a == "observe" {
			hasObserveInTypes = true
			break
		}
	}
	if !hasObserveInTypes {
		t.Fatalf("planV2ActionTypes must retain observe for internal yieldPublicResearch")
	}
}

func TestFullGesturesAndNonClickableVisualTap(t *testing.T) {
	c := &controlPlane{}
	in := &planV2Input{
		TaskID:       "task_0123456789abcdef0123456789abcdef",
		Step:         2,
		Package:      "com.example.game",
		Capabilities: []string{"tap", "double_tap", "long_press", "drag", "multi_touch", "home", "back", "wait", "fail"},
		Controls: []planV2Node{
			{Ref: "e1", Role: "TextView", Text: "开始游戏", Clickable: false, Editable: false},
			{Ref: "e2", Role: "TextView", Text: "禁用按钮", Surface: "disabled", Clickable: false},
		},
	}
	run := &planV2Run{Offered: in}

	// 1. Visible clickable=false control must NOT be hard-rejected as NOT_CLICKABLE.
	if code := c.checkPlanV2Action(in, run, planV2Action{Type: "tap", Ref: "e1"}); code != "" {
		t.Fatalf("expected visible non-clickable tap to pass, got %q", code)
	}
	// Disabled control still rejected.
	if code := c.checkPlanV2Action(in, run, planV2Action{Type: "tap", Ref: "e2"}); code != "NOT_CLICKABLE" {
		t.Fatalf("expected disabled control tap to return NOT_CLICKABLE, got %q", code)
	}

	// 2. Parse & validate double_tap(x,y), drag(x1,y1,x2,y2,duration_ms), multi_touch(strokes), home.
	cases := []string{
		`{"action_type":"double_tap","x":500,"y":600,"thought_summary":"双击打开目标图标。"}`,
		`{"action_type":"drag","x1":200,"y1":800,"x2":450,"y2":650,"duration_ms":600,"thought_summary":"按住左手摇杆向右上移动。"}`,
		`{"action_type":"multi_touch","strokes":[{"points":[{"x":200,"y":800},{"x":300,"y":750}],"start_ms":0,"duration_ms":500},{"points":[{"x":820,"y":780}],"start_ms":100,"duration_ms":90}],"thought_summary":"左手推摇杆的同时右手点击攻击键。"}`,
		`{"action_type":"home","thought_summary":"当前页无响应，先回到桌面再重新打开目标应用。"}`,
		`{"action_type":"long_press","x":512,"y":420,"duration_ms":850,"thought_summary":"长按弹出快捷菜单。"}`,
	}
	for _, raw := range cases {
		act, err := parsePlanV2Action(raw)
		if err != nil {
			t.Fatalf("failed to parse action %s: %v", raw, err)
		}
		if code := c.checkPlanV2Action(in, run, act); code != "" {
			t.Fatalf("expected action %s to pass checkPlanV2Action, got %q", act.Type, code)
		}
	}
}

func TestSkillCallsParsing(t *testing.T) {
	var webResp modelResponse
	_ = json.Unmarshal([]byte(`{"choices":[{"finish_reason":"stop","message":{"content":"{\"action_type\":\"skill_web_search\",\"query\":\"OriginOS 无障碍 权限 开关位置\",\"thought_summary\":\"当前设置项找不到入口，先联网查一下。\"}"}}]}`), &webResp)
	call, ok := parsePlanV2SkillCall(webResp)
	if !ok || call.Kind != "skill_web_search" || call.Query != "OriginOS 无障碍 权限 开关位置" {
		t.Fatalf("expected skill_web_search parse to succeed, got ok=%v call=%+v", ok, call)
	}

	var multiResp modelResponse
	_ = json.Unmarshal([]byte(`{"choices":[{"finish_reason":"stop","message":{"content":"{\"action_type\":\"skill_multi_ai_explore\",\"problem\":\"连续两次点击沟通按钮无响应\",\"context\":\"当前停留在职位详情页，底部按钮可能是自绘视图\"}"}}]}`), &multiResp)
	call2, ok2 := parsePlanV2SkillCall(multiResp)
	if !ok2 || call2.Kind != "skill_multi_ai_explore" || call2.Problem == "" {
		t.Fatalf("expected skill_multi_ai_explore parse to succeed, got ok=%v call=%+v", ok2, call2)
	}
}

func TestTrainerThreeTierTipsShortcutsAndSpotCheck(t *testing.T) {
	ctx := context.Background()
	store, err := openControlStore(ctx, filepath.Join(t.TempDir(), "control.db"), strings.Repeat("k", 32))
	if err != nil {
		t.Fatalf("openControlStore: %v", err)
	}
	defer store.db.Close()

	c := newControlPlane(store, strings.Repeat("o", 32), "https://relay.example", "", nil)

	// Seed user, device, workflow, and task using exact openControlStore schema.
	_, err = store.db.ExecContext(ctx, `INSERT INTO control_users(id) VALUES('u1')`)
	if err != nil {
		t.Fatal(err)
	}
	_, err = store.db.ExecContext(ctx, `INSERT INTO control_devices(id,user_id,fingerprint_hash,token_hash,revoked,tenant_id) VALUES('dev1','u1','fp1','th1',0,'default')`)
	if err != nil {
		t.Fatal(err)
	}
	_, err = store.db.ExecContext(ctx, `INSERT OR IGNORE INTO control_workflows(id,version,contract,active) VALUES('general_explore',1,X'7B7D',1)`)
	if err != nil {
		t.Fatal(err)
	}
	taskID := "task_0123456789abcdef0123456789abcdef"
	_, err = store.db.ExecContext(ctx, `INSERT INTO control_tasks(id,device_id,request_id,request_hash,workflow_id,workflow_version,input,status,created_at,quota_day,tenant_id)
 VALUES(?,'dev1','req_vc93','rh','general_explore',1,'{}','VERIFIED_DONE',1000,'2026-12-15','default')`, taskID)
	if err != nil {
		t.Fatal(err)
	}
	tr := planV2Trace{
		TaskID:             taskID,
		TenantID:           "default",
		DeviceID:           "dev1",
		EntryPackage:       "com.hpbr.bosszhipin",
		EntryVersion:       "120500",
		EntrySigningDigest: strings.Repeat("a", 64),
		AppPackage:         "com.hpbr.bosszhipin",
		AppVersion:         "120500",
		SigningDigest:      strings.Repeat("a", 64),
		State:              stateVerified,
		Confirmed:          true,
		Durable:            true,
		Revision:           1,
		ExperienceV1:       true,
		ExperienceOn:       true,
		ExperienceEpoch:    0,
		TrainerContext:     &trainerContext{ROM: "OriginOS", AndroidAPI: 36, Scope: "third_party", Intent: "recruitment"},
		Steps: []planV2TraceStep{
			{Number: 1, ActionType: "open_app", AppPackage: "com.hpbr.bosszhipin", Result: "APPLIED"},
			{Number: 2, ActionType: "tap", AppPackage: "com.hpbr.bosszhipin", TargetResource: "com.hpbr.bosszhipin:id/btn_chat", Result: "NO_CHANGE", Reason: "NO_EFFECT"},
			{Number: 3, ActionType: "input_text", AppPackage: "com.hpbr.bosszhipin", TargetResource: "com.hpbr.bosszhipin:id/password_input", Result: "APPLIED"}, // must be stripped!
			{Number: 4, ActionType: "tap", AppPackage: "com.hpbr.bosszhipin", TargetResource: "com.hpbr.bosszhipin:id/btn_chat_parent", Result: "APPLIED"},
			{Number: 5, ActionType: "finish", AppPackage: "com.hpbr.bosszhipin", Result: "VERIFIED"},
		},
	}
	rawTrace, _ := json.Marshal(tr)
	_, err = store.db.ExecContext(ctx, `INSERT INTO control_plan_v2(task_id,state,trace_json,step_no,pending_json,binding_hash,invalidated) VALUES(?,?,?,5,'{}',?,0)`,
		tr.TaskID, stateVerified, string(rawTrace), strings.Repeat("b", 64))
	if err != nil {
		t.Fatal(err)
	}

	// Tier 1: immediate post-task self-training strips sensitive input_text and distills BOTH shortcut and pitfall Tip!
	stats, err := c.runPrivateAutoTrainerCycleInternal(ctx, false)
	if err != nil {
		t.Fatalf("runPrivateAutoTrainerCycleInternal: %v", err)
	}
	if stats.StepsStrippedSensitive < 1 || stats.CreatedTips < 1 || stats.CreatedShortcuts < 1 {
		t.Fatalf("expected stripped sensitive >=1, tip >=1, shortcut >=1, got %+v", stats)
	}

	// Tier 2: daily AI quality inspection reviews pending_review & promotes high-quality cards.
	dailyStats, err := c.runDailyTrainerInspection(ctx)
	if err != nil {
		t.Fatalf("runDailyTrainerInspection: %v", err)
	}
	if dailyStats.Reviewed < 1 || dailyStats.Promoted < 1 {
		t.Fatalf("expected daily inspection to review & promote pending cards, got %+v", dailyStats)
	}

	// Tier 3: GET /trainer/spot-check samples recent experiences; POST approve & ban_rollback work.
	items, err := c.sampleTrainerSpotCheck(ctx, 5)
	if err != nil || len(items) < 2 {
		t.Fatalf("expected >=2 spot-check items (tip+shortcut), got err=%v count=%d", err, len(items))
	}

	// Test HTTP handler directly for GET + POST approve + POST ban_rollback.
	wGet := httptest.NewRecorder()
	rGet := httptest.NewRequest(http.MethodGet, "/trainer/spot-check?limit=4", nil)
	c.serveTrainerSpotCheck(wGet, rGet, trainerOperator)
	if wGet.Code != 200 {
		t.Fatalf("GET /trainer/spot-check status=%d body=%s", wGet.Code, wGet.Body.String())
	}

	approveBody := `{"exp_id":"` + items[0].ExpID + `","decision":"approve"}`
	wApp := httptest.NewRecorder()
	rApp := httptest.NewRequest(http.MethodPost, "/trainer/spot-check", strings.NewReader(approveBody))
	rApp.Header.Set("Content-Type", "application/json")
	c.serveTrainerSpotCheck(wApp, rApp, trainerOperator)
	if wApp.Code != 200 || !strings.Contains(wApp.Body.String(), `"status":"trusted"`) {
		t.Fatalf("POST approve failed: code=%d body=%s", wApp.Code, wApp.Body.String())
	}

	banBody := `{"exp_id":"` + items[1].ExpID + `","decision":"ban_rollback"}`
	wBan := httptest.NewRecorder()
	rBan := httptest.NewRequest(http.MethodPost, "/trainer/spot-check", strings.NewReader(banBody))
	rBan.Header.Set("Content-Type", "application/json")
	c.serveTrainerSpotCheck(wBan, rBan, trainerOperator)
	if wBan.Code != 200 || !strings.Contains(wBan.Body.String(), `"status":"banned"`) {
		t.Fatalf("POST ban_rollback failed: code=%d body=%s", wBan.Code, wBan.Body.String())
	}

	// Banned experience must NEVER be recalled into live prompts.
	tx, _ := store.db.BeginTx(ctx, nil)
	recalled := recallTrainerExperiences(ctx, tx, "com.hpbr.bosszhipin", "recruitment")
	tx.Rollback()
	if len(recalled) != 1 {
		t.Fatalf("expected only the 1 trusted experience to be recalled after banning the other, got %v", recalled)
	}
}

func TestL1ControlsWithBounds1000AcceptedByValidateV33(t *testing.T) {
	in := &planV2Input{
		Package: "com.hpbr.bosszhipin",
		Controls: []planV2Node{
			{Ref: "e1", Role: "TextView", Text: "c++开发实习生", Bounds: []int{50, 200, 950, 300}, Clickable: false},
			{Ref: "e2", Role: "Button", Text: "立即沟通", Bounds: []int{600, 900, 960, 970}, Clickable: true},
		},
	}
	in.Level = "L1"
	if code := in.validateV33(); code != "" {
		t.Fatalf("expected L1 controls with normalized bounds_1000 to pass validateV33, got %q", code)
	}
	bad := &planV2Input{
		Package: "com.hpbr.bosszhipin",
		Controls: []planV2Node{
			{Ref: "e1", Role: "TextView", Text: "bad", Bounds: []int{900, 200, 100, 300}},
		},
	}
	bad.Level = "L1"
	if code := bad.validateV33(); code != "INVALID_PERCEPTION" {
		t.Fatalf("expected malformed L1 bounds_1000 to be rejected, got %q", code)
	}
}
