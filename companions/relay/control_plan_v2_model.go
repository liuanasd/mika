package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"slices"
	"strings"
	"time"
	"unicode/utf8"
)

func (c *controlPlane) planV2Advice(ctx context.Context, t planV2Trace) string {
	if !t.ReuseAllowed || t.EntryPackage == "" {
		return ""
	}
	deadline, cancel := context.WithTimeout(ctx, 180*time.Millisecond)
	defer cancel()
	hint := planV2Hint(deadline, c.store.db, t)
	if deadline.Err() != nil || !planV2Public(hint, 800) {
		return ""
	}
	return hint
}

// A temporary outage neither earns nor erases measured output pressure.
// Reprice only an earned retry against the new route's own opt-in and
// remaining context. Effort is resolved independently by the gateway.
func (s modelRequest) planV2TemporaryAlternate() modelRequest {
	next, switched := s.planV2Alternate()
	if switched && s.emptyRetry && s.outputTier > 0 {
		p := next.routes.backup
		next.MaxTokens = min(p.outputFor(next.outputTier), p.window-planV2InputTokensWithImages(next.Messages, next.visionFrameCount()))
	}
	return next
}

// hasSensitiveObservation detects S1/S2 sensitive content so we never store
// sensitive pages into the in-memory vision ring buffer.
func hasSensitiveObservation(in *planV2Input) bool {
	if in == nil {
		return true
	}
	if planV2Protected.MatchString(in.Package) {
		return true
	}
	for _, n := range in.Controls {
		if planV2LiveProtected.MatchString(n.Text + " " + n.Hint + " " + n.Resource) {
			return true
		}
	}
	return false
}

// goalExplicitlyRequestsLogin returns true only if the user's goal explicitly
// asks Mika to perform a login/sign-in flow.
func goalExplicitlyRequestsLogin(goal string) bool {
	g := strings.ToLower(strings.TrimSpace(goal))
	if g == "" {
		return false
	}
	return strings.Contains(g, "登录") || strings.Contains(g, "登陆") ||
		strings.Contains(g, "sign in") || strings.Contains(g, "log in") ||
		strings.Contains(g, "注册账号")
}

// isLoginGateScreen detects dedicated app login/sign-in/logout gate pages (e.g.
// BOSS GetStartedActivity2 one-tap/WeChat/SMS login). Even if S1 override is ON,
// an unexpected mid-task app logout on a non-login task pauses cleanly for the
// owner instead of blindly tapping random login methods.
func isLoginGateScreen(in *planV2Input) bool {
	if in == nil || planV2Dashboard(in.Package) {
		return false
	}
	if (in.SafetyOverrideS1 || in.allowSensitiveExecution()) && goalExplicitlyRequestsLogin(in.Goal) {
		return false
	}
	if len(in.Controls) == 0 || len(in.Controls) > 28 {
		return false
	}
	strongCTA := false
	signals := 0
	for _, n := range in.Controls {
		txt := strings.ToLower(strings.TrimSpace(n.Text + " " + n.Hint + " " + n.Resource))
		if txt == "" {
			continue
		}
		if strings.Contains(txt, "一键登录") || strings.Contains(txt, "微信登录") ||
			strings.Contains(txt, "手机号登录") || strings.Contains(txt, "验证码登录") ||
			strings.Contains(txt, "其他方式登录") || strings.Contains(txt, "账号登录") ||
			strings.Contains(txt, "密码登录") || strings.Contains(txt, "立即登录") ||
			strings.Contains(txt, "本机号码") || strings.Contains(txt, "rv_login_actions") ||
			strings.Contains(txt, "tv_other_login") || strings.Contains(txt, "登录/注册") ||
			strings.Contains(txt, "首次验证通过即注册") || strings.Contains(txt, "接收不到短信") ||
			strings.Contains(txt, "或通过以下方式登录") || strings.Contains(txt, "短信登录") {
			strongCTA = true
			signals++
			continue
		}
		if strings.Contains(txt, "用户协议") || strings.Contains(txt, "隐私政策") ||
			strings.Contains(txt, "login") || strings.Contains(txt, "同意并登录") ||
			strings.Contains(txt, "sign in") || strings.Contains(txt, "下一步") ||
			strings.Contains(txt, "验证码") {
			signals++
		}
	}
	return strongCTA && signals >= 2
}

func isRiskControlText(raw string) bool {
	txt := strings.ToLower(strings.TrimSpace(raw))
	if txt == "" {
		return false
	}
	// Long JD / article paragraphs (> 60 runes) or explicit negation/job-duty mentions
	// must NOT false-positive as a live platform risk-control modal.
	if len([]rune(txt)) > 60 {
		return false
	}
	for _, benign := range []string{
		"没有发现账号异常", "未发现账号异常", "无账号异常", "非账号异常", "没有账号异常",
		"岗位职责", "职位描述", "任职要求", "工作内容", "工单", "申诉工单", "负责账号异常", "处理账号异常", "排查账号异常",
	} {
		if strings.Contains(txt, benign) {
			return false
		}
	}
	if strings.Contains(txt, "账号异常") || strings.Contains(txt, "账号存在异常") ||
		strings.Contains(txt, "操作过于频繁") || strings.Contains(txt, "操作太频繁") ||
		strings.Contains(txt, "访问受限") || strings.Contains(txt, "账号已被限制") ||
		strings.Contains(txt, "账号已被冻结") || strings.Contains(txt, "拖动滑块") ||
		strings.Contains(txt, "滑块验证") ||
		strings.Contains(txt, "向右滑动完成验证") || strings.Contains(txt, "拼图验证") ||
		strings.Contains(txt, "人机验证") || strings.Contains(txt, "安全验证") ||
		strings.Contains(txt, "请完成验证") || strings.Contains(txt, "异常登录") ||
		strings.Contains(txt, "风险提示") || strings.Contains(txt, "captcha") ||
		strings.Contains(txt, "geetest") {
		return true
	}
	return false
}

// isRiskControlScreen detects anti-bot / account-abnormal / captcha / rate-limit
// screens on high-risk apps and triggers an immediate clean stop so Mika never
// blindly retries into a permanent account ban.
func isRiskControlScreen(in *planV2Input) bool {
	if in == nil || planV2Dashboard(in.Package) || len(in.Controls) == 0 {
		return false
	}
	for _, n := range in.Controls {
		if isRiskControlText(n.Text) || isRiskControlText(n.Hint) || isRiskControlText(n.Resource) {
			return true
		}
	}
	return false
}

// recentDetailScrolls counts consecutive scroll/swipe gestures since the last
// page-transition action (tap/open_app/back) so Relay can enforce reading a job
// description before allowing an outbound delivery tap on high-risk platforms.
func recentDetailScrolls(t *planV2Trace) int {
	if t == nil || len(t.Steps) == 0 {
		return 0
	}
	count := 0
	for i := len(t.Steps) - 1; i >= 0; i-- {
		act := t.Steps[i].ActionType
		if act == "swipe" || act == "scroll" {
			count++
			continue
		}
		if act == "wait" {
			continue
		}
		break
	}
	return count
}

func isDeliveryProposal(a planV2Action, frame *planV2Input) bool {
	if a.Type != "tap" || frame == nil {
		return false
	}
	matchesLabel := func(s string) bool {
		l := strings.ToLower(strings.TrimSpace(s))
		if l == "" {
			return false
		}
		return strings.Contains(l, "立即沟通") || strings.Contains(l, "继续沟通") ||
			strings.Contains(l, "投递简历") || strings.Contains(l, "发送简历") ||
			strings.Contains(l, "btn_chat") || strings.Contains(l, "apply")
	}
	if a.Ref != "" {
		if n, ok := frame.node(a.Ref); ok {
			if matchesLabel(n.Text) || matchesLabel(n.Resource) || matchesLabel(n.Hint) {
				return true
			}
		}
	}
	// Pure-vision fallback: bottom action bar tap (y >= 880) when thought_summary
	// indicates initiating chat/delivery.
	if a.Y != nil && *a.Y >= 880 && matchesLabel(a.summary) {
		return true
	}
	return false
}

func enforceJDReadBeforeDelivery(in *planV2Input, run *planV2Run, a planV2Action, cfg planV2RuntimeConfig) (planV2Action, bool) {
	if in == nil || run == nil || cfg.AntiBan == nil || !cfg.AntiBan.RequireJDScrollBeforeDelivery {
		return a, false
	}
	if !isHighRiskPackage(cfg, in.Package) || !isDeliveryProposal(a, run.Offered) {
		return a, false
	}
	if recentDetailScrolls(&run.Trace) > 0 || !slices.Contains(in.Capabilities, "swipe") {
		return a, false
	}
	sx, sy := 520, 760
	return planV2Action{
		Type:         "swipe",
		Direction:    "up",
		X:            &sx,
		Y:            &sy,
		summary:      "进入职位详情页后先自动下滑通读完整岗位 JD，确认匹配后再决定是否沟通。",
		progressNote: a.progressNote,
	}, true
}

func planV2ImageBudgets(reflTrigger reflectionTrigger, t *planV2Trace) []int {
	if reflTrigger.Triggered || (t != nil && (t.Unchanged || t.PagePeriod > 0 || t.ConsecutiveNoEffect > 0 || t.ConsecutiveReflections > 0)) {
		return []int{5, 3, 2, 1}
	}
	return []int{3, 2, 1}
}

