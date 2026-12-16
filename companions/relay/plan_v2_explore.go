package main

import (
	"regexp"
	"strings"
)

const (
	exploreMinBudget = 10
	exploreMaxBudget = 25
)

// planV2ExploreState tracks read-only autonomous exploration in unfamiliar scenes.
// Budget is always >= 10 steps (clamped to [10, 25]). Exhausting the budget or
// encountering a write/destructive/outbound control escalates cleanly to PAUSED_FOR_HUMAN.
type planV2ExploreState struct {
	Active bool   `json:"active,omitempty"`
	Budget int    `json:"budget,omitempty"`
	Used   int    `json:"used,omitempty"`
	Reason string `json:"reason,omitempty"`
}

var (
	exploreGoalCue = regexp.MustCompile(`(?i)探索|摸索|找一下|找找|看看在哪|哪里设置|怎么进入|帮我找|先看看|只看|只查|readonly|read-only|explore`)
	// High-risk mutating/destructive/outbound/authorization cues blocked during blind exploration.
	exploreWriteCue = regexp.MustCompile(`(?i)支付|付款|转账|下单|结算|购买|充值|提现|删除|清空|卸载|注销|重置|格式化|恢复出厂|提交|发送|发出|发布|发表|投递|投简历|打招呼|立即沟通|授权|同意并继续|允许访问|确认订单|pay|payment|checkout|transfer|delete|remove|uninstall|reset|wipe|submit|send|publish|apply|authorize|grant`)
	exploreSearchCue = regexp.MustCompile(`(?i)search|query|filter|搜索|查找|筛选`)
)

// clampExploreBudget enforces AI-selected optimal budget >= 10 and <= 25 steps.
func clampExploreBudget(aiEstimate int) int {
	if aiEstimate < exploreMinBudget {
		return exploreMinBudget
	}
	if aiEstimate > exploreMaxBudget {
		return exploreMaxBudget
	}
	return aiEstimate
}

// shouldEnterExploreMode activates safe read-only exploration when the goal is
// explicitly exploratory, or when entering an unfamiliar app with no active L2/L3 memory
// and a read-only/discovery intent.
func shouldEnterExploreMode(goal string, hasMemory bool) (bool, int, string) {
	if exploreGoalCue.MatchString(goal) {
		est := 12
		if len([]rune(goal)) > 36 {
			est = 16
		}
		return true, clampExploreBudget(est), "exploratory_goal"
	}
	if !hasMemory && isReadOnlyGoal(goal) {
		return true, clampExploreBudget(12), "unfamiliar_readonly_scene"
	}
	return false, 0, ""
}

func isReadOnlyGoal(goal string) bool {
	g := strings.ToLower(goal)
	// Never classify an explicit outbound/delivery/write goal as read-only exploration
	// just because it also mentions "浏览" (e.g. "筛选并浏览岗位详情再点击立即沟通").
	if strings.Contains(g, "投递") || strings.Contains(g, "立即沟通") ||
		strings.Contains(g, "打招呼") || strings.Contains(g, "发送") ||
		strings.Contains(g, "申请") || strings.Contains(g, "提交") ||
		strings.Contains(g, "下单") || strings.Contains(g, "回复") {
		return false
	}
	return strings.Contains(g, "查看") || strings.Contains(g, "查询") ||
		strings.Contains(g, "检查") || strings.Contains(g, "浏览") ||
		strings.Contains(g, "只看") || strings.Contains(g, "不要发") ||
		strings.Contains(g, "不要投") || strings.Contains(g, "严禁投递")
}

// exploreFenceBlocks checks whether a proposed action violates the read-only safety
// fence during unfamiliar-scene exploration. Covers BOTH target_ref and pure-vision (x,y).
func exploreFenceBlocks(in *planV2Input, t *planV2Trace, a planV2Action) (bool, string) {
	if t == nil || t.Explore == nil || !t.Explore.Active {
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
	}
	return false, ""
}
