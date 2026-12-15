package main

import (
	"regexp"
	"strings"
	"unicode"
	"unicode/utf8"
)

const (
	planV2SummaryMinRunes = 2
	planV2SummaryMaxRunes = 360
)

var (
	// Local redaction patterns for genuine S1/S2 sensitive fields ONLY.
	// Reasoning words, punctuation, digits (e.g. salary/year/step counts),
	// and app/UI context words are intentionally preserved for transparent CoT.
	summaryPEMSecret   = regexp.MustCompile(`(?i)-----BEGIN [A-Z0-9 ]+-----[\s\S]*?(?:-----END [A-Z0-9 ]+-----|$)`)
	summaryKeyValSecret = regexp.MustCompile(`(?i)((?:密码|口令|交易密码|支付密码|助记词|私钥|password|passcode|passwd|seed[_ ]?phrase|private[_ ]?key|api[-_ ]?key|access[_ ]?token|bearer)\s*[:=：为是]?\s*)([A-Za-z0-9_@#%*&!./+-]{4,})`)
	summaryOTPSecret   = regexp.MustCompile(`(?i)((?:验证码|校验码|动态码|短信码|安全码|otp|cvv|cvc)\s*[:=：为是]?\s*)(\d{4,8})`)
	summaryBankCard    = regexp.MustCompile(`(^|[^0-9])(\d{4}(?:[ -]?\d{4}){2,3}[ -]?\d{1,4})([^0-9]|$)`)
	summaryPhoneCN     = regexp.MustCompile(`(^|[^0-9])(1[3-9]\d{9})([^0-9]|$)`)
)

// redactPlanV2Summary performs in-place local redaction of genuine S1/S2 secrets
// (passwords, OTPs, bank card numbers, phone numbers, PEM keys) without discarding
// the rest of the model's natural Chinese chain-of-thought.
func redactPlanV2Summary(s string) string {
	s = strings.Map(func(r rune) rune {
		if r == '\n' || r == '\r' || r == '\t' {
			return ' '
		}
		if unicode.IsControl(r) || unicode.Is(unicode.Cf, r) {
			return -1
		}
		return r
	}, s)
	s = strings.Join(strings.Fields(strings.TrimSpace(s)), " ")
	if s == "" {
		return ""
	}
	s = summaryPEMSecret.ReplaceAllString(s, "[密钥已脱敏]")
	s = summaryKeyValSecret.ReplaceAllString(s, "${1}[已脱敏]")
	s = summaryOTPSecret.ReplaceAllString(s, "${1}[验证码已脱敏]")
	s = summaryBankCard.ReplaceAllStringFunc(s, func(m string) string {
		sub := summaryBankCard.FindStringSubmatch(m)
		if len(sub) != 4 {
			return m
		}
		digits := 0
		for _, r := range sub[2] {
			if r >= '0' && r <= '9' {
				digits++
			}
		}
		if digits < 13 || digits > 19 {
			return m
		}
		return sub[1] + "[银行卡已脱敏]" + sub[3]
	})
	s = summaryPhoneCN.ReplaceAllString(s, "${1}[手机号已脱敏]${3}")
	s = scrubUpload(s)
	if utf8.RuneCountInString(s) > planV2SummaryMaxRunes {
		runes := []rune(s)
		s = strings.TrimSpace(string(runes[:planV2SummaryMaxRunes-1])) + "…"
	}
	return s
}

// Use the planner's dedicated thought_summary field with full natural Chinese
// reasoning preserved, applying only local redaction for S1/S2 sensitive fields.
// This filter only affects display, never action selection, authorization, retries or completion.
func planV2PublicSummary(s, text string, messages []modelMessage) string {
	value, _ := classifyPlanV2Summary(s, text, messages)
	return value
}

// Record only the admission class. Never persist raw sensitive values.
func classifyPlanV2Summary(s, text string, messages []modelMessage) (string, string) {
	_ = text
	_ = messages
	s = redactPlanV2Summary(s)
	n := utf8.RuneCountInString(s)
	switch {
	case n == 0:
		return "", "missing"
	case n < planV2SummaryMinRunes:
		return "", "length"
	}
	return s, "accepted"
}