func isSecurityOrAuthSummary(s string) bool {
	if s == "" {
		return false
	}
	l := strings.ToLower(s)
	for _, kw := range []string{
		"验证码", "滑块", "拼图", "风控", "封号", "账号异常", "冻结", "实名", "人脸",
		"登录", "登入", "密码", "支付", "转账", "扣款", "付款", "生物识别", "指纹",
		"确认", "授权", "接管", "亲自", "手动", "人工", "选择", "本人", "隐私", "个人信息",
		"captcha", "verify", "login", "password", "payment", "otp",
		"confirm", "authorize", "human", "manual", "takeover", "consent",
	} {
		if strings.Contains(l, kw) {
			return true
		}
	}
	return false
}

// recentVisualSecuritySignal checks whether recent VLM thoughts or Reflector advice
// already observed a login/captcha/risk/human-confirmation screen in pure-vision mode
// (where Controls is empty so isRiskControlScreen/isLoginGateScreen cannot inspect text).
func recentVisualSecuritySignal(t *planV2Trace) bool {
	if t == nil {
		return false
	}
	if isSecurityOrAuthSummary(t.reflectionAdvice) {
		return true
	}
	for i := len(t.Steps) - 1; i >= max(0, len(t.Steps)-2); i-- {
		if isSecurityOrAuthSummary(t.Steps[i].ThoughtSummary) {
			return true
		}
	}
	return false
}

// unattendedAutoRecover provides a bounded, action-validated breakout ladder for pure
// navigation stalls on durable/multi-step runs:
//   L1:  swipe("up") to advance past stuck cards/items
//   L2:  back to leave a dead-end detail/popup screen
//   L3a: home (when foreground is already targetPkg, so Android's same-pkg open_app guard won't skip)
//   L3b: open_app(targetPkg) to relaunch the target app cleanly from launcher
// NEVER overrides risk-control, login-gate, S1/S2/S3, or explicit human-confirmation holds.
func (c *controlPlane) unattendedAutoRecover(in *planV2Input, run *planV2Run, trigger string) (planV2Action, bool) {
	if in == nil || run == nil || planV2Dashboard(in.Package) {
		return planV2Action{}, false
	}
	if isRiskControlScreen(in) || isLoginGateScreen(in) || recentVisualSecuritySignal(&run.Trace) {
		return planV2Action{}, false
	}
	if run.Session == nil && run.Trace.StepLimit < 20 {
		return planV2Action{}, false
	}
	if run.Trace.ConsecutiveNoEffect >= 7 || run.Trace.ConsecutiveReflections >= 6 {
		return planV2Action{}, false
	}

	validate := func(act planV2Action) (planV2Action, bool) {
		if !slices.Contains(in.Capabilities, act.Type) {
			return planV2Action{}, false
		}
		if c != nil && run.Offered != nil {
			if code := c.checkPlanV2Action(in, run, act); code != "" {
				return planV2Action{}, false
			}
		}
		return act, true
	}

	var lastAction string
	if n := len(run.Trace.Steps); n > 0 {
		lastAction = run.Trace.Steps[n-1].ActionType
	}
	targetPkg, _ := effectiveTargetPackage(&run.Trace)
	if targetPkg == "" && !planV2Dashboard(in.Package) {
		targetPkg = in.Package
	}

	// L3b: Immediately after L3a home (or when foreground left targetPkg), relaunch targetPkg.
	if lastAction == "home" && targetPkg != "" && in.Package != targetPkg {
		if _, ok := in.app(targetPkg); ok {
			act := planV2Action{
				Type:         "open_app",
				Package:      targetPkg,
				summary:      "已返回桌面，自动重新拉起目标应用恢复列表推进。",
				progressNote: run.Trace.ProgressNote,
			}
			if checked, ok := validate(act); ok {
				log.Printf("plan_v2_unattended_recover task_id=%s step=%d tier=L3b_open_app pkg=%s trigger=%s", in.TaskID, in.Step, targetPkg, trigger)
				return checked, true
			}
		}
	}

	// L1: swipe("up") if the immediately preceding action was not already swipe/back/home/open_app.
	if lastAction != "swipe" && lastAction != "back" && lastAction != "home" && lastAction != "open_app" {
		sx, sy := 500, 760
		act := planV2Action{
			Type:         "swipe",
			Direction:    "up",
			X:            &sx,
			Y:            &sy,
			summary:      "当前页面暂时受阻，自动向上滑动刷新下一批内容继续无人值守推进。",
			progressNote: run.Trace.ProgressNote,
		}
		if checked, ok := validate(act); ok {
			log.Printf("plan_v2_unattended_recover task_id=%s step=%d tier=L1_swipe trigger=%s", in.TaskID, in.Step, trigger)
			return checked, true
		}
	}
	// L2: back if L1 swipe did not unblock (or swipe unavailable).
	if lastAction != "back" && lastAction != "home" && lastAction != "open_app" {
		act := planV2Action{
			Type:         "back",
			summary:      "滑动后仍无新进展，自动返回上一级页面跳过当前阻塞项。",
			progressNote: run.Trace.ProgressNote,
		}
		if checked, ok := validate(act); ok {
			log.Printf("plan_v2_unattended_recover task_id=%s step=%d tier=L2_back trigger=%s", in.TaskID, in.Step, trigger)
			return checked, true
		}
	}
	// L3a/L3b: relaunch target app if L2 back still did not unblock.
	if lastAction != "open_app" && lastAction != "home" && targetPkg != "" {
		if _, ok := in.app(targetPkg); ok {
			if in.Package == targetPkg {
				// Current foreground is ALREADY targetPkg: Android's open_app guard skips
				// same-package relaunch as NOT_ISSUED, so step L3a returns to Home first,
				// and the next step (L3b) cleanly relaunches targetPkg.
				act := planV2Action{
					Type:         "home",
					summary:      "当前应用页面持续受阻，先返回桌面再重新拉起目标应用恢复推进。",
					progressNote: run.Trace.ProgressNote,
				}
				if checked, ok := validate(act); ok {
					log.Printf("plan_v2_unattended_recover task_id=%s step=%d tier=L3a_home pkg=%s trigger=%s", in.TaskID, in.Step, targetPkg, trigger)
					return checked, true
				}
			} else {
				act := planV2Action{
					Type:         "open_app",
					Package:      targetPkg,
					summary:      "当前子页面连续受阻，自动重新拉起目标应用恢复列表推进。",
					progressNote: run.Trace.ProgressNote,
				}
				if checked, ok := validate(act); ok {
					log.Printf("plan_v2_unattended_recover task_id=%s step=%d tier=L3b_open_app pkg=%s trigger=%s", in.TaskID, in.Step, targetPkg, trigger)
					return checked, true
				}
			}
		}
	}
	return planV2Action{}, false
}

