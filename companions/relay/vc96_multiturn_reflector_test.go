package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestVC96PlanV2InputTokensMultimodalAndMultiTurn(t *testing.T) {
	msgs := []modelMessage{
		stringMessage("system", "You are Mika Android GUI agent."),
		stringMessage("user", "[Step 1] app=com.hpbr.bosszhipin visible=[C++实习@(500,300)]"),
		stringMessage("assistant", `{"action_type":"tap","x":500,"y":300,"thought_summary":"点击第一个C++实习职位卡片"}`),
		{
			Role: "user",
			Content: json.RawMessage(`[{"type":"text","text":"[Step 2] detail page"},{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,abc"}}]`),
		},
	}
	toks := planV2InputTokens(msgs)
	if toks <= planV2TokensPerImage || toks >= 16384 {
		t.Fatalf("expected reasonable multimodal token estimate, got %d", toks)
	}
	toks5 := planV2InputTokensWithImages([]modelMessage{
		stringMessage("system", "system prompt"),
		stringMessage("user", "step 1"),
		stringMessage("assistant", "action 1"),
		stringMessage("user", "step 2"),
	}, 5)
	if toks5 < 5*planV2TokensPerImage || toks5 >= 16384 {
		t.Fatalf("expected 5-image token estimate in [4500,16384), got %d", toks5)
	}
}

func TestVC96VisionRingBufferCapEvictionTTLAndSensitiveExclusion(t *testing.T) {
	now := time.Date(2026, 12, 15, 10, 0, 0, 0, time.UTC)
	cache := newPlanV2VisionCache(func() time.Time { return now })
	in := fixtureV36Image(t)
	jpeg := in.Image

	// S1/S2 sensitive page must NEVER be cached.
	if cache.Put("task_a", 1, jpeg, true) {
		t.Fatal("sensitive frame must not be cached")
	}
	if _, frames, _ := cache.Stats(); frames != 0 {
		t.Fatalf("expected 0 cached frames after sensitive refusal, got %d", frames)
	}

	// Keep-last-5 sliding window per task.
	for step := 1; step <= 7; step++ {
		if !cache.Put("task_a", step, jpeg, false) {
			t.Fatalf("put step %d failed", step)
		}
	}
	recent := cache.Recent("task_a", 5, 7)
	if len(recent) != 5 || recent[0].Step != 3 || recent[4].Step != 7 {
		t.Fatalf("expected steps 3..7 in ring buffer, got %+v", recent)
	}

	// Global memory cap enforcement (set tight cap for deterministic test).
	cache.maxBytes = len(jpeg) * 3
	cache.Put("task_b", 1, jpeg, false)
	_, frames, totalBytes := cache.Stats()
	if totalBytes > cache.maxBytes {
		t.Fatalf("global cap exceeded: bytes=%d max=%d frames=%d", totalBytes, cache.maxBytes, frames)
	}

	// Immediate eviction on task completion/cancel.
	cache.Delete("task_a")
	if got := cache.Recent("task_a", 5, 10); len(got) != 0 {
		t.Fatalf("expected task_a evicted immediately, got %d frames", len(got))
	}

	// 35-minute TTL exceeds 30m PAUSED_FOR_HUMAN: still present at 16m, evicted past 35m.
	now = now.Add(16 * time.Minute)
	if tasks, frames, _ := cache.Stats(); tasks != 1 || frames != 1 {
		t.Fatalf("expected cache to survive 16m human hold, got tasks=%d frames=%d", tasks, frames)
	}
	now = now.Add(20 * time.Minute)
	if tasks, frames, totalBytes := cache.Stats(); tasks != 0 || frames != 0 || totalBytes != 0 {
		t.Fatalf("expected TTL eviction past 35m to clear cache, got tasks=%d frames=%d bytes=%d", tasks, frames, totalBytes)
	}
}

