package main

import (
	"fmt"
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
	TapGrid        string // quantized 50x50 pure-vision coordinate cell (e.g. grid(500,900)), zero PII
	Result         string
}

type sanitizedTrainingTrace struct {
	TotalSteps        int
	StrippedSteps     int
	CleanSteps        []cleanTrainingStep
	UsedScroll        bool
	UsedSearchNav     bool
	UsedBacktrack     bool
	MultiStep         bool
	CompletedClean    bool
	HadReplan         bool
	HadNoEffectTap    bool
	HadPopupDetour    bool
	HadRetrySuccess   bool
	PitfallResource   string
	ShortcutResources []string
	VisualHotspots    []string
	PureVisionSteps   int
}

// effectiveTargetPackage resolves the real third-party/system target App for a trace.
// Tasks started from Mika's chat canvas always have EntryPackage == com.wangzan101.mika.dev;
// scanning Steps recovers the actual target package (e.g. com.hpbr.bosszhipin) so
// private self-training & L2 golden demo memory work for 100% of real user tasks.
func effectiveTargetPackage(tr *planV2Trace) (string, string) {
	if tr == nil {
		return "", ""
	}
	if packagePattern.MatchString(tr.EntryPackage) && !planV2Dashboard(tr.EntryPackage) {
		ver := tr.EntryVersion
		if !trainerVersion.MatchString(ver) {
			ver = "1"
		}
		return tr.EntryPackage, ver
	}
	for _, st := range tr.Steps {
		if packagePattern.MatchString(st.AppPackage) && !planV2Dashboard(st.AppPackage) && !trainingSensitivePkg.MatchString(st.AppPackage) {
			ver := "1"
			if tr.AppPackage == st.AppPackage && trainerVersion.MatchString(tr.AppVersion) {
				ver = tr.AppVersion
			}
			return st.AppPackage, ver
		}
	}
	if packagePattern.MatchString(tr.AppPackage) && !planV2Dashboard(tr.AppPackage) && !trainingSensitivePkg.MatchString(tr.AppPackage) {
		ver := tr.AppVersion
		if !trainerVersion.MatchString(ver) {
			ver = "1"
		}
		return tr.AppPackage, ver
	}
	return "", ""
}

func quantizeTapGrid(x, y int) string {
	if x < 0 || x > 1000 || y < 0 || y > 1000 {
		return ""
	}
	gx := (x / 50) * 50
	gy := (y / 50) * 50
	return fmt.Sprintf("grid(%d,%d)", gx, gy)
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
	targetPkg, _ := effectiveTargetPackage(tr)
	if trainingSensitivePkg.MatchString(tr.EntryPackage) || (targetPkg != "" && trainingSensitivePkg.MatchString(targetPkg)) {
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
		case "open_app", "tap", "double_tap", "long_press", "scroll", "swipe", "drag", "multi_touch", "back", "home", "finish", "observe", "wait":
		default:
			out.StrippedSteps++
			continue
		}
		cleanRes := sanitizeResourceForTraining(st.AppPackage, st.TargetResource)
		if st.Result == "NO_CHANGE" {
			// Detect pitfall signals (no-effect tap or popup detour) from desensitized metadata only.
			if st.ActionType == "tap" || st.ActionType == "double_tap" || st.ActionType == "long_press" {
				out.HadNoEffectTap = true
				if out.PitfallResource == "" && cleanRes != "" {
					out.PitfallResource = cleanRes
				}
			}
			if st.Reason == "NOT_ISSUED" || st.Reason == "PAGE_CHANGED" || st.Reason == "SCREEN_CHANGED" {
				out.HadPopupDetour = true
			}
			continue
		}
		if st.Result != "APPLIED" && st.Result != "VERIFIED" {
			continue
		}
		if out.HadNoEffectTap || out.HadPopupDetour {
			out.HadRetrySuccess = true
		}

		tapGrid := ""
		if cleanRes == "" && st.HasTapXY && !planV2Dashboard(st.AppPackage) {
			tapGrid = quantizeTapGrid(st.TapX, st.TapY)
		}
		if cleanRes == "" && (st.HadImage || tapGrid != "") {
			out.PureVisionSteps++
		}
		out.CleanSteps = append(out.CleanSteps, cleanTrainingStep{
			ActionType:     st.ActionType,
			AppPackage:     st.AppPackage,
			TargetResource: cleanRes,
			TapGrid:        tapGrid,
			Result:         st.Result,
		})
		if tapGrid != "" && len(out.VisualHotspots) < 4 {
			dup := false
			for _, prev := range out.VisualHotspots {
				if prev == tapGrid {
					dup = true
					break
				}
			}
			if !dup {
				out.VisualHotspots = append(out.VisualHotspots, tapGrid)
			}
		}
		if cleanRes != "" && len(out.ShortcutResources) < 4 {
			dup := false
			for _, prev := range out.ShortcutResources {
				if prev == cleanRes {
					dup = true
					break
				}
			}
			if !dup {
				out.ShortcutResources = append(out.ShortcutResources, cleanRes)
			}
		}
		switch st.ActionType {
		case "scroll", "swipe", "drag":
			out.UsedScroll = true
		case "back", "home":
			out.UsedBacktrack = true
			if len(out.CleanSteps) >= 2 {
				out.HadPopupDetour = true
			}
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