func (c *controlPlane) proposeV2(ctx context.Context, r *http.Request, id controlIdentity, in *planV2Input, run *planV2Run) (planV2Action, error) {
	var empty planV2Action
	if isRiskControlScreen(in) && slices.Contains(in.Capabilities, "fail") {
		run.Pending.CycleStop = true
		return planV2Action{
			Type:         "fail",
			Reason:       "NEED_HUMAN",
			summary:      "检测到目标应用弹出风控验证或账号异常提示，已立即自动停机防二次封号，请人工确认账号状态。",
			progressNote: run.Trace.ProgressNote,
		}, nil
	}
	if isLoginGateScreen(in) && slices.Contains(in.Capabilities, "fail") {
		run.Pending.CycleStop = true
		return planV2Action{
			Type:         "fail",
			Reason:       "NEED_HUMAN",
			summary:      "检测到目标应用已跳转至登录/验证页，已自动暂停防误点，请您手动完成登录后点击继续。",
			progressNote: run.Trace.ProgressNote,
		}, nil
	}
	if in.AntiBanCooldownMs > 0 && slices.Contains(in.Capabilities, "wait") {
		dur := min(max(in.AntiBanCooldownMs, int64(1000)), int64(600_000))
		run.Pending.WaitDurationMs = dur
		log.Printf("plan_v2_antiban_wait task_id=%s step=%d wait_ms=%d", in.TaskID, in.Step, dur)
		return planV2Action{
			Type:         "wait",
			DurationMs:   int(dur),
			summary:      fmt.Sprintf("防封保护：投递回执已确认，拟人冷却等待 %d 秒后再继续。", (dur+500)/1000),
			progressNote: run.Trace.ProgressNote,
		}, nil
	}
	// Capability 1: Server-side 3-tier fuzzy App matching (seed -> SQLite alias cache -> lightweight LLM).
	if in.Step == 1 && len(in.InstalledApps) > 0 && run.Trace.PendingAlias == nil {
		catalog := sanitizeCatalogApps(in.InstalledApps, in.allowSensitiveExecution())
		hasDirect := false
		goalNorm := normAliasToken(in.Goal)
		for _, a := range in.Apps {
			ln := normAliasToken(a.Label)
			if strings.Contains(in.Goal, a.Package) || (len([]rune(ln)) >= 2 && strings.Contains(goalNorm, ln)) {
				hasDirect = true
				break
			}
		}
		if !hasDirect && len(catalog) > 0 {
			if matched, alias, src, ok := c.resolveFuzzyApp(ctx, in.Goal, catalog, true); ok {
				run.Trace.PendingAlias = &planV2PendingAlias{Alias: alias, Package: matched.Package, Source: src}
				if _, already := in.app(matched.Package); !already {
					in.Apps = append([]planV2App{{Package: matched.Package, Label: matched.Label, Version: "1", Signer: strings.Repeat("1", 64)}}, in.Apps...)
				}
			}
		}
	}
	run.Hint = c.trainerRecall(ctx, in, run)
	c.recallDesensitizedAppTips(ctx, in, run)
	if run.Hint == "" {
		run.Hint = c.planV2Advice(ctx, run.Trace)
	}
	if run.Trace.ExternalSeedEligible {
		seed := c.planV2ExternalSeed(ctx, run.Trace)
		run.Hint, run.Pending.ExternalSeedRelease = seed.Text, seed.Release
	}
	// Capability 3: Autonomous exploration enabled by default (no trigger keywords needed)
	// with a 30-40 step budget. Read-only/general tasks enforce the write fence and pause
	// when budget is exhausted; explicit write/delivery tasks get full exploration guidance
	// without blocking authorized writes and seamlessly exit exploration after 30-40 steps.
	if in.Step == 1 && run.Trace.Explore == nil {
		hasMem := run.Hint != "" || len(run.Trace.RecalledExpIDs) > 0 || len(run.Trace.RecalledDemoIDs) > 0
		if enter, budget, reason := shouldEnterExploreMode(in.Goal, hasMem); enter {
			run.Trace.Explore = &planV2ExploreState{
				Active:       true,
				Budget:       budget,
				Used:         0,
				Reason:       reason,
				WriteAllowed: reason == "default_write_explore",
			}
		}
	}
	if run.Trace.Explore != nil && run.Trace.Explore.Active && run.Trace.Explore.Used >= run.Trace.Explore.Budget {
		if run.Trace.Explore.WriteAllowed {
			// Authorized write/long-running task finished its initial 30-40 step exploration
			// window; transition smoothly into normal execution without interrupting the run.
			run.Trace.Explore.Active = false
		} else if slices.Contains(in.Capabilities, "fail") {
			run.Pending.CycleStop = true
			return planV2Action{
				Type:    "fail",
				Reason:  "EXPLORE_BUDGET_EXHAUSTED",
				summary: fmt.Sprintf("已在陌生场景安全探索 %d 步，尚未找到目标入口，请文字提示或示范 1~2 步后点击继续。", run.Trace.Explore.Used),
			}, nil
		}
	}
	allowedAttempts := 0
	maxTotalAttempts := planV2MaxCalls + 4
	guard := &stepKnowledgeFence{db: c.store.db, current: func(bounded context.Context, tx *sql.Tx) bool {
		if allowedAttempts >= maxTotalAttempts || !c.currentPlanV2(bounded, tx, r, id, in, run) ||
			(run.Hint != "" && c.planV2LiveAdvice(bounded, tx, run) != run.Hint) {
			return false
		}
		allowedAttempts++
		return true
	}}
	routes := c.upstream.gateway.snapshot()
	var vision []planV2Capabilities
	if in.Level == "L2" {
		defer func() { in.Image = "" }()
		vision = routes.visionProfiles()
		if len(vision) == 0 {
			signalOCR(ctx)
		} else if validVisionJPEG(in.Image) && !hasSensitiveObservation(in) {
			// Store sanitized L2 frame in the in-memory-only 5-frame ring buffer (never SQLite/logs).
			c.visionCache().Put(in.TaskID, in.Step, in.Image, false)
		}
	}
	for _, h := range run.Trace.TrainerHits {
		if h.Kind == "strategies" && routes.backup.name != "" && (h.Route == "backup" || h.Route == "adaptive" && (run.Trace.Unchanged || run.Trace.PagePeriod > 0)) {
			run.ordinaryRoutes = routes
			routes = &planV2Routes{primary: routes.backup, backup: routes.primary}
		}
	}
	run.Trace.webConfig = c.upstream.web.config()
	taskBudget, phaseBudget := researchRemaining(&run.Trace)
	run.Trace.webOffered = taskBudget > 0 && phaseBudget > 0 && len(run.Trace.Web) < planV2WebLimit && run.Trace.webConfig.backend != ""
	spec := modelRequest{
		planStep:      in.Step,
		plannerPrompt: c.upstream.gateway.planningPrompt(),
		routes:        routes, Model: routes.primary.name, recoveryModel: routes.backup.name,
		knowledge: guard, planV2: true,
	}
	cutoff, ok := ctx.Deadline()
	if !ok || time.Until(cutoff) > planV2InferenceBudget {
		cutoff = time.Now().Add(planV2InferenceBudget)
	}
	webFence := &stepKnowledgeFence{db: c.store.db, current: func(q context.Context, tx *sql.Tx) bool {
		return c.currentPlanV2(q, tx, r, id, in, run)
	}}
	retryUntil := cutoff
	if c.resumePublicResearch(ctx, cutoff, webFence, in, run, spec) {
		run.Trace.webOffered = false
		_, retryUntil = researchDeadlines(time.Now(), cutoff)
	}
	if in.Step == 1 {
		c.visionCache().Delete(in.TaskID)
	}
	// Hydrate in-memory multi-turn text history onto run.Trace.Steps (never persisted to SQLite).
	if turns := c.visionCache().Turns(in.TaskID); len(turns) > 0 {
		for i := range run.Trace.Steps {
			st := &run.Trace.Steps[i]
			if mem, ok := turns[st.Number]; ok {
				if st.UserSummary == "" {
					st.UserSummary = mem.UserSummary
				}
				if st.ThoughtSummary == "" {
					st.ThoughtSummary = mem.ThoughtSummary
				}
				if st.ActionSummary == "" {
					st.ActionSummary = mem.ActionSummary
				}
			}
		}
	}
	// Reflection-on-Demand: zero extra LLM cost on normal steps; triggers ONLY
	// on 2x consecutive Unchanged/NO_EFFECT, page oscillation (A->B->A->B), or
	// repeated taps within normalized distance < 60 in the last 6 steps.
	// Never interfere with an active controlled A/B trainer strategy trial.
	strategyTrialActive := len(run.Trace.TrainerHits) == 1 && run.Trace.TrainerHits[0].Trial != nil
	var reflTrigger reflectionTrigger
	if !strategyTrialActive {
		reflTrigger = detectReflectionTrigger(&run.Trace)
	}
	if reflTrigger.Triggered && !planV2Dashboard(in.Package) {
		run.Trace.ConsecutiveReflections++
		// Run Reflector first so the model sees the live screen (including any pure-vision
		// login/captcha/confirmation prompts) before sustained-stall recovery decides.
		if advice := c.runOnDemandReflector(ctx, cutoff, spec, in, run, reflTrigger); advice != "" {
			run.Trace.reflectionAdvice = advice
		}
		// P0-3 + Capability 2: Hard stall circuit breaker with validated auto-recovery
		// strictly for sustained navigation stalls (never overriding security/human prompts).
		sustainedStall := run.Trace.ConsecutiveNoEffect >= 4 || run.Trace.ConsecutiveReflections >= 3 ||
			(run.Trace.ConsecutiveReflections >= 2 && run.Trace.ConsecutiveNoEffect >= 3)
		if sustainedStall {
			if act, ok := c.unattendedAutoRecover(in, run, "sustained_stall"); ok {
				return act, nil
			}
			if slices.Contains(in.Capabilities, "fail") {
				run.Pending.CycleStop = true
				return planV2Action{
					Type:         "fail",
					Reason:       "STALL_NEED_HUMAN",
					summary:      "连续多步页面无推进且三层自动脱困均未恢复，请给我一句文字提示，或亲自操作 1~2 步后点击继续。",
					progressNote: run.Trace.ProgressNote,
				}, nil
			}
		}
	} else if !reflTrigger.Triggered {
		run.Trace.ConsecutiveReflections = 0
	}
	if err := planV2BuildContext(&spec, in, run); err != nil {
		return empty, err
	}
	if c.upstream.inCooldown() && !c.upstream.waitPlanV2Retry(ctx, retryUntil, 0) {
		if ctx.Err() != nil {
			return empty, interruptedPlanV2(ctx)
		}
		return empty, planV2Error{429, stepFailureCode(errUpstreamRateLimit)}
	}
	// One non-recursive, pre-issue loop. Do not replay a phone action or
	// spend a second reservation. All calls share the same frozen profiles,
	// live authority check, frame, action ID, meter and wall-clock deadline.
	meter := run.Trace.Metrics
	var replyCorrection, refCorrection, refCorrected, loopRejected bool
	hadVisionModels := len(vision) > 0
	var lastVisionErr error
	imageBudgets := planV2ImageBudgets(reflTrigger, &run.Trace)
	imageBudgetIdx := 0
	for round := 0; ; round++ {
		// A web lookup needs one subsequent planning call on the same frame.
		if run.Trace.webOffered && (round+1 >= planV2MaxCalls || allowedAttempts+1 >= maxTotalAttempts) {
			run.Trace.webOffered = false
			if e := planV2BuildContext(&spec, in, run); e != nil {
				return empty, e
			}
		}
		callUntil := spec.planV2CallDeadline(cutoff, min(round, planV2MaxCalls-1))
		calls := 0
		if meter != nil {
			calls = len(meter.Calls)
		}
		usingImage := len(vision) > 0 && (round < planV2MaxCalls-1 || len(in.Controls) == 0)
		if !usingImage && run.Offered.Level == "L2" {
			// Never expose an unlabeled visual region to a text-only planner.
			// This is the same reservation and fresh frame, without any pixels.
			in.Image = ""
			text := in.ocrOnly()
			if len(text.Controls) == 0 {
				// If vision models ARE configured and merely exhausted transient upstream
				// failures on this attempt (common in Zero-A11y pure-vision mode where
				// Controls is always empty), return a retryable 503 MODEL_UPSTREAM_UNAVAILABLE
				// so holdPlanV2 triggers a clean checkpoint replan instead of failing the run!
				if hadVisionModels {
					// Preserve deterministic non-retryable errors (capability/context/budget/quota/access)
					// instead of misclassifying them as 503 transient upstream outages.
					switch {
					case errors.Is(lastVisionErr, errPlanCapability):
						return empty, planV2Error{502, "MODEL_CAPABILITY_MISMATCH"}
					case errors.Is(lastVisionErr, errPlanContext):
						return empty, planV2Error{502, "MODEL_CONTEXT_LIMIT"}
					case errors.Is(lastVisionErr, errPlanBudget):
						return empty, planV2Error{502, "MODEL_BUDGET_EXHAUSTED"}
					case errors.Is(lastVisionErr, errPlanQuota):
						return empty, planV2Error{502, "MODEL_QUOTA_EXHAUSTED"}
					case errors.Is(lastVisionErr, errPlanAccess):
						return empty, planV2Error{502, "MODEL_ACCESS_DENIED"}
					case errors.Is(lastVisionErr, errUpstreamRateLimit):
						log.Printf("plan_v2_vision_transient_retry task_id=%s step=%d status=429 code=MODEL_UPSTREAM_RATE_LIMITED", in.TaskID, in.Step)
						return empty, planV2Error{http.StatusTooManyRequests, "MODEL_UPSTREAM_RATE_LIMITED"}
					case errors.Is(lastVisionErr, errUpstreamTimeout), errors.Is(lastVisionErr, errRecoveryTime), errors.Is(lastVisionErr, context.DeadlineExceeded):
						log.Printf("plan_v2_vision_transient_retry task_id=%s step=%d status=504 code=MODEL_UPSTREAM_TIMEOUT", in.TaskID, in.Step)
						return empty, planV2Error{http.StatusGatewayTimeout, "MODEL_UPSTREAM_TIMEOUT"}
					default:
						log.Printf("plan_v2_vision_transient_retry task_id=%s step=%d status=503 code=MODEL_UPSTREAM_UNAVAILABLE", in.TaskID, in.Step)
						return empty, planV2Error{http.StatusServiceUnavailable, "MODEL_UPSTREAM_UNAVAILABLE"}
					}
				}
				// Already reserved: never send a replayable 409 or ask a
				// text-only planner to guess at an unlabeled icon.
				if !slices.Contains(in.Capabilities, "fail") {
					return empty, planV2Error{422, "CAPABILITY_NOT_OFFERED"}
				}
				return planV2Action{Type: "fail", Reason: "USER_INPUT_NEEDED"}, nil
			}
			if e := planV2BuildContext(&spec, &text, run); e != nil {
				return empty, e
			}
		}
		physical := spec
		var groundedFrame *planV2Input
		if usingImage {
			groundedFrame = run.Offered
			prof := vision[0]
			budget := imageBudgets[imageBudgetIdx]
			cached := c.visionCache().Recent(in.TaskID, visionCacheMaxPerTask, in.Step-1)
			sysMsg := spec.planV2System(planV2GrammarWithSyntax(groundedFrame, run.Trace, planV36VisionSyntax, spec.compact > 0, true))
			currentUser := spec.Messages[len(spec.Messages)-1]
			historyLimit := len(run.Trace.Steps)
			if historyLimit > 10 {
				historyLimit = 10
			}
			minOutHeadroom := min(prof.outputFor(spec.outputTier), 1024)
			if prof.window < 4096 {
				minOutHeadroom = min(minOutHeadroom, 512)
			}
			if minOutHeadroom < 256 {
				minOutHeadroom = 256
			}
			var msgs []modelMessage
			var attachments map[int]transientJPEG
			for {
				msgs, attachments = buildMultiTurnMessages(sysMsg, currentUser, run.Trace.Steps, historyLimit, in.Step, in.Image, cached, budget)
				inTok := planV2InputTokensWithImages(msgs, len(attachments))
				if prof.window-inTok >= minOutHeadroom {
					break
				}
				if historyLimit > 4 {
					historyLimit = max(4, historyLimit-2)
					continue
				}
				if budget > 1 {
					budget--
					continue
				}
				if historyLimit > 0 {
					historyLimit = max(0, historyLimit-2)
					continue
				}
				break
			}
			physical = spec.withVisionMulti(prof, attachments)
			physical.Messages = msgs
			physical.MaxTokens = min(spec.MaxTokens, prof.outputFor(physical.outputTier), prof.window-planV2InputTokensWithImages(msgs, len(attachments)))
			if physical.MaxTokens < 128 {
				physical.MaxTokens = min(prof.output, 512)
			}
		}
		if len(physical.Messages) >= 2 {
			log.Printf("plan_v2_multiturn task_id=%s step=%d model=%s messages=%d images=%d image_budget=%d input_tokens=%d max_tokens=%d",
				in.TaskID, in.Step, physical.Model, len(physical.Messages), physical.visionFrameCount(), imageBudgets[imageBudgetIdx],
				planV2InputTokensWithImages(physical.Messages, physical.visionFrameCount()), physical.MaxTokens)
		}
		response, err := c.upstream.chatPhoneStep(ctx, physical, callUntil)
		// An HTTP 200 with visible content is not evidence of a usable
		// decision. Classify only the freshly measured call, without
		// storing the provider's payload, reasoning or proposed values.
		markDecision := func(class string) {
			if meter != nil && !meter.Incomplete && len(meter.Calls) == calls+1 && meter.Calls[calls].Step == in.Step {
				meter.Calls[calls].DecisionAdmission = class
			}
		}
		physical.visionFrame = ""
		physical.visionAttachments = nil
		if meter != nil && len(meter.Calls) > calls {
			if replyCorrection {
				meter.ReplyCorrections++
			}
			if refCorrection {
				meter.RefCorrections++
			}
		}
		replyCorrection, refCorrection = false, false
		canRetry := round+1 < planV2MaxCalls && allowedAttempts < maxTotalAttempts && ctx.Err() == nil
		// Upstream multi-image cap fallback: automatically step down 5 -> 3 -> 2 -> 1
		// images while preserving the FULL multi-turn text conversation history!
		if usingImage && errors.Is(err, errVisionImageLimit) && imageBudgetIdx+1 < len(imageBudgets) &&
			allowedAttempts < maxTotalAttempts && ctx.Err() == nil && time.Until(cutoff) > minRetryWindow {
			imageBudgetIdx++
			log.Printf("plan_v2_multiturn_fallback task_id=%s step=%d next_image_budget=%d reason=upstream_image_limit",
				in.TaskID, in.Step, imageBudgets[imageBudgetIdx])
			round-- // Do not burn a planner round on pure image-window step-down.
			continue
		}
		if usingImage && err != nil {
			lastVisionErr = err
			vision = vision[1:]
		}
		// A withdrawn release cannot authorize a stale response. Rebuild
		// cold once, without replaying suggestions or prior model content.
		if run.Pending.ExternalSeedRelease != "" && (err == nil || errors.Is(err, errKnowledgeDecisionDenied)) &&
			c.planV2ExternalSeed(ctx, run.Trace).Release != run.Pending.ExternalSeedRelease {
			if !canRetry || !c.upstream.waitPlanV2Retry(ctx, cutoff, round+1) {
				if ctx.Err() != nil {
					return empty, interruptedPlanV2(ctx)
				}
				return empty, errPlanV2Stale
			}
			run.Hint, run.Pending.ExternalSeedRelease = "", ""
			if e := planV2BuildContext(&spec, in, run); e != nil {
				return empty, e
			}
			continue
		}
		if err == nil && canRetry && run.Trace.webOffered {
			if topic, requested := planV2WebRequest(response); requested {
				vision = nil
				in.Image = "" // never replay a frame after a tool call
				markDecision("web_lookup")
				run.Trace.webOffered = false
				// Separate read-only fence: do not charge help requests as model
				// calls, or hold the SQLite transaction during external I/O.
				start := len(run.Trace.Web)
				// The independent researcher may spend the middle call only.
				// Leave the final attempt to the executor on this live frame.
				allow := round+2 < planV2MaxCalls && allowedAttempts+1 < planV2MaxCalls
				deep := run.Trace.PagePeriod != 0 || run.Trace.Unchanged || complexPublicLookup.MatchString(run.Offered.Goal)
				// L2 can be served by the backup or by a visual-only route.
				// Pin review to the model that physically planned this lookup;
				// withVision's one-route projection must not erase its peer.
				planner := spec
				planner.Model, planner.researchOrigin = physical.Model, response.researchOrigin
				planner.researchCall = researchCallCost(physical, response)
				if usingImage {
					planner.researchCall.Route = "vision"
				}
				if _, ok := spec.routes.profile(physical.Model); ok {
					spec.Model = physical.Model
				}
				if c.upstream.research(ctx, cutoff, webFence, &run.Trace, in.Step, topic, planner, allow, deep) {
					round++
					if !c.upstream.researchExecutorReady(ctx, cutoff) {
						if ctx.Err() != nil {
							return empty, interruptedPlanV2(ctx)
						}
						return empty, planV2Error{429, stepFailureCode(errUpstreamRateLimit)}
					}
				}
				if c.yieldPublicResearch(ctx, in, run, start) {
					return planV2Action{Type: "observe"}, nil
				}
				if e := planV2BuildContext(&spec, in, run); e != nil {
					return empty, e
				}
				if run.Trace.reusedWeb && spec.compact == 0 {
					// No new facts to process. Keep the same route and cap;
					// the next call needs a native decision, not another search.
					spec = spec.planV2Compact(run, false, false)
				}
				continue
			}
		}
		// Autonomous cloud skills: skill_web_search(query) & skill_multi_ai_explore(problem, context).
		if err == nil && canRetry {
			if skill, ok := parsePlanV2SkillCall(response); ok {
				if skill.Kind == "skill_web_search" && !run.Trace.skillWebUsed && !run.Trace.webConfig.explicitOff &&
					run.Trace.webConfig.backend != "" && !planV2NoWeb.MatchString(in.Goal) && len(run.Trace.Web) < planV2WebLimit {
					run.Trace.skillWebUsed = true
					markDecision("skill_web_search")
					if s := redactPlanV2Summary(skill.Summary); s != "" {
						planV2Signal{"联网查证", s, "searching"}.emit(ctx)
					} else {
						planV2Signal{"联网查证", "正在联网检索：" + cleanSearchText(skill.Query), "searching"}.emit(ctx)
					}
					snippet, status := c.upstream.web.runFreeWebSearch(ctx, skill.Query)
					if snippet != "" {
						run.Trace.skillNotes = append(run.Trace.skillNotes, snippet)
						planV2Signal{"联网查证", "已获取公开检索线索，正在结合当前页面规划下一步。", "found"}.emit(ctx)
					} else {
						run.Trace.skillNotes = append(run.Trace.skillNotes, "联网检索暂未命中（"+status+"），请直接基于当前页面换路或滚动排查。")
						planV2Signal{"联网查证", "联网检索暂未命中，继续基于当前页面探索。", "unavailable"}.emit(ctx)
					}
					if e := planV2BuildContext(&spec, in, run); e != nil {
						return empty, e
					}
					continue
				}
				if skill.Kind == "skill_multi_ai_explore" && !run.Trace.skillMultiAIUsed {
					run.Trace.skillMultiAIUsed = true
					markDecision("skill_multi_ai_explore")
					advice := c.runMultiAIExplore(ctx, cutoff, spec, skill)
					if advice != "" {
						run.Trace.skillNotes = append(run.Trace.skillNotes, advice)
					} else {
						run.Trace.skillNotes = append(run.Trace.skillNotes, "云端协同暂不可用，请换用返回箭头、右上角关闭按钮、滑动或搜索放宽关键词继续探索。")
					}
					if e := planV2BuildContext(&spec, in, run); e != nil {
						return empty, e
					}
					continue
				}
			}
		}
		var a planV2Action
		if err == nil {
			a, err = decodePlanV2ReplyForFrame(response, groundedFrame)
		}
		switch {
		case errors.Is(err, errEmptyLength):
			markDecision("blank_at_length")
		case errors.Is(err, errEmptyOutput):
			markDecision("blank")
		case errors.Is(err, errNoPlanDecision):
			markDecision("missing_action")
		case errors.Is(err, errPlanReply):
			if len(response.Choices) == 1 && response.Choices[0].Finish == "length" {
				markDecision("partial_at_length")
			} else {
				markDecision("invalid_format")
			}
		case err == nil:
			markDecision("parsed")
		}
		if ctx.Err() != nil {
			return empty, interruptedPlanV2(ctx)
		}
		if usingImage && canRetry && visionRecoverable(err) && c.upstream.waitPlanV2Retry(ctx, cutoff, round+1) {
			if errors.Is(err, errEmptyOutput) || errors.Is(err, errPlanReply) {
				// Charge the same measured pressure as any other model call.
				// Only the next route's explicitly declared effort/tier applies.
				spec = spec.planV2EmptyRetry(run, response, err, round+2 >= planV2MaxCalls)
				replyCorrection = true
			}
			if len(vision) == 0 || (round+2 >= planV2MaxCalls && len(in.Controls) > 0) {
				vision = nil
				if len(in.ocrOnly().Controls) > 0 {
					signalOCR(ctx)
				}
			}
			continue
		}
		badReply := errors.Is(err, errEmptyOutput) || errors.Is(err, errPlanReply)
		temporary := retryableUpstream(err) || errors.Is(err, errPlanUnavailable) || errors.Is(err, context.DeadlineExceeded)
		if canRetry && (badReply || temporary) && c.upstream.waitPlanV2Retry(ctx, cutoff, round+1) {
			if badReply {
				// Apply the same bounded recovery to unusable visible JSON,
				// not just an empty transport body. Nothing was issued.
				last := round+2 >= planV2MaxCalls || allowedAttempts+1 >= planV2MaxCalls
				spec = spec.planV2EmptyRetry(run, response, err, last)
				replyCorrection = true
				continue
			}
			// Never switch on denial, exhausted quota, context overflow,
			// local validation or refusal. No fallback if the observation
			// won't fit; retry the same route within the same hard bound.
			spec = spec.planV2TemporaryAlternate()
			continue
		}
		if err != nil {
			if ctx.Err() != nil {
				return empty, interruptedPlanV2(ctx)
			}
			switch {
			case errors.Is(err, errKnowledgeDecisionDenied):
				return empty, errPlanV2Stale
			case errors.Is(err, context.Canceled):
				// A lost HTTP stream before issuing a proposal is not an
				// application-level stop. The current task check still wins.
				return empty, context.Canceled
			case errors.Is(err, errUpstreamRateLimit):
				return empty, planV2Error{429, stepFailureCode(err)}
			case errors.Is(err, errUpstreamTimeout), errors.Is(err, errRecoveryTime), errors.Is(err, context.DeadlineExceeded):
				return empty, planV2Error{504, "MODEL_UPSTREAM_TIMEOUT"}
			case errors.Is(err, errPlanUnavailable), errors.Is(err, errPlanTransport):
				return empty, planV2Error{503, "MODEL_UPSTREAM_UNAVAILABLE"}
			case errors.Is(err, errPlanCapability):
				return empty, planV2Error{502, "MODEL_CAPABILITY_MISMATCH"}
			case errors.Is(err, errPlanContext):
				return empty, planV2Error{502, "MODEL_CONTEXT_LIMIT"}
			case errors.Is(err, errPlanBudget):
				return empty, planV2Error{502, "MODEL_BUDGET_EXHAUSTED"}
			case errors.Is(err, errPlanQuota):
				return empty, planV2Error{502, "MODEL_QUOTA_EXHAUSTED"}
			case errors.Is(err, errPlanAccess):
				return empty, planV2Error{502, "MODEL_ACCESS_DENIED"}
			case errors.Is(err, errPlanReply):
				return empty, planV2Error{422, "INVALID_PLAN_REPLY"}
			case errors.Is(err, errGeneralAction), errors.Is(err, errPreEvidenceRefused):
				return empty, planV2Error{422, "MODEL_PROPOSAL_REJECTED"}
			default:
				return empty, planV2Error{502, stepFailureCode(err)}
			}
		}
		maxConsecutiveWaits := currentPlanV2RuntimeConfig().MaxConsecutiveWaits
		if maxConsecutiveWaits < 1 {
			maxConsecutiveWaits = 3
		}
		loadingScreen := false
		for _, n := range in.Controls {
			l := strings.ToLower(n.Role + " " + n.Text)
			if strings.Contains(l, "progressbar") || strings.Contains(l, "加载中") || strings.Contains(l, "loading") {
				loadingScreen = true
				break
			}
		}
		if loadingScreen {
			maxConsecutiveWaits++ // Allow one extra bounded wait while page actively displays a loading indicator.
		}
		if a.Type == "wait" && run.Trace.ConsecutiveWaits >= maxConsecutiveWaits {
			// Enforce bounded consecutive waits in code, respecting live loading state.
			markDecision("wait_limit_rejected")
			if canRetry && !loopRejected && c.upstream.waitPlanV2Retry(ctx, cutoff, round+1) {
				loopRejected = true
				run.Trace.reflectionAdvice = "已连续 wait 达上限，禁止继续 wait！请立即点击关闭/返回、滑动页面或换用其他入口。"
				if e := planV2BuildContext(&spec, in, run); e != nil {
					return empty, e
				}
				continue
			}
			if slices.Contains(in.Capabilities, "back") && !planV2Dashboard(in.Package) {
				return planV2Action{
					Type:         "back",
					summary:      "页面连续等待仍无变化，尝试返回上一页重新进入。",
					progressNote: run.Trace.ProgressNote,
				}, nil
			}
		}
		if a.Type == "observe" {
			// Models may not stall with passive observe; only internal yieldPublicResearch may emit it.
			markDecision("observe_rejected")
			if canRetry && !replyCorrection && c.upstream.waitPlanV2Retry(ctx, cutoff, round+1) {
				replyCorrection = true
				spec = planV2ReplyCorrection(spec, run)
				continue
			}
			return empty, planV2Error{422, "MODEL_OBSERVE_DISALLOWED"}
		}
		// Server-side hard loop rejection: when Reflection-on-Demand fired,
		// reject any attempt by the planner to emit the exact same loop tap/action again.
		if isLoop, loopReason := isRepeatedLoopAction(a, run.Offered, &run.Trace, reflTrigger); isLoop {
			markDecision("loop_action_rejected")
			log.Printf("plan_v2_loop_rejected task_id=%s step=%d action=%s reason=%s", in.TaskID, in.Step, a.Type, loopReason)
			if canRetry && !loopRejected && c.upstream.waitPlanV2Retry(ctx, cutoff, round+1) {
				loopRejected = true
				banNote := fmt.Sprintf("服务端已强制拒绝重复死循环动作（%s）。严禁再次点击同一区域或重复无效动作！请立即改用 swipe(direction=\"up\") 大幅下滑翻页、点击其他完全不同的条目，或点击返回/关闭按钮。", loopReason)
				if run.Trace.reflectionAdvice != "" {
					run.Trace.reflectionAdvice = run.Trace.reflectionAdvice + " " + banNote
				} else {
					run.Trace.reflectionAdvice = banNote
				}
				if e := planV2BuildContext(&spec, in, run); e != nil {
					return empty, e
				}
				continue
			}
			// Safe server-side breakout fallback: if swipe is offered and planner still refuses
			// to stop tapping the exact dead coordinate, force an upward swipe to break the loop.
			if slices.Contains(in.Capabilities, "swipe") && !planV2Dashboard(in.Package) {
				return planV2Action{
					Type:         "swipe",
					Direction:    "up",
					summary:      "检测到重复点击同一位置，自动改为向上滑动翻页寻找新内容。",
					progressNote: run.Trace.ProgressNote,
				}, nil
			}
		}
		if !slices.Contains(in.Capabilities, a.Type) {
			markDecision("capability_rejected")
			return empty, planV2Error{422, "CAPABILITY_NOT_OFFERED"}
		}
		// Unattended guard against pure navigation dead-ends ONLY:
		// NEVER override explicit USER_INPUT_NEEDED, NEED_HUMAN, EVIDENCE_MISSING,
		// GOAL_AMBIGUOUS, or security/confirmation prompts; only recover NO_SAFE_PATH
		// when no security/confirmation cue is present and navigation actually stalled.
		if a.Type == "fail" && a.Reason == "NO_SAFE_PATH" && !isSecurityOrAuthSummary(a.summary) &&
			run.Trace.ConsecutiveNoEffect >= 1 {
			if act, ok := c.unattendedAutoRecover(in, run, "premature_fail_NO_SAFE_PATH"); ok {
				markDecision("unattended_recover")
				return act, nil
			}
		}
		if a.intentBrief != nil {
			applyIntentBriefToExplore(in, &run.Trace, a.intentBrief)
		}
		if blocked, msg := exploreFenceBlocks(in, &run.Trace, a); blocked && slices.Contains(in.Capabilities, "fail") {
			run.Pending.CycleStop = true
			return planV2Action{
				Type:         "fail",
				Reason:       "EXPLORE_WRITE_GUARD",
				summary:      msg,
				progressNote: run.Trace.ProgressNote,
			}, nil
		}
		code := c.checkPlanV2Action(in, run, a)
		badRef := code == "UNKNOWN_TARGET_REF" || code == "NOT_CLICKABLE" || code == "INVALID_SCROLL" || code == "APP_PROPOSAL_OUT_OF_SCOPE"
		if badRef {
			markDecision("invalid_target")
		} else if code != "" {
			markDecision("action_rejected")
		}
		if badRef && canRetry && !refCorrected {
			if retry, ok := planV2RefCorrection(spec, run); ok && c.upstream.waitPlanV2Retry(ctx, cutoff, round+1) {
				refCorrection, refCorrected = true, true
				spec = retry
				continue
			}
		}
		if ctx.Err() != nil {
			return empty, interruptedPlanV2(ctx)
		}
		run.Pending.Action = a.Type
		if n, ok := run.Offered.node(a.Ref); ok {
			run.Pending.Resource = planV2Resource(in.Package, n.Resource)
			run.Pending.Role = n.Role
			if strings.HasPrefix(n.Resource, "android:id/") {
				run.Pending.AuditResource = planV2Resource("android", n.Resource)
			}
		}
		if code != "" {
			if code == "APP_PROPOSAL_OUT_OF_SCOPE" {
				if act, ok := c.unattendedAutoRecover(in, run, "app_out_of_scope"); ok {
					markDecision("unattended_recover")
					run.Pending.Action = act.Type
					run.Pending.Resource = ""
					run.Pending.Role = ""
					return act, nil
				}
			}
			return empty, planV2Error{422, code}
		}
		if rewritten, enforced := enforceJDReadBeforeDelivery(in, run, a, currentPlanV2RuntimeConfig()); enforced {
			log.Printf("plan_v2_jd_scroll_enforced task_id=%s step=%d pkg=%s original_ref=%s", in.TaskID, in.Step, in.Package, a.Ref)
			a = rewritten
			run.Pending.Action = a.Type
			run.Pending.Resource = ""
			run.Pending.Role = ""
		}
		markDecision("validated_proposal")
		run.noteTrainerRoute(physical, round, usingImage)
		c.noteStrategyTrial(in, run, physical, response, a, round, usingImage)
		var admission string
		a.summary, admission = classifyPlanV2Summary(a.summary, a.Text, spec.Messages)
		for _, option := range a.alternates {
			if a.summary != "" {
				break
			}
			if option == "" {
				continue
			}
			value, category := classifyPlanV2Summary(option, a.Text, spec.Messages)
			// Preserve the first nonempty rejection unless one passes.
			if value != "" || admission == "missing" {
				a.summary, admission = value, category
			}
		}
		a.alternates = [2]string{}
		if m := run.Trace.Metrics; m != nil {
			// A capped meter must never attribute this decision to an old call.
			if n := len(m.Calls); n > calls && m.Calls[n-1].Step == in.Step && !m.Incomplete {
				m.Calls[n-1].SummaryAdmission = admission
			}
			switch {
			case admission == "missing":
				m.PublicSummaryMissing++
			case a.summary == "":
				m.PublicSummaryFiltered++
			default:
				m.PublicSummaryAccepted++
			}
		}
		return a, nil
	}
}