func TestVC96BuildMultiTurnKeepLast5ImagesAndPreserveAllThoughts(t *testing.T) {
	in := fixtureV36Image(t)
	jpeg := in.Image
	steps := make([]planV2TraceStep, 0, 6)
	cached := make([]cachedVisionFrame, 0, 6)
	for k := 1; k <= 6; k++ {
		steps = append(steps, planV2TraceStep{
			Number:         k,
			ActionType:     "tap",
			AppPackage:     "com.hpbr.bosszhipin",
			Result:         "APPLIED",
			UserSummary:    fmt.Sprintf("app=com.hpbr.bosszhipin step=%d", k),
			ThoughtSummary: fmt.Sprintf("第%d步思考：查看第%d个岗位", k, k),
			ActionSummary:  fmt.Sprintf(`{"action_type":"tap","x":500,"y":%d,"thought_summary":"第%d步思考：查看第%d个岗位"}`, 200+k*80, k, k),
			HadImage:       true,
		})
		cached = append(cached, cachedVisionFrame{Step: k, Frame: jpeg, Bytes: len(jpeg)})
	}

	msgs, attachments := buildMultiTurnMessages(
		stringMessage("system", "sys"),
		stringMessage("user", `{"step":7,"goal":"browse 3 jobs"}`),
		steps,
		20,
		7,
		jpeg,
		cached,
		5,
	)

	// 1 system + 6*(user+assistant) + 1 current user = 14 messages.
	if len(msgs) != 14 {
		t.Fatalf("expected 14 multi-turn messages at step 7, got %d", len(msgs))
	}
	// Exactly 5 images attached: steps 3, 4, 5, 6 + live step 7.
	if len(attachments) != 5 {
		t.Fatalf("expected 5 attached images, got %d", len(attachments))
	}
	// Steps 1 and 2 user messages must carry "[Step k 截图已省略]" and NOT be in attachments.
	if _, has1 := attachments[1]; has1 || !strings.Contains(string(msgs[1].Content), "Step 1 截图已省略") {
		t.Fatalf("step 1 should omit image with marker, content=%s", string(msgs[1].Content))
	}
	if _, has2 := attachments[3]; has2 || !strings.Contains(string(msgs[3].Content), "Step 2 截图已省略") {
		t.Fatalf("step 2 should omit image with marker, content=%s", string(msgs[3].Content))
	}
	// Step 1 and 2 assistant thoughts must still be preserved in full.
	if !strings.Contains(string(msgs[2].Content), "第1步思考") || !strings.Contains(string(msgs[4].Content), "第2步思考") {
		t.Fatalf("historical assistant thoughts must never be dropped")
	}
	// Steps 3, 4, 5, 6, 7 user indices (5, 7, 9, 11, 13) must all carry real JPEGs.
	for _, idx := range []int{5, 7, 9, 11, 13} {
		if attachments[idx] == "" {
			t.Fatalf("expected attached image at message index %d", idx)
		}
	}
}

