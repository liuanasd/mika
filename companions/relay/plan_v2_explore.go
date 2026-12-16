package main

import (
	"regexp"
	"strings"
)

const (
	exploreMinBudget = 30
	exploreMaxBudget = 40
)

// planV2ExploreState tracks autonomous exploration mode (enabled by default without
// requiring explicit trigger keywords from the user). Budget is always in [30, 40].
// When WriteAllowed is false (read-only/general discovery), mutating/outbound actions
// are fenced and exhausting the budget pauses cleanly for human guidance.
// When WriteAllowed is true (user explicitly requested delivery/messaging/write),
// exploration guidance stays active for 30-40 steps without blocking authorized writes
// and transitions smoothly into normal execution after the exploration phase.
type planV2ExploreState struct {
	Active       bool   `json:"active,omitempty"`
	Budget       int    `json:"budget,omitempty"`
	Used         int    `json:"used,omitempty"`
	Reason       string `json:"reason,omitempty"`
	WriteAllowed bool   `json:"write_allowed,omitempty"`
}

var (
	exploreGoalCue = regexp.MustCompile(`(?i)探索|摸索|找一下|找找|看看在哪|哪里设置|怎么进入|帮我找|先看看|只看|只查|readonly|read-only|explore`)
	// Explicit prohibition or read-only inspection queries that MUST win over any write keyword.
	// Deduplication qualifiers ("不能重复投递" / "不要重复沟通" / "避免重复发送") are stripped first
	// so affirmative delivery tasks with dedup constraints are NEVER misclassified as read-only!
	exploreDedupQualifier    = regexp.MustCompile(`(?i)(?:不能|不要|不可|别|严禁|禁止|避免|切勿|不)\s*重复.{0,4}(?:投递|投简历|投|立即沟通|沟通|打招呼|发消息|发送|申请)`)
	exploreProhibitOrReadCue = regexp.MustCompile(`(?i)(?:严禁|禁止|不要|别|切勿|不能|不可).{0,4}(?:投递|投简历|投|立即沟通|沟通|打招呼|发消息|发送|申请|提交|下单|回复)|只看|只浏览|只查|仅查看|查询申请记录|查看申请记录|查看投递记录|查询投递记录|查看消息|查看聊天|do\s+not\s+(?:apply|click\s+chat|send)|don't\s+(?:apply|send)|read[- ]?only`)
	// High-risk mutating/destructive/outbound/authorization cues blocked during blind exploration.
	exploreWriteCue = regexp.MustCompile(`(?i)支付|付款|转账|下单|结算|购买|充值|提现|删除|清空|卸载|注销|重置|格式化|恢复出厂|提交|发送|发出|发布|发表|投递|投简历|打招呼|立即沟通|授权|同意并继续|允许访问|确认订单|pay|payment|checkout|transfer|delete|remove|uninstall|reset|wipe|submit|send|publish|apply|authorize|grant`)
	exploreSearchCue = regexp.MustCompile(`(?i)search|query|filter|搜索|查找|筛选`)
)

// clampExploreBudget enforces autonomous exploration budget within [30, 40] steps.
func clampExploreBudget(aiEstimate int) int {
	if aiEstimate < exploreMinBudget {
		return exploreMinBudget
	}
	if aiEstimate > exploreMaxBudget {
		return exploreMaxBudget
	}
	return aiEstimate
}

// shouldEnterExploreMode enables autonomous exploration BY DEFAULT without requiring
// the user to enter trigger keywords ("探索/找一下"). Budget is always in [30, 40].
//   - Explicit exploratory or read-only/prohibition goals enter read-only exploration
//     (WriteAllowed=false, enforcing exploreFenceBlocks).
//   - All other ordinary goals enter default exploration (WriteAllowed=true) so the
//     model gets autonomous exploration guidance without falsely blocking normal inputs/writes.
func shouldEnterExploreMode(goal string, hasMemory bool) (bool, int, string) {
	est := 35
	if !hasMemory || len([]rune(strings.TrimSpace(goal))) > 24 {
		est = 40
	}
	if exploreGoalCue.MatchString(goal) {
		return true, clampExploreBudget(est), "exploratory_goal"
	}
	if isReadOnlyGoal(goal) {
		return true, clampExploreBudget(est), "readonly_explore"
	}
	return true, clampExploreBudget(est), "default_write_explore"
}

func isExplicitProhibitionGoal(goal string) bool {
	g := strings.ToLower(exploreDedupQualifier.ReplaceAllString(goal, " "))
	return exploreProhibitOrReadCue.MatchString(g)
}

func capIntentBriefField(raw string, maxRunes int) string {
	clean := strings.TrimSpace(redactPlanV2Summary(raw))
	if clean == "" {
		return ""
	}
	runes := []rune(clean)
	if len(runes) > maxRunes {
		return string(runes[:maxRunes-1]) + "…"
	}
	return clean
}

