package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"strconv"
	"strings"
	"time"
)

// Stage 2 uses the same VPS New-API planner. No executable gesture, parameter,
// actual control ID, text, version, app, tenant, task or identity leaves Relay.
// Local ordinal aliases keep the *relationships* between observed pages.
type planOrdinal struct {
	Number  int    `json:"step"`
	Type    string `json:"action"`
	Result  string `json:"result"`
	Before  string `json:"before,omitempty"`
	After   string `json:"after,omitempty"`
	Control string `json:"resource,omitempty"`
}

func (s planSample) plannerInput() string {
	ids := make(map[string]string)
	alias := func(id string) string {
		if id == "" {
			return ""
		}
		if ids[id] == "" {
			ids[id] = "p" + strconv.Itoa(len(ids)+1)
		}
		return ids[id]
	}
	seq := make([]planOrdinal, 0, len(s.Actions))
	for _, a := range s.Actions {
		seq = append(seq, planOrdinal{a.Seq, a.Type, a.Effect, alias(a.Before), alias(a.After), alias(a.Target)})
	}
	input, _ := json.Marshal(map[string]any{"evidence_class": s.GoalClass, "finding": s.Reason, "transitions": seq})
	return string(input)
}

type planLesson struct {
	Kind   string `json:"kind"`
	Useful int    `json:"key_step"`
	Proof  int    `json:"verification_step"`
}

func (c *controlPlane) planSecondReview(ctx context.Context, j *planLearningJob) (planLesson, int, error) {
	var reason = errors.New("unverified plan review")
	var result planLesson
	if c.upstream == nil || c.upstream.url != localModelEndpoint || c.upstream.inCooldown() {
		return result, 0, reason
	}
	prompt := "Review one minimized native UI trace. Output ONLY one JSON object: kind, key_step, verification_step. " +
		"Use kind workflow_proposal only for a coherent success ending in VERIFIED finish. Choose a useful *earlier* navigation step number, preferably a page transition with a resource, and set verification_step to the last finish step. " +
		"Use kind general_avoidance only for a repeated two-page cycle near a step limit. Cite the first tap of the last two cycles and the last back step. " +
		"Return kind insufficient for contradictions. Never infer that a label matches a business outcome. Do not emit prose, raw data, values or actions."
	req := modelRequest{knowledge: &stepKnowledgeFence{db: c.store.db, current: j.current},
		Model: defaults3A.Planner, MaxTokens: 160, Messages: []modelMessage{stringMessage("system", prompt), stringMessage("user", j.sample.plannerInput())}}
	resp, e := c.upstream.chat(ctx, req)
	if e != nil || len(resp.Choices) != 1 || len(resp.Choices[0].Message.ToolCalls) != 0 {
		return result, 0, reason
	}
	var raw string
	if json.Unmarshal(resp.Choices[0].Message.Content, &raw) != nil || len(raw) > 1024 {
		return result, 0, reason
	}
	raw = strings.TrimSpace(raw)
	raw = strings.TrimSpace(strings.TrimSuffix(strings.TrimPrefix(strings.TrimPrefix(raw, "\x60\x60\x60json"), "\x60\x60\x60"), "\x60\x60\x60"))
	var obj map[string]json.RawMessage
	if json.Unmarshal([]byte(raw), &obj) != nil || len(obj) != 3 || json.Unmarshal([]byte(raw), &result) != nil {
		return result, 0, reason
	}
	n := len(j.sample.Actions)
	if result.Kind != j.sample.GoalClass || result.Proof != n || result.Useful < 1 || result.Useful >= n {
		return result, 0, reason
	}
	use := j.sample.Actions[result.Useful-1]
	if result.Kind == "general_avoidance" {
		if result.Useful != n-3 || use.Type != "tap" {
			return result, 0, reason
		}
	} else {
		switch use.Type {
		case "open_app", "tap", "scroll", "back", "observe":
		default:
			return result, 0, reason
		}
	}
	return result, max(0, resp.Usage.Total), nil
}

func (s planSample) render(lesson planLesson) string {
	if lesson.Kind != s.GoalClass || lesson.Proof != len(s.Actions) || lesson.Useful < 1 || lesson.Useful >= len(s.Actions) {
		return ""
	}
	x := s.Actions[lesson.Useful-1]
	if s.GoalClass == "general_avoidance" {
		if lesson.Useful != len(s.Actions)-3 || x.Type != "tap" || x.Target == "" {
			return ""
		}
		return "上次在相同页面的 " + x.Target + " 附近出现了往返循环。现场不符则放弃参考，不要重复同一路径或绕过人工确认。"
	}
	h := "先观察任务指定应用的实时入口。"
	if x.Before != "" && x.Target != "" && x.Type == "tap" {
		h += "历史中 " + x.Before + " 所在页面的 " + x.Target + " 是导航线索。"
	} else if x.After != "" {
		h += "历史导航经过 " + x.After + " 所在页面。"
	}
	h += "仅在当前任务和实时界面一致时参考；重新绑定本次参数，禁止重放历史操作。末页 " + s.Anchor + " 只供独立复核，不是完成证明。"
	return h
}