func TestVC96UpstreamMultiImageLimitFallback5To3To2To1PreservesTextHistory(t *testing.T) {
	g := installGateway(t)
	device := newTestInstallation(t)
	token, _ := device.register(t, g, device.fp, 200)
	up := newStepUpstream("offline-fixture")
	up.gateway = &planV2Gateway{
		live: &planV2Routes{
			primary: planV2Capabilities{name: "vlm-main", window: 16384, output: 1024, vision: true},
			backup:  planV2Capabilities{name: "vlm-backup", window: 16384, output: 1024, vision: true},
		},
	}
	g.control.upstream = up

	inBase := fixtureV36Image(t)
	taskID := "task_" + strings.Repeat("9", 32)
	// Pre-populate ring buffer with steps 1..5 frames & turn memory so step 6 starts with 5 images.
	for k := 1; k <= 5; k++ {
		g.control.visionCache().Put(taskID, k, inBase.Image, false)
		g.control.visionCache().PutTurn(taskID, cachedTurnMemory{
			Step:           k,
			UserSummary:    fmt.Sprintf("app=%s item=%d", inBase.Package, k),
			ThoughtSummary: fmt.Sprintf("思考%d", k),
			ActionSummary:  fmt.Sprintf(`{"action_type":"tap","x":%d,"y":%d,"thought_summary":"思考%d"}`, 100+k*150, 200+k*120, k),
			HadImage:       true,
		})
	}

	var observedImages []int
	var observedMsgCounts []int
	up.client.Transport = v33ReplyTransport(func(r *http.Request) (*http.Response, error) {
		raw, _ := io.ReadAll(r.Body)
		var wire struct {
			Messages []modelMessage `json:"messages"`
		}
		if err := json.Unmarshal(raw, &wire); err != nil {
			t.Fatalf("invalid wire json: %v", err)
		}
		imgCount := bytes.Count(raw, []byte(`"type":"image_url"`))
		observedImages = append(observedImages, imgCount)
		observedMsgCounts = append(observedMsgCounts, len(wire.Messages))
		// Reject anything > 1 image with HTTP 413 to verify 5 -> 3 -> 2 -> 1 step-down.
		if imgCount > 1 {
			return &http.Response{
				StatusCode: 413,
				Header:     make(http.Header),
				Body:       io.NopCloser(strings.NewReader(`{"error":{"message":"too many images"}}`)),
			}, nil
		}
		reply := `{"choices":[{"message":{"content":"{\"action_type\":\"swipe\",\"direction\":\"up\",\"thought_summary\":\"滑向下一页查看更多岗位\",\"progress_note\":\"已浏览2个岗位\"}"},"finish_reason":"stop"}]}`
		return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(reply))}, nil
	})

	// Seed a running step-5 task with 5 prior steps in control_plan_v2.
	steps := make([]planV2TraceStep, 0, 5)
	for k := 1; k <= 5; k++ {
		steps = append(steps, planV2TraceStep{
			Number:         k,
			ActionType:     "tap",
			AppPackage:     inBase.Package,
			Result:         "APPLIED",
			UserSummary:    fmt.Sprintf("app=%s item=%d", inBase.Package, k),
			ThoughtSummary: fmt.Sprintf("思考%d", k),
			ActionSummary:  fmt.Sprintf(`{"action_type":"tap","x":%d,"y":%d,"thought_summary":"思考%d"}`, 100+k*150, 200+k*120, k),
			HadImage:       true,
		})
	}
	in := inBase
	in.TaskID = taskID
	in.Step = 6
	in.FrameID = fmt.Sprintf("%032x", 6)
	in.Version = "1"
	in.Apps = []planV2App{{Package: in.Package, Version: in.Version, Label: "Boss", Signer: digest("fixture")}}
	in.Capabilities = []string{"tap", "swipe", "back", "drag", "multi_touch", "wait", "finish", "fail"}
	in.Receipt = &planV2Receipt{ActionID: "act_" + strings.Repeat("5", 32), Result: "APPLIED"}

	// Create valid task row and step 5 state.
	reqDummy := httptest.NewRequest(http.MethodPost, g.base+"/api/v1/agent/step", nil)
	reqDummy.Header.Set("Authorization", "Bearer "+token)
	reqDummy.Header.Set("X-Mika-Device-Fingerprint", device.fp)
	var devID, tenantID string
	if err := g.control.store.db.QueryRow(`SELECT id, tenant_id FROM control_devices LIMIT 1`).Scan(&devID, &tenantID); err != nil {
		t.Fatal(err)
	}
	id := controlIdentity{id: devID, tenant: tenantID, version: 96}
	now := time.Now()
	tx, err := g.control.store.db.Begin()
	if err != nil {
		t.Fatal(err)
	}
	if err := ensureGeneralBase(context.Background(), tx, g.control.store, now.Unix()); err != nil {
		t.Fatal(err)
	}
	scope := g.control.planV2Scope(&in)
	if _, err := tx.Exec(`INSERT INTO control_tasks(id,device_id,tenant_id,request_id,request_hash,workflow_id,workflow_version,input,status,created_at,claimed_at,claim_id,step_count,quota_day)
		VALUES(?,?,?,?,?,?,2,'','RUNNING',?,?,?,?,?)`,
		taskID, devID, tenantID, taskID, scope, generalID, now.Unix(), now.Unix(), taskID, 5, ""); err != nil {
		t.Fatal(err)
	}
	trace := planV2Trace{
		TaskID: taskID, TenantID: tenantID, DeviceID: devID, State: stateRunning, StepLimit: 30,
		Revision: 1, AppPackage: in.Package, AppVersion: in.Version, Steps: steps[:4],
		Unchanged: true, // exercises full 5-image reflection window fallback (5 -> 3 -> 2 -> 1)
		Metrics:   &planV2Metrics{Version: 1},
	}
	pending := planV2Pending{
		ID: "act_" + strings.Repeat("5", 32), Action: "swipe", Checked: true, IssuedAt: now.UnixMilli(),
		UserSummary: steps[4].UserSummary, ThoughtSummary: steps[4].ThoughtSummary,
		ActionSummary: steps[4].ActionSummary, HadImage: true,
	}
	tj, _ := json.Marshal(trace)
	pj, _ := json.Marshal(pending)
	binding := g.control.planV2Binding(reqDummy, id)
	if _, err := tx.Exec(`INSERT INTO control_plan_v2(task_id,trace_json,state,step_no,pending_json,binding_hash) VALUES(?,?,'RUNNING',5,?,?)`,
		taskID, string(tj), string(pj), binding); err != nil {
		t.Fatal(err)
	}
	if err := tx.Commit(); err != nil {
		t.Fatal(err)
	}

	raw, _ := json.Marshal(struct {
		*planV2Input
		JPEG string `json:"image_base64,omitempty"`
	}{&in, string(in.Image)})
	req := httptest.NewRequest(http.MethodPost, g.base+"/api/v1/agent/step", bytes.NewReader(raw))
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("X-Mika-Plan", "v2")
	req.Header.Set("X-Mika-Perception", "L2")
	req.Header.Set("X-Mika-Version-Code", "96")
	req.Header.Set("Authorization", "Bearer "+token)
	req.Header.Set("X-Mika-Device-Fingerprint", device.fp)
	w := httptest.NewRecorder()
	g.ServeHTTP(w, req)

	if w.Code != 200 {
		t.Fatalf("expected 200 after 5->3->2->1 fallback, got %d: %s", w.Code, w.Body.String())
	}
	// Verify exact step-down sequence 5 -> 3 -> 2 -> 1!
	wantSeq := []int{5, 3, 2, 1}
	if len(observedImages) != len(wantSeq) {
		t.Fatalf("expected image fallback sequence %v, got %v", wantSeq, observedImages)
	}
	for i, want := range wantSeq {
		if observedImages[i] != want {
			t.Fatalf("fallback step %d: want %d images, got %d (full=%v)", i, want, observedImages[i], observedImages)
		}
		// Full multi-turn text history (1 system + 5*2 history + 1 live = 12 messages) must NEVER be dropped!
		if observedMsgCounts[i] != 12 {
			t.Fatalf("fallback step %d dropped text history: messages=%d want=12", i, observedMsgCounts[i])
		}
	}
	// Verify Notetaker progress_note persisted in trace_json!
	var savedTrace string
	if err := g.control.store.db.QueryRow(`SELECT trace_json FROM control_plan_v2 WHERE task_id=?`, taskID).Scan(&savedTrace); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(savedTrace, "已浏览2个岗位") {
		t.Fatalf("expected Notetaker progress_note persisted in trace_json, got: %s", savedTrace)
	}
}

