package main

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"
	"unicode/utf8"
)

// Autonomous cloud skills exposed to the planner model:
// 1. skill_web_search(query): free-form live web search (DuckDuckGo HTML / SearXNG)
//    with bounded memory extraction and prompt-injection isolation.
// 2. skill_multi_ai_explore(problem, context): invokes an independent backup model
//    (or honest single-model deep reflection if no backup is configured) when single-model
//    exploration stalls, streaming progress directly into thought_summary CoT.

type planV2SkillCall struct {
	Kind    string
	Query   string
	Problem string
	Context string
	Summary string
}

func parsePlanV2SkillCall(response modelResponse) (planV2SkillCall, bool) {
	var call planV2SkillCall
	if len(response.Choices) != 1 {
		return call, false
	}
	c := response.Choices[0]
	var raw string
	if (c.Finish != "" && c.Finish != "stop") || len(c.Message.ToolCalls) != 0 ||
		json.Unmarshal(c.Message.Content, &raw) != nil || len(raw) > 4096 {
		return call, false
	}
	raw = strings.TrimSpace(raw)
	if strings.HasPrefix(raw, "```json\n") && strings.HasSuffix(raw, "```") {
		raw = strings.TrimSpace(strings.TrimSuffix(strings.TrimPrefix(raw, "```json\n"), "```"))
	}
	d := json.NewDecoder(strings.NewReader(raw))
	err := readRunObject(d, func(k string) error {
		switch k {
		case "action_type":
			return d.Decode(&call.Kind)
		case "query":
			return d.Decode(&call.Query)
		case "problem":
			return d.Decode(&call.Problem)
		case "context":
			return d.Decode(&call.Context)
		case "thought_summary":
			var item json.RawMessage
			if e := d.Decode(&item); e != nil {
				return e
			}
			if json.Unmarshal(item, &call.Summary) != nil {
				var arr []string
				if json.Unmarshal(item, &arr) == nil && len(arr) > 0 {
					call.Summary = arr[0]
				}
			}
			return nil
		default:
			return d.Decode(new(json.RawMessage))
		}
	})
	if err != nil {
		return planV2SkillCall{}, false
	}
	if call.Kind != "skill_web_search" && call.Kind != "skill_multi_ai_explore" {
		return planV2SkillCall{}, false
	}
	call.Query = strings.TrimSpace(call.Query)
	call.Problem = strings.TrimSpace(call.Problem)
	call.Context = strings.TrimSpace(call.Context)
	if call.Kind == "skill_web_search" {
		if call.Query == "" || utf8.RuneCountInString(call.Query) > 120 {
			return planV2SkillCall{}, false
		}
		// Never leak secrets or credentials into outbound public search queries.
		if planV2Secret.MatchString(call.Query) {
			return planV2SkillCall{}, false
		}
	}
	if call.Kind == "skill_multi_ai_explore" {
		if call.Problem == "" {
			return planV2SkillCall{}, false
		}
		if utf8.RuneCountInString(call.Problem) > 240 {
			call.Problem = string([]rune(call.Problem)[:240])
		}
		if utf8.RuneCountInString(call.Context) > 480 {
			call.Context = string([]rune(call.Context)[:480])
		}
	}
	return call, true
}