// Preserve the checkpoint cause and the public model timeout code; a
// disconnect is not a STOP or a storage failure.
func interruptedPlanV2(ctx context.Context) error {
	if errors.Is(ctx.Err(), context.DeadlineExceeded) {
		return planV2Error{504, "MODEL_UPSTREAM_TIMEOUT"}
	}
	return context.Canceled
}

func decodePlanV2Reply(response modelResponse) (planV2Action, error) {
	return decodePlanV2ReplyForFrame(response, nil)
}

func decodePlanV2ReplyForFrame(response modelResponse, frame *planV2Input) (planV2Action, error) {
	if len(response.Choices) == 0 {
		return planV2Action{}, errEmptyOutput
	}
	choice := response.Choices[0]
	var raw string
	if len(response.Choices) != 1 || (choice.Finish != "" && choice.Finish != "stop") ||
		len(choice.Message.ToolCalls) != 0 || json.Unmarshal(choice.Message.Content, &raw) != nil {
		return planV2Action{}, errPlanReply
	}
	action, err := parsePlanV2ActionForFrame(raw, frame)
	if err != nil {
		if emptyDecisionObject(raw) {
			return planV2Action{}, errNoPlanDecision
		}
		return planV2Action{}, errPlanReply
	}
	return action, nil
}