func TestVC96ReflectorTriggersAndLoopHardRejection(t *testing.T) {
	// 1. Normal forward progress must NOT trigger Reflector.
	normal := &planV2Trace{
		ConsecutiveNoEffect: 0,
		PagePeriod:          0,
		Steps: []planV2TraceStep{
			{Number: 1, ActionType: "tap", HasTapXY: true, TapX: 300, TapY: 300, Result: "APPLIED"},
			{Number: 2, ActionType: "back", Result: "APPLIED"},
			{Number: 3, ActionType: "tap", HasTapXY: true, TapX: 300, TapY: 650, Result: "APPLIED"},
		},
	}
	if trig := detectReflectionTrigger(normal); trig.Triggered {
		t.Fatalf("normal progress must not trigger reflection: %+v", trig)
	}

	// 2. Two taps within normalized distance < 60 in last 6 steps MUST trigger Reflector.
	repeatTap := &planV2Trace{
		Steps: []planV2TraceStep{
			{Number: 1, ActionType: "tap", HasTapXY: true, TapX: 420, TapY: 310, Result: "APPLIED"},
			{Number: 2, ActionType: "back", Result: "APPLIED"},
			{Number: 3, ActionType: "tap", HasTapXY: true, TapX: 445, TapY: 325, Result: "APPLIED"},
		},
	}
	trig := detectReflectionTrigger(repeatTap)
	if !trig.Triggered || trig.Reason != "repeated_tap_region" || trig.ForbiddenTap == nil {
		t.Fatalf("expected repeated_tap_region trigger, got %+v", trig)
	}

	// 3. Server-side hard rejection must block tapping near forbidden (445,325) again,
	//    and allow tapping a different item at (445,700) or swiping up.
	bx, by := 450, 330
	if rejected, _ := isRepeatedLoopAction(planV2Action{Type: "tap", X: &bx, Y: &by}, nil, repeatTap, trig); !rejected {
		t.Fatal("expected repeated tap within <60 to be hard rejected")
	}
	nx, ny := 445, 700
	if rejected, _ := isRepeatedLoopAction(planV2Action{Type: "tap", X: &nx, Y: &ny}, nil, repeatTap, trig); rejected {
		t.Fatal("different item tap far away must be allowed")
	}
	if rejected, _ := isRepeatedLoopAction(planV2Action{Type: "swipe", Direction: "up"}, nil, repeatTap, trig); rejected {
		t.Fatal("swipe breakout action must be allowed")
	}

	// 4. Consecutive 2x NO_EFFECT triggers Reflector.
	noEff := &planV2Trace{
		ConsecutiveNoEffect: 2,
		Steps: []planV2TraceStep{
			{Number: 1, ActionType: "tap", HasTapXY: true, TapX: 500, TapY: 500, Result: "NO_CHANGE"},
			{Number: 2, ActionType: "tap", HasTapXY: true, TapX: 500, TapY: 500, Result: "NO_CHANGE"},
		},
	}
	if trig2 := detectReflectionTrigger(noEff); !trig2.Triggered {
		t.Fatal("expected 2x consecutive NO_EFFECT to trigger reflection")
	}

	// 5. Page oscillation A->B->A->B triggers Reflector.
	osc := &planV2Trace{
		PagePeriod: 2,
		Steps:      []planV2TraceStep{{Number: 1, ActionType: "back", Result: "APPLIED"}},
	}
	if trig3 := detectReflectionTrigger(osc); !trig3.Triggered {
		t.Fatal("expected page oscillation to trigger reflection")
	}
}