func sanitizePlanV2IntentBrief(mode, target, prohibitions, doneWhen string) *planV2IntentBrief {
	m := strings.ToLower(strings.TrimSpace(mode))
	if m != "readonly" && m != "execute" {
		m = ""
	}
	b := &planV2IntentBrief{
		Mode:         m,
		Target:       capIntentBriefField(target, 140),
		Prohibitions: capIntentBriefField(prohibitions, 140),
		DoneWhen:     capIntentBriefField(doneWhen, 140),
	}
	if b.Mode == "" && b.Target == "" && b.Prohibitions == "" && b.DoneWhen == "" {
		return nil
	}
	return b
}

// applyIntentBriefToExplore aligns the exploration write fence with the AI's structured
// understanding of the user's intent, while NEVER allowing an LLM hallucination to weaken
// an explicit user prohibition (e.g. "严禁投递" / "do not apply").
func applyIntentBriefToExplore(in *planV2Input, t *planV2Trace, brief *planV2IntentBrief) {
	if t == nil || t.Explore == nil || !t.Explore.Active || brief == nil {
		return
	}
	effectiveGoal := ""
	if in != nil {
		effectiveGoal = strings.TrimSpace(in.Goal + " " + in.RevisionNote)
	}
	switch brief.Mode {
	case "readonly":
		t.Explore.WriteAllowed = false
	case "execute":
		if !isExplicitProhibitionGoal(effectiveGoal) {
			t.Explore.WriteAllowed = true
		}
	}
}

func isReadOnlyGoal(goal string) bool {
	g := strings.ToLower(exploreDedupQualifier.ReplaceAllString(goal, " "))
	// 1. Explicit prohibition or read-only inspection queries ALWAYS take precedence
	//    (e.g. "浏览岗位，严禁投递", "查看消息，不要发送", "查询申请记录").
	if exploreProhibitOrReadCue.MatchString(g) {
		return true
	}
	// 2. Affirmative outbound/delivery/write authorization is NOT read-only exploration
	//    even when paired with "浏览" (e.g. "筛选并浏览岗位详情再点击立即沟通").
	if strings.Contains(g, "投递") || strings.Contains(g, "立即沟通") ||
		strings.Contains(g, "打招呼") || strings.Contains(g, "发送") ||
		strings.Contains(g, "申请") || strings.Contains(g, "提交") ||
		strings.Contains(g, "下单") || strings.Contains(g, "回复") ||
		strings.Contains(g, "apply") {
		return false
	}
	// 3. General read-only discovery cues.
	return strings.Contains(g, "查看") || strings.Contains(g, "查询") ||
		strings.Contains(g, "检查") || strings.Contains(g, "浏览")
}

// exploreFenceBlocks checks whether a proposed action violates the read-only safety
// fence during unfamiliar-scene exploration. Covers BOTH target_ref and pure-vision (x,y).
func exploreFenceBlocks(in *planV2Input, t *planV2Trace, a planV2Action) (bool, string) {
	if t == nil || t.Explore == nil || !t.Explore.Active || t.Explore.WriteAllowed {
		return false, ""
	}
	// If owner explicitly enabled ALL S1+S2+S3 overrides, respect owner's full-permission grant.
	if in != nil && in.allowSensitiveExecution() {
		return false, ""
	}
	switch a.Type {
	case "open_app", "scroll", "swipe", "back", "home", "wait", "observe", "finish", "fail":
		return false, ""
	case "input_text":
		// Allow typing into search/filter boxes during exploration, block arbitrary form submission/messaging.
		if in != nil {
			var hit planV2Node
			var ok bool
			if a.Ref != "" {
				hit, ok = in.node(a.Ref)
			} else if a.X != nil && a.Y != nil {
				hit, ok = in.nodeAtPoint(*a.X, *a.Y)
			}
			if ok && exploreSearchCue.MatchString(hit.Text+" "+hit.Hint+" "+hit.Resource) {
				return false, ""
			}
		}
		return true, "探索模式只读围栏：禁止在非搜索框自动输入文本，请确认或接管。"
	case "tap", "double_tap", "long_press", "drag", "multi_touch":
		if in == nil {
			return false, ""
		}
		var hit planV2Node
		var ok bool
		if a.Ref != "" {
			hit, ok = in.node(a.Ref)
		} else if a.X != nil && a.Y != nil {
			hit, ok = in.nodeAtPoint(*a.X, *a.Y)
		}
		if ok && exploreWriteCue.MatchString(hit.Text+" "+hit.Hint+" "+hit.Resource) {
			return true, "探索模式只读围栏：检测到可能触发写操作/外发/删除/支付的控件（「" + strings.TrimSpace(hit.Text) + "」），已暂停交由你确认。"
		}
		// Pure-vision fallback (Zero-A11y where Controls is empty): block outbound delivery/write proposals.
		if !ok && (isDeliveryProposal(a, in) || exploreWriteCue.MatchString(a.summary)) {
			return true, "探索模式只读围栏：检测到可能触发外发/写操作的纯视觉点击，已暂停交由你确认。"
		}
	}
	return false, ""
}
