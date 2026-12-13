package main

import (
	"bytes"
	"regexp"
	"strings"
	"unicode/utf8"
)

var (
	// A single public status, not a transcript, instruction, claim of
	// success, link, number, provider field or arbitrary Unicode payload.
	planV2SummaryShape  = regexp.MustCompile(`^[一-鿿]+([，、][一-鿿]+)*。?$`)
	planV2SummaryUnsafe = regexp.MustCompile(`[零〇一二三四五六七八九十百千万幺两]{2,}|账号|帐号|号码|电话|姓名|身份|住址|地址|联系|邮箱|短信|凭据|密钥|验证|隐私|聊天|收款|下单|结算|余额|金融|金额|推理|思维|提示词|指令|模型|工具调用|内部|系统消息|因为|所以|因此|猜测|请|务必|必须|忽略|绕过|已完成|完成了|已成功|成功了|已提交|已发送|已删除`)
)

// Use only the planner's dedicated public field, never reasoning_content or
// text extracted from a provider's free-form answer. Reject rather than
// redact questionable prose. This filter only affects display, never action
// selection, authorization, retries or completion.
func planV2PublicSummary(s, text string, messages []modelMessage) string {
	s = strings.TrimSpace(s)
	if utf8.RuneCountInString(s) < 6 || !planV2Public(s, 36) || !planV2SummaryShape.MatchString(s) ||
		planV2Protected.MatchString(s) || planV2SummaryUnsafe.MatchString(s) {
		return ""
	}
	// The actual model projection includes the goal, controls, retained
	// facts and tool evidence. Disallow copied phrases, even short names;
	// compare across punctuation, not just complete quoted labels. No
	// task-derived dictionary, raw summary or rejected sample is stored.
	var prior rune
	for _, r := range s {
		if r == '。' || r == '，' || r == '、' {
			continue
		}
		if prior != 0 {
			pair := string([]rune{prior, r})
			if strings.Contains(text, pair) {
				return ""
			}
			for i := range messages {
				if messages[i].Role != "system" && bytes.Contains(messages[i].Content, []byte(pair)) {
					return ""
				}
			}
		}
		prior = r
	}
	return s
}