func TestRelayLoginGateAndDurableEmptyOutputHold(t *testing.T) {
	// 1. Login gate screen (BOSS GetStartedActivity2 / SMS login) detected on non-login goals even if S1 override is ON,
	//    and only bypassed when BOTH S1 override is ON AND the goal explicitly requests login.
	loginIn := &planV2Input{
		Package: "com.hpbr.bosszhipin",
		Goal:    "打开BOSS直聘，投递c++和linux相关的岗位",
		Controls: []planV2Node{
			{Ref: "e1", Text: "微信登录", Resource: "com.hpbr.bosszhipin:id/tv_action_name"},
			{Ref: "e2", Text: "一键登录", Resource: "com.hpbr.bosszhipin:id/tv_action_name"},
			{Ref: "e3", Text: "其他方式登录", Resource: "com.hpbr.bosszhipin:id/tv_other_login"},
			{Ref: "e4", Text: "已阅读并同意《BOSS直聘用户协议》和《隐私政策》"},
		},
	}
	if !isLoginGateScreen(loginIn) {
		t.Fatal("expected login gate screen to be detected when S1 is OFF")
	}
	loginS1OnNonLoginGoal := *loginIn
	loginS1OnNonLoginGoal.SafetyOverrideS1 = true
	if !isLoginGateScreen(&loginS1OnNonLoginGoal) {
		t.Fatal("unexpected mid-task logout on non-login goal must still pause even when S1 override is ON")
	}
	loginS1OnExplicitGoal := loginS1OnNonLoginGoal
	loginS1OnExplicitGoal.Goal = "帮我登录BOSS直聘账号"
	if isLoginGateScreen(&loginS1OnExplicitGoal) {
		t.Fatal("explicit login goal with S1 override ON must be allowed")
	}
	smsLogin := &planV2Input{
		Package: "com.hpbr.bosszhipin",
		Goal:    "投递c++岗位",
		Controls: []planV2Node{
			{Ref: "e1", Text: "登录/注册"},
			{Ref: "e2", Text: "首次验证通过即注册BOSS直聘账号"},
			{Ref: "e3", Text: "接收不到短信"},
			{Ref: "e4", Text: "下一步"},
		},
	}
	if !isLoginGateScreen(smsLogin) {
		t.Fatal("expected SMS login/register gate screen to be detected")
	}
	normalFeed := &planV2Input{
		Package: "com.hpbr.bosszhipin",
		Controls: []planV2Node{
			{Ref: "e1", Text: "C++开发实习生"},
			{Ref: "e2", Text: "立即沟通"},
			{Ref: "e3", Text: "推荐"},
		},
	}
	if isLoginGateScreen(normalFeed) {
		t.Fatal("normal job list must not be flagged as login gate")
	}

	// 2. Durable session holds on transient MODEL_EMPTY_OUTPUT; single-shot task does not.
	now := time.Now()
	c := &controlPlane{now: func() time.Time { return now }}
	singleRun := &planV2Run{
		Step:    1,
		Created: now.Unix(),
		Pending: planV2Pending{
			ID:         "act_0123456789abcdef0123456789abcdef",
			Checkpoint: &planV2Checkpoint{Observation: strings.Repeat("a", 64), StartedAt: now.UnixMilli(), ReadyAt: now.Add(time.Minute).UnixMilli()},
		},
		Trace: planV2Trace{
			Revision: 1,
			State:    stateRunning,
			Metrics:  &planV2Metrics{Version: 1, Attempts: 1},
		},
	}
	if c.holdPlanV2(singleRun, planV2Error{502, "MODEL_EMPTY_OUTPUT"}) {
		t.Fatal("non-session single-shot task must not hold on MODEL_EMPTY_OUTPUT")
	}
	durableRun := &planV2Run{
		Step:    1,
		Created: now.Unix(),
		Session: &planV2Session{
			ExpiresAt: now.Add(time.Hour).Unix(),
			Replans:   0,
		},
		Pending: planV2Pending{
			ID:         "act_0123456789abcdef0123456789abcdef",
			Checkpoint: &planV2Checkpoint{Observation: strings.Repeat("a", 64), StartedAt: now.UnixMilli(), ReadyAt: now.Add(time.Minute).UnixMilli()},
		},
		Trace: planV2Trace{
			Durable: true,
			State:   stateRunning,
			Metrics: &planV2Metrics{Version: 1, Attempts: 1},
		},
	}
	if !c.holdPlanV2(durableRun, planV2Error{502, "MODEL_EMPTY_OUTPUT"}) {
		t.Fatal("durable session must hold cleanly on transient MODEL_EMPTY_OUTPUT instead of crashing")
	}
	if durableRun.Pending.Checkpoint.Cause != "MODEL_EMPTY_OUTPUT" {
		t.Fatalf("expected checkpoint cause MODEL_EMPTY_OUTPUT, got %q", durableRun.Pending.Checkpoint.Cause)
	}
}