// Correct the envelope, not the decision. Never include malformed output
// in another request. The alternate must fit the original observation.
func planV2ReplyCorrection(spec modelRequest, run *planV2Run) modelRequest {
	const fix = "\nCorrection: no action ran. Return exactly one nonempty JSON action object in plain text content matching the schema above, without tool_calls/function_call, markdown, commentary or extra fields."
	retry := spec
	retry.Messages = slices.Clone(spec.Messages)
	retry.Messages[0] = spec.planV2System(spec.planV2RetryGrammar(run) + fix)
	p, _ := retry.routes.profile(retry.Model)
	retry.MaxTokens = retry.planV2OutputLimit(p)
	if retry.MaxTokens < 128 {
		return spec
	}
	return retry
}

// Correct the ref protocol only. No model output or untrusted UI data is
// echoed into the system role, logged or stored in the task ledger.
func planV2RefCorrection(spec modelRequest, run *planV2Run) (modelRequest, bool) {
	if len(spec.Messages) < 2 || run.Offered == nil || len(run.Offered.Controls) == 0 {
		return spec, false
	}
	const fix = "\nCorrection: no action ran. The prior target was unavailable for the proposed action. Re-evaluate this screen. For a targeted move, choose an entry listed under that exact action in valid_target_refs and copy it verbatim. If no such control advances the goal, choose another offered action instead of retrying the invalid click or scroll."
	spec.Messages = slices.Clone(spec.Messages)
	spec.Messages[0] = spec.planV2System(spec.planV2RetryGrammar(run) + fix)
	p, _ := spec.routes.profile(spec.Model)
	spec.MaxTokens = spec.planV2OutputLimit(p)
	return spec, spec.MaxTokens >= 128
}

