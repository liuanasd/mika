package main

import (
	"context"
	"encoding/json"
	"fmt"
	"mime"
	"net/http"
	"strconv"
	"strings"
	"time"
)

// One POST, one reservation, one terminal event. A stream is not a second
// API for fetching a proposal: no event IDs, automatic replay or shared queue.
type planV2ReplyWriter struct {
	w      http.ResponseWriter
	step   int
	stream *http.ResponseController
}

func newPlanV2ReplyWriter(w http.ResponseWriter, r *http.Request, step int) planV2ReplyWriter {
	reply := planV2ReplyWriter{w: w, step: step}
	w.Header().Add("Vary", "Accept")
	if _, ok := w.(http.Flusher); !ok {
		return reply
	}
	// Require an explicit opt-in. In particular */* still means legacy JSON.
	for _, header := range r.Header.Values("Accept") {
		for _, entry := range strings.Split(header, ",") {
			kind, params, err := mime.ParseMediaType(entry)
			if err != nil || kind != "text/event-stream" {
				continue
			}
			if q, ok := params["q"]; ok {
				if weight, err := strconv.ParseFloat(q, 64); err != nil || !(weight > 0 && weight <= 1) {
					continue
				}
			}
			w.Header().Set("Content-Type", "text/event-stream; charset=utf-8")
			w.Header().Set("Cache-Control", "no-store, no-transform")
			w.Header().Set("X-Accel-Buffering", "no")
			reply.stream = http.NewResponseController(w)
			return reply
		}
	}
	return reply
}

// A slow reader must not hold the single planning slot indefinitely. Clear
// the per-write deadline between heartbeats and before connection reuse.
func (p planV2ReplyWriter) send(event string, payload any) error {
	_ = p.stream.SetWriteDeadline(time.Now().Add(3 * time.Second))
	defer p.stream.SetWriteDeadline(time.Time{})
	if event == "" {
		if _, err := fmt.Fprint(p.w, ": heartbeat\n\n"); err != nil {
			return err
		}
	} else {
		data, err := json.Marshal(payload)
		if err != nil {
			return err
		}
		if _, err := fmt.Fprintf(p.w, "event: %s\ndata: %s\n\n", event, data); err != nil {
			return err
		}
	}
	return p.stream.Flush()
}

func (p planV2ReplyWriter) progress(label, summary string) error {
	return p.send("progress", map[string]any{
		"step_index": p.step, "stage_label": label, "thought_summary": summary,
	})
}

// Only disclose the current phase and observed UI/transport feedback, never
// provider deltas, private reasoning, screen text or an unissued action.
func (p planV2ReplyWriter) describe(t *planV2Trace) error {
	if planV2RevisionBoundary(t, p.step) {
		return p.progress("目标已更新", "已更新目标，保留之前的发现和当前页面。")
	}
	if len(t.Steps) == 0 {
		return p.progress("理解目标", "正在理解你的目标，结合当前画面寻找入口。")
	}
	if t.PagePeriod != 0 {
		return p.progress("检查重复路径", "最近几个页面反复出现，正在核对是否有新发现。")
	}
	if t.Unchanged {
		return p.progress("尝试其他路径", "页面没有明显变化，正在寻找其他办法。")
	}
	last := t.Steps[len(t.Steps)-1]
	if last.Result == "APPLIED" {
		switch last.ActionType {
		case "open_app":
			return p.progress("核对页面", "正在查看打开的页面，寻找目标入口。")
		case "tap", "long_press":
			return p.progress("核对页面", "点击后页面有变化，正在核对是否达到目标。")
		case "scroll", "swipe":
			return p.progress("核对页面", "正在查看滚动后出现的内容。")
		case "input_text":
			return p.progress("核对页面", "正在核对输入后的页面状态。")
		case "back":
			return p.progress("核对页面", "正在从返回后的页面重新寻找入口。")
		}
	}
	return p.progress("核对页面", "正在对照当前页面和你的目标，判断下一步。")
}

