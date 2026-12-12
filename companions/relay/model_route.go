package main

import (
	"encoding/json"
	"strings"
)

// selectCloudModel chooses the upstream model on the server. Phone-supplied
// role is a hint only and never blindly trusted for routing.
// - vision when the step carries an image part or role==vision
// - planner for first step, failure retry, exception recovery, or unknown page
// - fast for known-page routine advancement
func selectCloudModel(contract workflowContract, input stepInput, scope fwScope, stepCount int, advice string) (model, recovery string) {
	fast := contract.Models.Fast
	planner := contract.Models.Planner
	vision := contract.Models.Vision
	if fast == "" {
		fast = defaults3A.Fast
	}
	if planner == "" {
		planner = defaults3A.Planner
	}
	if vision == "" {
		vision = defaults3A.Vision
	}
	hasImage := false
	for _, m := range input.Messages {
		if m.Role == "user" && messageHasImage(m.Content) {
			hasImage = true
			break
		}
	}
	if hasImage || input.Role == "vision" {
		// Never degrade an image-bearing request into a text-only route.
		return vision, ""
	}
	adviceLower := strings.ToLower(advice)
	needsPlanner := stepCount <= 1 ||
		scope.app == "" || scope.anchor == "" ||
		strings.Contains(adviceLower, "need_human") ||
		strings.Contains(adviceLower, "captcha") ||
		strings.Contains(adviceLower, "login_expired") ||
		strings.Contains(adviceLower, "risk_control") ||
		strings.Contains(adviceLower, "fallback_slow") ||
		strings.Contains(adviceLower, "异常") ||
		input.Role == "planner"
	if needsPlanner {
		return planner, fast
	}
	if scope.onTarget {
		return fast, planner
	}
	return fast, planner
}

func messageHasImage(raw []byte) bool {
	if len(raw) == 0 {
		return false
	}
	var parts []struct {
		Type string `json:"type"`
	}
	if json.Unmarshal(raw, &parts) != nil {
		return false
	}
	for _, p := range parts {
		if p.Type == "image_url" {
			return true
		}
	}
	return false
}