// A strict one-action grammar is used in place of parsing model prose into
// executable operations. Repeated/unknown fields and extra JSON are errors.
func parsePlanV2Action(raw string) (planV2Action, error) {
	return parsePlanV2ActionForFrame(raw, nil)
}

func parsePlanV2ActionForFrame(raw string, frame *planV2Input) (planV2Action, error) {
	var a planV2Action
	raw = strings.TrimSpace(raw)
	if strings.HasPrefix(raw, "```json\n") && strings.HasSuffix(raw, "```") {
		raw = strings.TrimSpace(strings.TrimSuffix(strings.TrimPrefix(raw, "```json\n"), "```"))
	}
	if !objectJSON([]byte(raw), 4096) {
		return a, errGeneralAction
	}
	dec := json.NewDecoder(strings.NewReader(raw))
	dec.UseNumber()
	x, y := -1, -1
	x2, y2 := -1, -1
	durationMs := 0
	var strokes []planV2TouchStroke
	var region *VisionRegionV1
	err := readRunObject(dec, func(k string) error {
		if k == "vision_region" {
			if !frame.visionRegionEnabled() {
				return errGeneralAction
			}
			var err error
			region, err = readVisionRegionV1(dec)
			return err
		}
		if k == "strokes" {
			if err := dec.Decode(&strokes); err != nil || len(strokes) == 0 || len(strokes) > 5 {
				return errGeneralAction
			}
			for _, st := range strokes {
				if len(st.Points) == 0 || len(st.Points) > 16 || st.StartMs < 0 || st.StartMs > 3000 || st.DurationMs < 50 || st.DurationMs > 4000 {
					return errGeneralAction
				}
				for _, pt := range st.Points {
					if pt.X < 0 || pt.X > 1000 || pt.Y < 0 || pt.Y > 1000 {
						return errGeneralAction
					}
				}
			}
			return nil
		}
		if k == "progress_note" {
			// Optional Notetaker structured progress summary; redact secrets and cap length.
			var note string
			var item json.RawMessage
			if err := dec.Decode(&item); err != nil {
				return err
			}
			if json.Unmarshal(item, &note) == nil {
				clean := redactPlanV2Summary(note)
				if utf8.RuneCountInString(clean) > 320 {
					clean = string([]rune(clean)[:319]) + "…"
				}
				a.progressNote = clean
			}
			return nil
		}
		if k == "intent_brief" {
			// Optional AI-first structured intent understanding; bad optional data must not reject a valid action.
			var item json.RawMessage
			if err := dec.Decode(&item); err != nil {
				return err
			}
			var rawBrief struct {
				Mode         string `json:"mode"`
				Target       string `json:"target"`
				Prohibitions string `json:"prohibitions"`
				DoneWhen     string `json:"done_when"`
			}
			if json.Unmarshal(item, &rawBrief) == nil {
				a.intentBrief = sanitizePlanV2IntentBrief(rawBrief.Mode, rawBrief.Target, rawBrief.Prohibitions, rawBrief.DoneWhen)
			}
			return nil
		}
		if k == "thought_summary" {
			// Bad optional presentation data must not turn a good Android
			// action into a retry. Other keys still obey the strict grammar.
			var item json.RawMessage
			if err := dec.Decode(&item); err != nil {
				return err
			}
			if json.Unmarshal(item, &a.summary) != nil {
				// Keep at most three alternatives in the same reply.
				var options [3]string
				if json.Unmarshal(item, &options) == nil {
					a.summary = options[0]
					copy(a.alternates[:], options[1:])
				}
			}
			return nil
		}
		val, err := dec.Token()
		if k == "x" || k == "y" || k == "x1" || k == "y1" || k == "x2" || k == "y2" || k == "duration_ms" {
			n, ok := val.(json.Number)
			if err != nil || !ok {
				return errGeneralAction
			}
			i, e := n.Int64()
			if e != nil {
				return errGeneralAction
			}
			if k == "duration_ms" {
				if i < 50 || i > 4000 {
					return errGeneralAction
				}
				durationMs = int(i)
				return nil
			}
			if i < 0 || i > 1000 {
				return errGeneralAction
			}
			switch k {
			case "x", "x1":
				x = int(i)
			case "y", "y1":
				y = int(i)
			case "x2":
				x2 = int(i)
			case "y2":
				y2 = int(i)
			}
			return nil
		}
		s, ok := val.(string)
		if err != nil || !ok || s == "" {
			return errGeneralAction
		}
		switch k {
		case "action_type":
			a.Type = s
		case "target_ref":
			a.Ref = s
		case "text":
			a.Text = s
		case "direction":
			a.Direction = s
		case "package_name":
			a.Package = s
		case "reason":
			a.Reason = s
		default:
			return errGeneralAction
		}
		return nil
	})
	if err != nil {
		return a, err
	}
	if _, err = dec.Token(); err != io.EOF {
		return a, errGeneralAction
	}
	hasPoint := x != -1 || y != -1
	hasPoint2 := x2 != -1 || y2 != -1
	if (x != -1) != (y != -1) || (x2 != -1) != (y2 != -1) {
		return a, errGeneralAction
	}
	if hasPoint {
		px, py := x, y
		a.X, a.Y = &px, &py
	}
	if hasPoint2 {
		px2, py2 := x2, y2
		a.X2, a.Y2 = &px2, &py2
	}
	if durationMs > 0 {
		a.DurationMs = durationMs
	}
	if len(strokes) > 0 {
		a.Strokes = strokes
	}
	fullGestures := frame != nil && (slices.Contains(frame.Capabilities, "drag") || slices.Contains(frame.Capabilities, "multi_touch"))
	if frame != nil && frame.Level == "L2" && (a.Type == "tap" || a.Type == "long_press" || a.Type == "swipe") {
		if planV2Dashboard(frame.Package) {
			return a, errGeneralAction
		}
		if region != nil {
			if hasPoint || a.Ref != "" || a.Type == "swipe" {
				return a, errGeneralAction
			}
			if ref := frame.groundVisibleRegion(*region); ref != "" {
				a.Ref = ref
				a.VisionRegion = region
				a.grounded = true
			} else if fullGestures {
				// Universal pure-vision tap/long_press: convert any unboxed vision_region directly
				// to its normalized [0..1000] center coordinates instead of rejecting it!
				cx := (region.XMin + region.XMax) / 2
				cy := (region.YMin + region.YMax) / 2
				a.X, a.Y = &cx, &cy
				a.VisionRegion = nil
			} else {
				return a, errGeneralAction
			}
		} else if a.Ref != "" {
			// Hybrid L2 (VC95+): allow direct target_ref on native/OCR controls alongside coordinates.
			if !fullGestures {
				return a, errGeneralAction
			}
		} else if hasPoint {
			if !fullGestures {
				if ref := frame.groundVisiblePoint(x, y); ref != "" {
					a.Ref = ref
					a.grounded = true
					a.X, a.Y = nil, nil
				} else {
					return a, errGeneralAction
				}
			}
			// Full-gesture clients (VC95+) dispatch exact normalized [0..1000] (x, y) coordinates directly!
		} else if a.Type == "swipe" && fullGestures && a.Direction != "" {
			// Allow targetless swipe(direction="up"/"down"/"left"/"right") directly!
		} else {
			return a, errGeneralAction
		}
	} else if region != nil || (hasPoint && a.Type == "tap" && !fullGestures) || (hasPoint && a.Type == "long_press" && durationMs == 0 && !fullGestures) || (hasPoint && a.Type == "swipe" && !fullGestures) {
		return a, errGeneralAction
	}
	if !slices.Contains(planV2ActionTypes, a.Type) {
		return a, errGeneralAction
	}
	switch a.Type {
	case "open_app":
		if a.Package == "" || a.Ref != "" || a.Text != "" || a.Direction != "" || hasPoint || hasPoint2 || len(a.Strokes) > 0 {
			return a, errGeneralAction
		}
	case "tap":
		if (a.Ref == "" && a.X == nil) || (a.Ref != "" && a.X != nil) || a.Package != "" || a.Text != "" || a.Direction != "" || hasPoint2 || len(a.Strokes) > 0 {
			return a, errGeneralAction
		}
	case "double_tap":
		if (a.Ref == "" && a.X == nil) || (a.Ref != "" && a.X != nil) || a.Package != "" || a.Text != "" || a.Direction != "" || hasPoint2 || len(a.Strokes) > 0 {
			return a, errGeneralAction
		}
	case "long_press":
		if (a.Ref == "" && a.X == nil) || (a.Ref != "" && a.X != nil) || a.Package != "" || a.Text != "" || a.Direction != "" || hasPoint2 || len(a.Strokes) > 0 {
			return a, errGeneralAction
		}
	case "drag":
		if a.X == nil || a.X2 == nil || a.Ref != "" || a.Package != "" || a.Text != "" || a.Direction != "" || len(a.Strokes) > 0 {
			return a, errGeneralAction
		}
	case "multi_touch":
		if len(a.Strokes) == 0 || a.Ref != "" || a.Package != "" || a.Text != "" || a.Direction != "" || a.X != nil || a.X2 != nil {
			return a, errGeneralAction
		}
	case "input_text":
		if ((a.Ref == "" && (!fullGestures || a.X == nil)) || a.Text == "" || a.Package != "" || a.Direction != "" || hasPoint2 || len(a.Strokes) > 0) {
			return a, errGeneralAction
		}
	case "finish":
		if (a.Ref == "" && (!fullGestures || frame == nil || frame.Level != "L2")) || a.Text == "" || a.Package != "" || a.Direction != "" || a.X != nil || a.X2 != nil || len(a.Strokes) > 0 {
			return a, errGeneralAction
		}
	case "scroll", "swipe":
		if a.Direction == "" || a.Package != "" || a.Text != "" || hasPoint2 || len(a.Strokes) > 0 {
			return a, errGeneralAction
		}
		if !fullGestures && (a.Ref == "" || a.X != nil) {
			return a, errGeneralAction
		}
	case "back", "home", "wait", "observe":
		if a.Ref != "" || a.Package != "" || a.Text != "" || a.Direction != "" || a.Reason != "" || a.X != nil || a.X2 != nil || len(a.Strokes) > 0 {
			return a, errGeneralAction
		}
	case "fail":
		if a.Ref != "" || a.Package != "" || a.Text != "" || a.Direction != "" || a.X != nil || a.X2 != nil || len(a.Strokes) > 0 {
			return a, errGeneralAction
		}
		if a.Reason == "" {
			a.Reason = "NO_SAFE_PATH"
		}
		if !slices.Contains([]string{"MISSING_CAPABILITY", "NO_SAFE_PATH", "EVIDENCE_MISSING", "USER_INPUT_NEEDED", "GOAL_AMBIGUOUS"}, a.Reason) {
			return a, errGeneralAction
		}
	default:
		return a, errGeneralAction
	}
	return a, nil
}

