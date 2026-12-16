package main

import (
	"context"
	"encoding/json"
	"fmt"
	"log"
	"math"
	"strings"
	"time"
	"unicode/utf8"
)

const (
	reflectorRepeatTapRadius = 60.0
	reflectorWindowSteps     = 6
)

type reflectionTrigger struct {
	Triggered    bool
	Reason       string
	ForbiddenTap *[2]int
	RepeatAction string // optional exact repeat signature for consecutive no-effect
}

func normPointDistance(x1, y1, x2, y2 int) float64 {
	dx := float64(x1 - x2)
	dy := float64(y1 - y2)
	return math.Hypot(dx, dy)
}

// detectReflectionTrigger decides whether Reflection-on-Demand should fire on
// this step. Zero extra calls happen during normal forward progress.
//
// Triggers ONLY on:
//  1. >= 2 consecutive steps with no effective progress (Unchanged / NO_EFFECT), OR
//  2. Page oscillation (A->B->A->B or A->B->C->A->B->C), OR
//  3. The MOST RECENT step was a tap whose normalized distance to an earlier tap
//     in the last 6 steps (without an intervening swipe/scroll/open_app/home that
//     scrolled new items into the same screen slot) is < 60.
func detectReflectionTrigger(t *planV2Trace) reflectionTrigger {
	if t == nil || len(t.Steps) == 0 {
		return reflectionTrigger{}
	}
	var trig reflectionTrigger

	// Check whether the LATEST step itself repeated a tap in the same region
	// without an intervening scroll/swipe/open_app/home resetting list positions.
	// This prevents phantom triggers on unrelated later steps and avoids false
	// positives when scrolling a feed brings a new card into the same (x,y) slot.
	start := max(0, len(t.Steps)-reflectorWindowSteps)
	recent := t.Steps[start:]
	last := t.Steps[len(t.Steps)-1]
	if last.ActionType == "tap" && last.HasTapXY {
		for i := len(t.Steps) - 2; i >= start; i-- {
			prev := t.Steps[i]
			if prev.ActionType == "swipe" || prev.ActionType == "scroll" ||
				prev.ActionType == "open_app" || prev.ActionType == "home" {
				break
			}
			if prev.ActionType == "tap" && prev.HasTapXY &&
				normPointDistance(last.TapX, last.TapY, prev.TapX, prev.TapY) < reflectorRepeatTapRadius {
				pt := [2]int{last.TapX, last.TapY}
				trig.Triggered = true
				trig.Reason = "repeated_tap_region"
				trig.ForbiddenTap = &pt
				break
			}
		}
	}

	if t.ConsecutiveNoEffect >= 2 {
		trig.Triggered = true
		if trig.Reason == "" {
			trig.Reason = "consecutive_no_effect"
		}
		last := t.Steps[len(t.Steps)-1]
		if last.ActionType == "tap" && last.HasTapXY && trig.ForbiddenTap == nil {
			pt := [2]int{last.TapX, last.TapY}
			trig.ForbiddenTap = &pt
		}
		trig.RepeatAction = last.ActionSummary
	}

	if t.PagePeriod == 2 || t.PagePeriod == 3 {
		trig.Triggered = true
		if trig.Reason == "" {
			trig.Reason = fmt.Sprintf("page_oscillation_p%d", t.PagePeriod)
		}
		// Find most recent tap inside the oscillating window to forbid re-clicking it.
		if trig.ForbiddenTap == nil {
			for i := len(recent) - 1; i >= 0; i-- {
				if recent[i].ActionType == "tap" && recent[i].HasTapXY {
					pt := [2]int{recent[i].TapX, recent[i].TapY}
					trig.ForbiddenTap = &pt
					break
				}
			}
		}
	}

	return trig
}

func actionTapCoords(a planV2Action, frame *planV2Input) (int, int, bool) {
	if a.Type != "tap" && a.Type != "double_tap" && a.Type != "long_press" {
		return 0, 0, false
	}
	if a.X != nil && a.Y != nil {
		return *a.X, *a.Y, true
	}
	if a.VisionRegion != nil {
		return (a.VisionRegion.XMin + a.VisionRegion.XMax) / 2, (a.VisionRegion.YMin + a.VisionRegion.YMax) / 2, true
	}
	if frame != nil && a.Ref != "" {
		if n, ok := frame.node(a.Ref); ok && len(n.Bounds) == 4 {
			return (n.Bounds[0] + n.Bounds[2]) / 2, (n.Bounds[1] + n.Bounds[3]) / 2, true
		}
	}
	return 0, 0, false
}