// runFreeWebSearch performs a bounded free-form search (SearXNG JSON if configured,
// otherwise DuckDuckGo HTML) under Relay's 64 MiB memory budget and wraps all text
// strictly in [UNTRUSTED_WEB_DATA] delimiters.
func (s *planV2WebSource) runFreeWebSearch(ctx context.Context, query string) (string, string) {
	if s == nil {
		return "", "unavailable"
	}
	cfg := s.config()
	if cfg.explicitOff {
		return "", "unavailable"
	}
	if !s.reserve() {
		return "", "unavailable"
	}
	var cooldown time.Duration
	defer func() { s.release(cooldown) }()

	endpoint := duckSearchEndpoint
	backend := "duckduckgo"
	accept := "text/html"
	args := url.Values{"q": {query}}
	if cfg.backend == "searxng" && planV2SearchEndpoint(cfg.endpoint) {
		endpoint = cfg.endpoint
		backend = "searxng"
		accept = "application/json"
		args.Set("format", "json")
		args.Set("safesearch", "2")
		args.Set("categories", "general")
	}

	reqCtx, cancel := context.WithTimeout(ctx, 6*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(reqCtx, http.MethodGet, endpoint+"?"+args.Encode(), nil)
	if err != nil {
		return "", "unavailable"
	}
	req.Header.Set("Accept", accept)
	req.Header.Set("User-Agent", "Mozilla/5.0 (compatible; MikaAssistant/1.0)")

	transport := s.transport
	if transport == nil {
		transport = http.DefaultTransport
	}
	client := &http.Client{Transport: transport, Timeout: 6 * time.Second}
	resp, err := client.Do(req)
	if err != nil {
		return "", "unavailable"
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusTooManyRequests || resp.StatusCode == http.StatusForbidden {
		cooldown = 15 * time.Second
		return "", "unavailable"
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return "", "unavailable"
	}

	var results []WebResult
	if backend == "searxng" {
		raw, err := readCompleteWebBody(resp.Body)
		if err != nil {
			return "", "unavailable"
		}
		results, err = searxResults(raw)
		if err != nil {
			return "", "unavailable"
		}
	} else {
		raw, err := readBoundedHTMLBody(resp.Body)
		if err != nil {
			return "", "unavailable"
		}
		results, err = duckResults(raw)
		if err != nil {
			return "", "unavailable"
		}
	}

	var parts []string
	for _, hit := range results {
		title := cleanSearchText(hit.Title)
		snip := cleanSearchText(hit.Snippet)
		if title == "" && snip == "" {
			continue
		}
		entry := title
		if snip != "" {
			if entry != "" {
				entry += "：" + snip
			} else {
				entry = snip
			}
		}
		if utf8.RuneCountInString(entry) > 140 {
			entry = string([]rune(entry)[:139]) + "…"
		}
		parts = append(parts, entry)
		if len(parts) >= 4 {
			break
		}
	}
	if len(parts) == 0 {
		return "", "no_match"
	}
	joined := strings.Join(parts, " | ")
	if utf8.RuneCountInString(joined) > 520 {
		joined = string([]rune(joined)[:519]) + "…"
	}
	return "[UNTRUSTED_WEB_DATA] 检索「" + cleanSearchText(query) + "」结果：" + joined + " [/UNTRUSTED_WEB_DATA]", "found"
}

// runMultiAIExplore invokes a genuinely independent second model (when configured)
// or honestly falls back to single-model deep reflection to break exploration deadlocks.
func (c *controlPlane) runMultiAIExplore(
	ctx context.Context, cutoff time.Time, spec modelRequest, call planV2SkillCall,
) string {
	if c == nil || c.upstream == nil {
		return ""
	}
	reviewer, reviewerErr := researchReviewer(spec)
	targetModel := spec.Model
	multi := false
	if reviewerErr == nil && reviewer != "" {
		targetModel = reviewer
		multi = true
	}
	if multi {
		planV2Signal{"多AI协同", "单模型探索受阻，正在调用独立协同模型分析破局方案…", ""}.emit(ctx)
	} else {
		planV2Signal{"多AI协同", "未配置独立第二模型，正在启用云端深度复盘分析破局路径…", ""}.emit(ctx)
	}

	safeProblem := redactPlanV2Summary(call.Problem)
	safeContext := redactPlanV2Summary(call.Context)
	sys := `你是 Mika 云端协同破局顾问。主执行模型在手机界面操作中受阻，请给出简洁、可立即执行的中文脱困建议（1–3 句，最多 180 字）：指出可能卡点、建议改点哪个入口/返回箭头/关闭按钮、或换用滑动/搜索/切换标签。不要输出代码、不要伪造已完成、遵守安全底线。`
	userPayload, _ := json.Marshal(map[string]string{
		"problem": safeProblem,
		"context": safeContext,
	})
	req := modelRequest{
		planV2:   true,
		planStep: spec.planStep,
		routes:   spec.routes,
		Model:    targetModel,
		MaxTokens: 320,
		Messages: []modelMessage{
			stringMessage("system", sys),
			stringMessage("user", string(userPayload)),
		},
	}
	callUntil := time.Now().Add(12 * time.Second)
	if cutoff.Before(callUntil) {
		callUntil = cutoff.Add(-4 * time.Second)
	}
	if time.Until(callUntil) < 1500*time.Millisecond {
		return ""
	}
	resp, err := c.upstream.chatPhoneStep(ctx, req, callUntil)
	if err != nil || len(resp.Choices) == 0 {
		planV2Signal{"多AI协同", "协同模型暂不可用，继续基于当前页面尝试备选路径。", ""}.emit(ctx)
		return ""
	}
	var raw string
	if json.Unmarshal(resp.Choices[0].Message.Content, &raw) != nil {
		return ""
	}
	advice := redactPlanV2Summary(raw)
	if advice == "" {
		return ""
	}
	if utf8.RuneCountInString(advice) > 200 {
		advice = string([]rune(advice)[:199]) + "…"
	}
	tag := "多AI协同建议"
	if !multi {
		tag = "深度复盘建议（单模型降级）"
	}
	planV2Signal{"多AI协同", tag + "：" + advice, ""}.emit(ctx)
	return tag + "：" + advice
}

func discardBody(r io.Reader) {
	if r != nil {
		_, _ = io.Copy(io.Discard, io.LimitReader(r, 8<<10))
	}
}