func (n planV2Node) canProve() bool {
	return n.Role != "VisualRegion" && !n.Editable && (strings.TrimSpace(n.Text) != "" || n.Checked != nil)
}

func (c *controlPlane) checkPlanV2Action(in *planV2Input, run *planV2Run, a planV2Action) string {
	if r := a.VisionRegion; r != nil {
		if !a.grounded || (a.Type != "tap" && a.Type != "long_press") || !in.visionRegionEnabled() || !run.Offered.visionRegionEnabled() {
			return "CAPABILITY_NOT_OFFERED"
		}
		if a.Ref == "" || run.Offered.groundVisibleRegion(*r) != a.Ref || in.groundVisibleRegion(*r) != a.Ref {
			return "UNKNOWN_TARGET_REF"
		}
	}
	if planV2Dashboard(in.Package) && !slices.Contains([]string{"open_app", "wait", "observe", "fail"}, a.Type) {
		return "DASHBOARD_OBJECT_DENIED"
	}
	switch a.Type {
	case "open_app":
		app, ok := run.Offered.app(a.Package)
		if !ok {
			for _, cat := range sanitizeCatalogApps(in.InstalledApps, in.allowSensitiveExecution()) {
				if cat.Package == a.Package {
					app, ok = planV2App{Package: cat.Package, Label: cat.Label}, true
					break
				}
			}
		}
		if !ok || a.Package == in.Package || (!in.allowSensitiveExecution() && planV2Protected.MatchString(app.Label)) {
			return "APP_PROPOSAL_OUT_OF_SCOPE"
		}
		return ""
	case "back", "home", "observe", "wait", "fail":
		return ""
	case "drag":
		if a.X == nil || a.Y == nil || a.X2 == nil || a.Y2 == nil || !slices.Contains(in.Capabilities, "drag") {
			return "CAPABILITY_NOT_OFFERED"
		}
		return ""
	case "multi_touch":
		if len(a.Strokes) == 0 || !slices.Contains(in.Capabilities, "multi_touch") {
			return "CAPABILITY_NOT_OFFERED"
		}
		return ""
	}
	fullGestures := slices.Contains(in.Capabilities, "drag") || slices.Contains(in.Capabilities, "multi_touch")
	// Pure-vision / targetless coordinate gestures without target_ref.
	// P0-1 fix: ALWAYS reverse-lookup enclosing control box at (x, y) to enforce S1/S2
	// protection when those switches are OFF (never bypass via target_ref=="").
	if a.Ref == "" {
		if a.X != nil && a.Y != nil && !in.allowSensitiveExecution() {
			if hit, ok := in.nodeAtPoint(*a.X, *a.Y); ok {
				if planV2Protected.MatchString(hit.Text + " " + hit.Hint + " " + hit.Resource) {
					return "PROTECTED_TARGET"
				}
			}
		}
		switch a.Type {
		case "tap", "double_tap", "long_press":
			if a.X != nil && a.Y != nil && slices.Contains(in.Capabilities, a.Type) {
				return ""
			}
		case "swipe":
			if fullGestures && slices.Contains(in.Capabilities, "swipe") && slices.Contains([]string{"up", "down", "left", "right"}, a.Direction) {
				return ""
			}
		case "scroll":
			if fullGestures && slices.Contains(in.Capabilities, "scroll") && (a.Direction == "up" || a.Direction == "down") {
				return ""
			}
		case "input_text":
			if fullGestures && a.X != nil && a.Y != nil && slices.Contains(in.Capabilities, "input_text") &&
				strings.TrimSpace(a.Text) != "" && boundedText(a.Text, 160) &&
				(in.allowSensitiveExecution() || (planV2Public(a.Text, 160) && !planV2Protected.MatchString(a.Text))) {
				return ""
			}
		case "finish":
			if fullGestures && in.Level == "L2" && strings.TrimSpace(a.Text) != "" && boundedText(a.Text, 320) &&
				(in.allowSensitiveExecution() || planV2Public(a.Text, 320)) && len(run.Trace.Steps) > 0 {
				return ""
			}
		}
	}
	n, ok := run.Offered.node(a.Ref)
	if !ok {
		return "UNKNOWN_TARGET_REF"
	}
	if n.Role == "VisualRegion" && !a.grounded {
		return "UNKNOWN_TARGET_REF"
	}
	if a.grounded {
		b := n.Bounds
		if !visualGesture(a.Type) || in.Level != "L2" || len(b) != 4 ||
			in.groundVisiblePoint((b[0]+b[2])/2, (b[1]+b[3])/2) != a.Ref {
			return "UNKNOWN_TARGET_REF"
		}
	}
	if !in.allowSensitiveExecution() && planV2Protected.MatchString(n.Text+" "+n.Resource) {
		return "PROTECTED_TARGET"
	}
	switch a.Type {
	case "long_press":
		if !slices.Contains(in.Capabilities, "long_press") {
			return "CAPABILITY_NOT_OFFERED"
		}
		if n.Surface == "disabled" {
			return "NOT_CLICKABLE"
		}
	case "double_tap":
		if !slices.Contains(in.Capabilities, "double_tap") {
			return "CAPABILITY_NOT_OFFERED"
		}
		if n.Surface == "disabled" {
			return "NOT_CLICKABLE"
		}
	case "swipe":
		if !slices.Contains(in.Capabilities, a.Type) {
			return "CAPABILITY_NOT_OFFERED"
		}
		if !fullGestures && (!in.visual() || (n.Role != "OcrText" && n.Role != "VisualRegion") || len(n.Bounds) != 4 || !n.Scrollable) {
			return "CAPABILITY_NOT_OFFERED"
		}
		if !slices.Contains([]string{"up", "down", "left", "right"}, a.Direction) {
			return "INVALID_SCROLL"
		}
	case "tap":
		// Do not hard-reject visible clickable=false controls as NOT_CLICKABLE;
		// Android falls back to clickable ancestor or normalized visual coordinate injection.
		if n.Surface == "disabled" {
			return "NOT_CLICKABLE"
		}
	case "scroll":
		if (!fullGestures && !n.Scrollable) || (a.Direction != "up" && a.Direction != "down") {
			return "INVALID_SCROLL"
		}
	case "input_text":
		if (!fullGestures && !n.Editable) || strings.TrimSpace(a.Text) == "" || !boundedText(a.Text, 160) ||
			(!in.allowSensitiveExecution() && (!planV2Public(a.Text, 160) || planV2Protected.MatchString(a.Text))) {
			return "INVALID_FIELD_VALUE"
		}
	case "finish":
		if !n.canProve() || strings.TrimSpace(a.Text) == "" || !boundedText(a.Text, 320) ||
			(!in.allowSensitiveExecution() && !planV2Public(a.Text, 320)) || len(run.Trace.Steps) == 0 {
			return "RESULT_REQUIRES_VISIBLE_PROOF"
		}
		proof := c.planV2Proof(in, n)
		count := 0
		for _, other := range in.Controls {
			if other.canProve() && c.planV2Proof(in, other) == proof {
				count++
			}
		}
		if count != 1 {
			return "AMBIGUOUS_RESULT"
		}
	default:
		return "UNSUPPORTED_PLAN_ACTION"
	}
	return ""
}
