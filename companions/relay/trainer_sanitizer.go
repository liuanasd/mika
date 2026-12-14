package main

import (
	"regexp"
	"strings"
)

// Intelligent privacy-separating sanitizer for the private self-training pipeline.
//
// Execution plane may allow sensitive screens/actions when S1/S2/S3 are enabled by
// the owner, so tasks keep running smoothly. Before ANY trajectory enters training,
// this sanitizer strictly separates and strips sensitive steps, sensitive resources,
// user-entered values, and private apps, keeping ONLY clean non-sensitive structural
// navigation evidence for distillation and feedback.

var (
	trainingSensitivePkg = regexp.MustCompile(`(?i)(?:^|[._])(?:mms|messaging|bank\w*|wallet|alipay\w*|authenticator\w*|pay|crypto\w*|password\w*|keychain|credentials?)(?:$|[._])`)
	trainingSensitiveRes = regexp.MustCompile(`(?i)(?:password|passwd|passcode|otp|pin_?input|cvv|cvc|2fa|mfa|pay_?|billing|wallet|bank|credit_?card|transfer|checkout|withdraw|credential|auth_?code|verify_?code|verification|login_?form|sms_?code|id_?number|phone_?number|email|mailbox|chat_?body|message_?body|text_?message|private_?key|seed_?phrase|secret|token|security_?code|captcha)`)
	trainingDigitRun     = regexp.MustCompile(`\d{5,}`)
)

type cleanTrainingStep struct {
	ActionType     string
	AppPackage     string
	TargetResource string // scrubbed: empty if sensitive or noisy
	Result         string
}

type sanitizedTrainingTrace struct {
	TotalSteps     int
	StrippedSteps  int
	CleanSteps     []cleanTrainingStep
	UsedScroll     bool
	UsedSearchNav  bool
	UsedBacktrack  bool
	MultiStep      bool
	CompletedClean bool
	HadReplan      bool
}

func isSensitiveTrainingReason(reason string) bool {
	u := strings.ToUpper(reason)
	return strings.Contains(u, "PRIVATE") ||
		strings.Contains(u, "PROTECTED") ||
		strings.Contains(u, "FINANCIAL") ||
		strings.Contains(u, "SECRET") ||
		strings.Contains(u, "SENSITIVE") ||
		strings.Contains(u, "CREDENTIAL")
}

func sanitizeResourceForTraining(pkg, res string) string {
	if res == "" || trainingSensitiveRes.MatchString(res) || trainingDigitRun.MatchString(res) || scrubUpload(res) != res {
		return ""
	}
	if planV2Protected.MatchString(res) || planV2LiveProtected.MatchString(res) {
		return ""
	}
	if pkg != "" && !safeResource(res, pkg) {
		return ""
	}
	return res
}

// separateSensitiveForTraining splits a trace into stripped sensitive steps
// (discarded) and clean structural steps (retained for intelligent training).
func separateSensitiveForTraining(tr *planV2Trace) sanitizedTrainingTrace {
	var out sanitizedTrainingTrace
	if tr == nil {
		return out
	}
	if trainingSensitivePkg.MatchString(tr.EntryPackage) {
		out.TotalSteps = len(tr.Steps)
		out.StrippedSteps = len(tr.Steps)
		return out
	}

	out.TotalSteps = len(tr.Steps)
	for _, st := range tr.Steps {
		// 1. Always strip user text inputs, holds/rejects, private packages, sensitive reasons, and sensitive resources.
		if st.ActionType == "input_text" ||
			st.Result == "HELD" || st.Result == "REJECTED" || st.Result == "UNKNOWN" ||
			trainingSensitivePkg.MatchString(st.AppPackage) ||
			isSensitiveTrainingReason(st.Reason) ||
			trainingSensitiveRes.MatchString(st.TargetResource) ||
			planV2LiveProtected.MatchString(st.TargetResource) {
			out.StrippedSteps++
			continue
		}

		// 2. Keep only clean structural navigation steps with scrubbed resource anchors.
		switch st.ActionType {
		case "open_app", "tap", "scroll", "swipe", "back", "finish", "observe", "wait":
		default:
			out.StrippedSteps++
			continue
		}
		if st.Result != "APPLIED" && st.Result != "VERIFIED" {
			continue
		}

		cleanRes := sanitizeResourceForTraining(st.AppPackage, st.TargetResource)
		out.CleanSteps = append(out.CleanSteps, cleanTrainingStep{
			ActionType:     st.ActionType,
			AppPackage:     st.AppPackage,
			TargetResource: cleanRes,
			Result:         st.Result,
		})
		switch st.ActionType {
		case "scroll", "swipe":
			out.UsedScroll = true
		case "back":
			out.UsedBacktrack = true
		case "tap":
			lower := strings.ToLower(cleanRes)
			if strings.Contains(lower, "search") || strings.Contains(lower, "query") || strings.Contains(lower, "filter") {
				out.UsedSearchNav = true
			}
		}
	}

	out.MultiStep = len(out.CleanSteps) >= 3
	out.CompletedClean = tr.State == stateVerified && len(out.CleanSteps) > 0
	out.HadReplan = tr.Metrics != nil && tr.Metrics.Replanned > 0
	return out
}