func (c *controlPlane) optimizePlanV2(ctx context.Context) error {
	if c.upstream == nil || c.upstream.inCooldown() {
		return nil
	}
	j, err := c.nextPlanSample(ctx)
	if err != nil || j == nil {
		return err
	}
	limited, cancel := context.WithTimeout(ctx, 30*time.Second)
	lesson, tokens, err := c.planSecondReview(limited, j)
	cancel()
	cause := "PLANNER_UNCONFIRMED"
	if err == nil {
		cause = "DERIVATIVE_NOT_PERSISTED"
		err = c.commitPlanLesson(ctx, j, lesson, tokens)
	}
	if err != nil {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		// Pause/withdrawal/authority drift does not consume retries.
		_, err = c.store.db.ExecContext(ctx, `UPDATE control_plan_learning_jobs
		 SET attempts=attempts+1,status=CASE WHEN attempts>=2 THEN 'failed' ELSE 'pending' END,
		  cause=?,retry_at=unixepoch()+60*(1<<attempts)
		 WHERE task_id=? AND receipt_id=? AND status='pending' AND attempts=?
		 AND EXISTS(SELECT 1 FROM control_plan_learning_live l WHERE l.receipt_id=?)
		 AND `+planLearningEnabled, cause, j.task, j.receipt, j.attempts, j.receipt)
		return err
	}
	return nil
}

type planLessonPayload struct {
	optimizationCandidate
	Entry           string     `json:"entry_anchor"`
	TraceHash       string     `json:"trace_hash"`
	Risk            string     `json:"risk"`
	Lesson          planLesson `json:"review"`
	PlannerTokens   int        `json:"review_tokens"`
	PlannerRevision string     `json:"review_model_digest"`
}

func (c *controlPlane) commitPlanLesson(ctx context.Context, j *planLearningJob, lesson planLesson, tokens int) error {
	tx, e := c.store.db.BeginTx(ctx, nil)
	if e != nil {
		return e
	}
	defer tx.Rollback()
	if !j.current(ctx, tx) {
		return nil
	}
	s := j.sample
	cand := optimizationCandidate{ID: "cand_" + secret()[:24], Workflow: generalID, Version: 2, Kind: s.GoalClass, Package: j.pkg,
		AppVersion: j.version, Code: s.Reason, TaskKey: j.key, Tenant: j.tenant, PageAnchor: s.Anchor, Status: "candidate", Hint: s.render(lesson)}
	if !reviewedHint(cand.Hint) || scrubUpload(cand.Hint) != cand.Hint {
		return errors.New("invalid private plan advice")
	}
	if cand.Kind == "workflow_proposal" {
		cand.Anchors = []string{s.Anchor}
	}
	payload, e := json.Marshal(planLessonPayload{cand, s.Entry, j.traceHash, s.Risk, lesson, tokens, digest(defaults3A.Planner)})
	if e != nil {
		return e
	}
	now := c.now().Unix()
	if _, e = tx.ExecContext(ctx, `INSERT INTO control_candidates
	  (id,workflow_id,base_version,kind,payload,signature,status,created_at,source_task,tenant_id,task_key,app_package,page_anchor)
	   VALUES(?,'general_explore',2,?,?,?,'candidate',?,?,?,?,?,?)`, cand.ID, cand.Kind, string(payload),
		digest(string(payload)), now, j.task, j.tenant, j.key, j.pkg, cand.PageAnchor); e != nil {
		return e
	}
	if cand.Kind == "workflow_proposal" {
		version, err := nextAssetVersion(ctx, tx, "golden_trajectories", "workflow_id=? AND app_package=? AND page_anchor=?", generalID, j.pkg, s.Entry)
		if err != nil {
			return err
		}
		// No parameter text, list of gestures or executable workflow. The
		// start reference and confirmed terminal resource have distinct roles.
		meta, _ := json.Marshal(map[string]any{"protocol": "native_plan_v2", "entry_anchor": s.Entry, "verified_result_anchor": s.Anchor,
			"target_app_version": j.version, "hint": cand.Hint, "kind": cand.Kind, "candidate_hash": digest(string(payload))})
		if _, e = tx.ExecContext(ctx, `INSERT INTO golden_trajectories
		 (id,workflow_id,app_package,page_anchor,version,status,trajectory_json,source_cand_id,tenant_id,task_key)
		 VALUES(?,'general_explore',?,?,?,'candidate',?,?,?,?)`, "gt_"+secret()[:24], j.pkg, s.Entry, version, string(meta), cand.ID, j.tenant, j.key); e != nil {
			return e
		}
	}
	res, e := tx.ExecContext(ctx, `INSERT INTO control_knowledge_lineage
	  (candidate_id,receipt_id,feedback_at,report_hash,candidate_hash,created_at,expires_at)
	  SELECT ?,receipt_id,?,?,?,?,expires_at FROM control_plan_learning_live
	  WHERE receipt_id=? AND task_id=? AND purpose='distill' AND issued_at<=? AND expires_at>?`,
		cand.ID, j.feedbackAt, j.reportHash, digest(string(payload)), now, j.receipt, j.task, now, now)
	if e != nil {
		return e
	}
	if n, e := res.RowsAffected(); e != nil || n != 1 {
		return errKnowledgeDecisionDenied
	}
	res, e = tx.ExecContext(ctx, `UPDATE control_plan_learning_jobs SET status='distilled',cause=''
	   WHERE task_id=? AND receipt_id=? AND status='pending'`, j.task, j.receipt)
	if e != nil {
		return e
	}
	if n, e := res.RowsAffected(); e != nil || n != 1 {
		return errKnowledgeDecisionDenied
	}
	return tx.Commit()
}