// isRepeatedLoopAction performs server-side hard rejection when reflection has
// fired and the planner still tries to emit the exact same loop tap or failed action.
func isRepeatedLoopAction(a planV2Action, frame *planV2Input, t *planV2Trace, trig reflectionTrigger) (bool, string) {
	if !trig.Triggered {
		return false, ""
	}
	if trig.ForbiddenTap != nil && a.Type == "tap" {
		if x, y, ok := actionTapCoords(a, frame); ok {
			if normPointDistance(x, y, trig.ForbiddenTap[0], trig.ForbiddenTap[1]) < reflectorRepeatTapRadius {
				return true, fmt.Sprintf("forbidden_repeat_tap_(%d,%d)_near_(%d,%d)", x, y, trig.ForbiddenTap[0], trig.ForbiddenTap[1])
			}
		}
	}
	if t != nil && t.ConsecutiveNoEffect >= 2 && len(t.Steps) > 0 {
		last := t.Steps[len(t.Steps)-1]
		if a.Type == last.ActionType {
			if a.Type == "tap" && last.HasTapXY {
				if x, y, ok := actionTapCoords(a, frame); ok && normPointDistance(x, y, last.TapX, last.TapY) < reflectorRepeatTapRadius {
					return true, fmt.Sprintf("consecutive_no_effect_tap_(%d,%d)", x, y)
				}
			}
			if a.Type == "back" || a.Type == "wait" {
				return true, "consecutive_no_effect_" + a.Type
			}
		}
	}
	return false, ""
}