func (p planV2ReplyWriter) withProgress(ctx context.Context, disconnect context.CancelFunc, trace *planV2Trace,
	plan func(context.Context) (planV2Action, error)) (planV2Action, error) {
	if p.stream == nil {
		return plan(ctx)
	}
	if err := p.describe(trace); err != nil {
		disconnect()
		return planV2Action{}, context.Canceled
	}

	// A single writer owns the response for the duration of inference. The
	// gateway never waits on socket I/O. Join before the issue transaction:
	// a broken stream can abandon an inference, never re-arm a native action.
	updates := make(chan planV2Signal, 8*planV2MaxCalls)
	ctx = context.WithValue(ctx, planV2ProgressKey{}, updates)
	finished := make(chan struct{})
	done := make(chan struct{})
	go func() {
		defer close(done)
		beats := time.NewTicker(4 * time.Second)
		defer beats.Stop()
		forward := func(update planV2Signal) error {
			if update.web == "" {
				return p.progress(update.stage, update.summary)
			}
			return p.send("progress", map[string]any{
				"step_index": p.step, "stage_label": update.stage,
				"thought_summary": update.summary, "web_search_status": update.web,
			})
		}
		for {
			var err error
			select {
			case <-ctx.Done():
				return
			case <-finished:
				// Don't drop the last tool status if the next answer is fast.
				for ctx.Err() == nil && len(updates) != 0 {
					if forward(<-updates) != nil {
						disconnect()
						break
					}
				}
				return
			case <-beats.C:
				err = p.send("", nil)
			case update := <-updates:
				err = forward(update)
			}
			if err != nil {
				disconnect()
				return
			}
		}
	}()
	defer func() {
		close(finished)
		<-done
	}()
	return plan(ctx)
}

func (p planV2ReplyWriter) failure(err error, wait int64) {
	if p.stream == nil {
		if wait > 0 {
			p.w.Header().Set("Retry-After", strconv.FormatInt(wait, 10))
		}
		planV2WriteError(p.w, err)
		return
	}
	safe := planV2PublicError(err)
	payload := map[string]any{
		"http_status": safe.status,
		"error":       map[string]string{"code": safe.code, "message": safe.code},
	}
	if wait > 0 {
		payload["retry_after_seconds"] = wait
	}
	_ = p.send("error", payload)
}

// Keep the existing JSON envelope intact under result. Top-level metadata
// is display-only: even a proposed finish must await a verified device read.
func (p planV2ReplyWriter) result(result any, state, action string) {
	if p.stream == nil {
		writeJSON(p.w, http.StatusOK, result)
		return
	}
	status, label, message := "FAILED", "未能完成", "暂时无法确认任务完成。"
	switch state {
	case stateRunning:
		status, message = "CONTINUE", ""
		label = map[string]string{
			"open_app": "打开应用", "tap": "点击控件", "double_tap": "双击目标", "scroll": "滚动页面",
			"long_press": "长按目标", "swipe": "滑动页面", "drag": "拖动操作", "multi_touch": "多指手势",
			"input_text": "输入内容", "back": "返回上页", "home": "返回桌面", "wait": "等待页面",
			"observe": "查看页面", "finish": "确认结果", "fail": "未能完成",
		}[action]
		if out, ok := result.(planV2Output); ok && out.Type == "fail" && out.Reason == "NO_PROGRESS" {
			label = "等待接管"
		}
	case stateVerified:
		status, label, message = "COMPLETED", "任务完成", "已核实任务结果。"
	case stateHuman:
		status, label, message = "NEED_USER", "等待接管", "需要你在手机上处理。"
	case stateCancelled:
		label, message = "任务停止", "任务已停止。"
	}
	event := map[string]any{
		"step_index": p.step, "stage_label": label, "goal_status": status,
		"final_message": message, "result": result,
	}
	if action != "" {
		event["action"] = action
	}
	if out, ok := result.(planV2Output); ok && out.summary != "" {
		// Only the checked proposal that survived the issue fence gets a
		// public status. Its display sentence is never executable or proof.
		if err := p.send("progress", map[string]any{
			"step_index": p.step, "stage_label": label,
			"thought_summary": out.summary, "summary_source": "model",
		}); err != nil {
			return
		}
	}
	_ = p.send("result", event)
}