// runOnDemandReflector executes one independent reflection call using recent
// comparison screenshots and full multi-turn history to diagnose why the agent
// stalled or oscillated and return a concrete breakout directive.
func (c *controlPlane) runOnDemandReflector(
	ctx context.Context,
	cutoff time.Time,
	spec modelRequest,
	in *planV2Input,
	run *planV2Run,
	trig reflectionTrigger,
) string {
	if c == nil || c.upstream == nil || spec.routes == nil || !trig.Triggered {
		return ""
	}
	// Prefer an independent strong/backup vision model when configured, else primary vision/model.
	var chosen planV2Capabilities
	visionProfiles := spec.routes.visionProfiles()
	if len(visionProfiles) >= 2 {
		chosen = visionProfiles[1]
	} else if len(visionProfiles) == 1 {
		chosen = visionProfiles[0]
	} else if spec.routes.backup.name != "" {
		chosen = spec.routes.backup
	} else {
		chosen = spec.routes.primary
	}
	if chosen.name == "" {
		return ""
	}

	planV2Signal{"轨迹反思", "检测到页面停滞或往返循环，正在结合历史截图反思脱困策略…", ""}.emit(ctx)

	// Build compact trajectory narrative from recent steps.
	var traj strings.Builder
	fmt.Fprintf(&traj, "目标：%s\n当前页面：%s (Step %d)\n触发原因：%s\n", in.Goal, in.Package, in.Step, trig.Reason)
	if run.Trace.ProgressNote != "" {
		fmt.Fprintf(&traj, "当前进度笔记：%s\n", run.Trace.ProgressNote)
	}
	if trig.ForbiddenTap != nil {
		fmt.Fprintf(&traj, "高频重复点击区域：归一化坐标 (%d, %d) 附近（已反复点击无效或引发往返）\n", trig.ForbiddenTap[0], trig.ForbiddenTap[1])
	}
	traj.WriteString("近期轨迹：\n")
	start := max(0, len(run.Trace.Steps)-8)
	for _, st := range run.Trace.Steps[start:] {
		fmt.Fprintf(&traj, "- Step %d [%s]: action=%s result=%s(%s)", st.Number, st.AppPackage, st.ActionType, st.Result, st.Reason)
		if st.HasTapXY {
			fmt.Fprintf(&traj, " xy=(%d,%d)", st.TapX, st.TapY)
		}
		if st.ThoughtSummary != "" {
			fmt.Fprintf(&traj, " thought=%s", st.ThoughtSummary)
		}
		traj.WriteByte('\n')
	}

	sys := `你是 Mika 云端轨迹反思器（Reflector）。智能体在手机操作中出现了停滞、无效果或往返死循环。
请结合多张历史对比截图与轨迹，用 1–3 句简洁中文（不超过 180 字）给出明确的【脱困策略与新子目标】：
1. 指出为什么卡住或重复（例如：反复点回同一条目、点击了无效区域、未向下翻页）；
2. 给出下一步必须执行的替代动作（例如：必须大幅向下滑动翻页 swipe(direction="up")，禁止再点击已访问区域，或点击右上角关闭/左上角返回）；
3. 严禁输出 JSON 代码块、严禁伪造已完成、严守 S1/S2/S3 安全底线。`

	msgs := []modelMessage{stringMessage("system", sys)}
	var attachments map[int]transientJPEG

	// Attach up to 3 comparison screenshots (up to 2 recent cached + current live) when model supports vision.
	if chosen.vision {
		attachments = make(map[int]transientJPEG, 3)
		cached := c.visionCache().Recent(in.TaskID, 2, in.Step-1)
		for _, f := range cached {
			idx := len(msgs)
			msgs = append(msgs, stringMessage("user", fmt.Sprintf("[对比历史截图 Step %d]", f.Step)))
			attachments[idx] = f.Frame
		}
		if in.Level == "L2" && validVisionJPEG(in.Image) {
			idx := len(msgs)
			msgs = append(msgs, stringMessage("user", "[当前最新截图]\n"+traj.String()))
			attachments[idx] = in.Image
		} else {
			msgs = append(msgs, stringMessage("user", traj.String()))
		}
	} else {
		msgs = append(msgs, stringMessage("user", traj.String()))
	}

	req := modelRequest{
		planV2:            true,
		planStep:          in.Step,
		routes:            &planV2Routes{primary: chosen},
		Model:             chosen.name,
		MaxTokens:         280,
		knowledge:         spec.knowledge,
		Messages:          msgs,
		visionAttachments: attachments,
	}
	if len(attachments) == 0 {
		req.visionAttachments = nil
	}

	callUntil := time.Now().Add(12 * time.Second)
	if cutoff.Before(callUntil) {
		callUntil = cutoff.Add(-5 * time.Second)
	}
	if time.Until(callUntil) < 2*time.Second {
		return fallbackReflectionAdvice(trig)
	}

	reflectCtx := context.WithValue(ctx, planV2MeterKey{}, (*planV2Metrics)(nil))
	resp, err := c.upstream.chatPhoneStep(reflectCtx, req, callUntil)
	if err != nil && errorsIsImageLimit(err) && len(attachments) > 1 {
		// Retry Reflector with just current frame (or text-only) so reflection never fails on multi-image cap.
		req.Messages = []modelMessage{stringMessage("system", sys), stringMessage("user", traj.String())}
		if in.Level == "L2" && validVisionJPEG(in.Image) {
			req.visionAttachments = map[int]transientJPEG{1: in.Image}
		} else {
			req.visionAttachments = nil
		}
		resp, err = c.upstream.chatPhoneStep(reflectCtx, req, callUntil)
	}
	advice := ""
	if err == nil && len(resp.Choices) > 0 {
		var raw string
		if json.Unmarshal(resp.Choices[0].Message.Content, &raw) == nil {
			advice = redactPlanV2Summary(raw)
			if utf8.RuneCountInString(advice) > 220 {
				advice = string([]rune(advice)[:219]) + "…"
			}
		}
	}
	if advice == "" {
		advice = fallbackReflectionAdvice(trig)
	}
	appendSanitizedReflectorNote(&run.Trace, advice)
	log.Printf("plan_v2_reflector task_id=%s step=%d triggered=true reason=%s model=%s images=%d advice_len=%d",
		in.TaskID, in.Step, trig.Reason, chosen.name, len(req.visionAttachments), utf8.RuneCountInString(advice))
	planV2Signal{"轨迹反思", "反思破局：" + advice, ""}.emit(ctx)
	return advice
}

func errorsIsImageLimit(err error) bool {
	if err == nil {
		return false
	}
	return strings.Contains(err.Error(), "multi-image")
}

func fallbackReflectionAdvice(trig reflectionTrigger) string {
	if trig.ForbiddenTap != nil {
		return fmt.Sprintf("检测到在坐标(%d,%d)附近反复操作或往返循环，禁止再次点击该区域！下一步必须大幅滑动翻页（如 swipe direction=\"up\"）或选择完全不同的新条目/入口。", trig.ForbiddenTap[0], trig.ForbiddenTap[1])
	}
	return "检测到连续多步无有效进展或页面往返循环，禁止重复上一步操作！下一步请更换动作类型（大幅滑动翻页、点击右上角关闭/左上角返回或选择未访问的新条目）。"
}
