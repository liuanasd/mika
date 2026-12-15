package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"regexp"
	"slices"
	"strings"
)

// No raw historical frames. Only task-private, selected non-input observations
// can be recalled; they are never control references or final evidence.
// All accepted receipts live in the append-only ledger. The live JSON trace
// and model view stay bounded as the number of stages grows.
type planV2WorkingView struct {
	Revision int            `json:"goal_revision_id"`
	Stage    int            `json:"stage"`
	Stages   []planV2Stage  `json:"prior_stages,omitempty"`
	Facts    []planV2Fact   `json:"prior_observations,omitempty"`
	Branches []planV2Branch `json:"goal_branches,omitempty"`
}

type planV2Fact struct {
	Kind    string `json:"kind"`
	Package string `json:"package,omitempty"`
	Text    string `json:"value"`
	First   int    `json:"first_step,omitempty"`
	Last    int    `json:"last_step,omitempty"`
	Reads   int    `json:"seen_steps,omitempty"`
}

type planV2Stage struct {
	From    int            `json:"from"`
	Through int            `json:"through"`
	Actions map[string]int `json:"actions"`
	Changes int            `json:"applied"`
	Stalls  int            `json:"unchanged,omitempty"`
	Visited []string       `json:"visited,omitempty"`
}

// Derived from verified handset receipts, never model self-report. Entering
// a branch is not goal completion. Revisions are parents; navigation creates
// evidence-linked child branches, a backtrack closes only that branch.
type planV2Branch struct {
	Revision int    `json:"revision"`
	Entry    int    `json:"entry_step"`
	Parent   int    `json:"parent_step,omitempty"`
	Package  string `json:"package"`
	Anchor   string `json:"anchor,omitempty"`
	State    string `json:"outcome"`
}

func (g *planV2GoalTree) trackBranch(revision int, s planV2TraceStep) {
	if s.ActionType == "finish" || s.ActionType == "fail" {
		return
	}
	if s.Result == "NO_CHANGE" {
		g.Branches = append(g.Branches, planV2Branch{revision, s.Number, g.Active, s.AppPackage, s.TargetResource, "no_change"})
	} else if s.Result == "APPLIED" {
		switch s.ActionType {
		case "back":
			for i := len(g.Branches) - 1; i >= 0; i-- {
				v := &g.Branches[i]
				if v.Entry == g.Active {
					v.State = "returned"
					g.Active = v.Parent
					break
				}
			}
		case "tap", "open_app", "long_press":
			if s.ActionType == "open_app" {
				g.Active = 0
			}
			g.Branches = append(g.Branches, planV2Branch{revision, s.Number, g.Active, s.AppPackage, s.PageAnchor, "visited"})
			g.Active = s.Number
		}
	}
	if n := len(g.Branches); n > 8 {
		g.Branches = g.Branches[n-8:]
	}
}

func (c *controlPlane) observePlanV2Foreground(in *planV2Input, t *planV2Trace) error {
	t.AppPackage = in.Package
	t.AppVersion = in.Version
	t.PageAnchor = in.anchor()
	t.SigningDigest = ""
	if a, ok := in.foregroundApp(); ok {
		if _, listed := in.app(in.Package); !listed {
			// A linked window is an observation, not a launch grant.
			pin := c.planV2MAC("linked", in.TaskID, a.Package, a.Signer, a.Version)
			if seen, ok := t.LinkedPins[a.Package]; ok && seen != pin || !ok && len(t.LinkedPins) >= 64 {
				return errPlanV2Stale
			}
			if t.LinkedPins == nil {
				t.LinkedPins = make(map[string]string)
			}
			t.LinkedPins[a.Package] = pin
			t.LearningAllowed, t.ReuseAllowed, t.ExternalSeedEligible = false, false, false
			t.disableAnonymousExperience()
			t.LearningEpoch = 0
		}
		t.SigningDigest = a.Signer
	} else if !planV2Dashboard(in.Package) {
		return errPlanV2Stale
	}
	return nil
}

func planV2HoldMayResume(reason string, p planV2Pending) bool {
	// A spent edit with no authenticated outcome is never a user-resumable
	// navigation. Do not convert prohibitions into approval prompts.
	if p.Checked && (p.Action == "tap" || p.Action == "input_text" || p.Action == "long_press") {
		return false
	}
	switch reason {
	case "NO_PROGRESS":
		return p.CycleStop && p.Action == "fail" && !p.Checked
	case "STALL_NEED_HUMAN", "NEED_HUMAN", "EXPLORE_BUDGET_EXHAUSTED", "LOW_CONFIDENCE_NEED_HUMAN", "EXPLORE_WRITE_GUARD":
		return true
	case "NO_SAFE_SURFACE", "PROTECTED_SCREEN", "STOP_PRIVATE_SURFACE", "PROTECTED_TARGET", "FINANCIAL_ACTION", "WINDOW_TRANSITION",
		"HUMAN_REQUIRED", "NATIVE_HOLD", "NO_PATH", "AUTHENTICATION", "CAPTCHA", "SENSITIVE_PAGE", "RISK_CONTROL":
		return true
	}
	return false
}

func (run *planV2Run) planV2RecentGuards(ctx context.Context, tx *sql.Tx) ([]planV2Audit, error) {
	rows, err := tx.QueryContext(ctx, `SELECT guard_json FROM control_plan_v2_guards WHERE task_id=? ORDER BY step_no DESC LIMIT 8`, run.Trace.TaskID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var result []planV2Audit
	for rows.Next() {
		var raw []byte
		if err = rows.Scan(&raw); err != nil {
			return nil, err
		}
		var g planV2Audit
		if err = json.Unmarshal(raw, &g); err != nil {
			return nil, err
		}
		result = append(result, g)
	}
	slices.Reverse(result)
	return result, rows.Err()
}

func (run *planV2Run) recordPlanV2Receipt(ctx context.Context, tx *sql.Tx) error {
	t := &run.Trace
	s := t.Steps[len(t.Steps)-1]
	b, err := json.Marshal(s)
	if err != nil {
		return err
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO control_plan_v2_ledger(task_id,step_no,goal_revision_id,action_id,receipt_json) VALUES(?,?,?,?,?)`, t.TaskID, s.Number, t.Revision, s.EvidenceID, string(b))
	if err != nil {
		return err
	}
	run.Session.Tree.trackBranch(t.Revision, s)
	if s.Number%planV2StageLength == 0 {
		if len(t.Steps) < planV2StageLength {
			return errPlanV2Stale
		}
		stage := planV2Stage{From: s.Number - planV2StageLength + 1, Through: s.Number, Actions: map[string]int{}}
		for _, step := range t.Steps[len(t.Steps)-planV2StageLength:] {
			stage.Actions[step.ActionType]++
			if step.Result == "NO_CHANGE" {
				stage.Stalls++
			}
			if step.Result == "APPLIED" {
				stage.Changes++
			}
			if step.AppPackage != "" && !slices.Contains(stage.Visited, step.AppPackage) && len(stage.Visited) < 3 {
				stage.Visited = append(stage.Visited, step.AppPackage)
			}
		}
		summary, _ := json.Marshal(stage)
		_, err = tx.ExecContext(ctx, `INSERT INTO control_plan_v2_stages(task_id,through_step,goal_revision_id,summary_json) VALUES(?,?,?,?)`, t.TaskID, s.Number, t.Revision, string(summary))
		if err != nil {
			return err
		}
	}
	// Keep full 1..30 eligibility for the existing private learner. The
	// append-only receipts remain inspectable even after the hot slice rolls.
	if len(t.Steps) > planV2MaxSteps {
		n := len(t.Steps) - planV2StageLength
		t.Steps = slices.Clone(t.Steps[n:])
		t.ArchivedSteps += n
	}
	return nil
}

var planV2PrivateFact = regexp.MustCompile(`(?i)(?:@|://|https?\b|www\.|[0-9]{5,}|[A-Za-z0-9_-]{20,}|姓名|地址|住址|联系人|电话|账号|帐户|账户|邮箱|邮件|聊天|消息|短信|验证码|口令|密钥|私钥|证件|身份证|token|password|credential|account|e[-_ ]?mail|contact|message|address|secret|api[-_ ]?key|bearer)`)

func (c *controlPlane) recordPlanV2Fact(ctx context.Context, tx *sql.Tx, run *planV2Run, f planV2Fact) error {
	t := run.Trace
	key := c.planV2MAC("private-fact-v1", t.TenantID, t.DeviceID, t.TaskID, f)
	payload, err := c.sealPlanV2Memory(t, "fact", key, f)
	if err != nil {
		return err
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO control_plan_v2_facts(task_id,fact_mac,first_step,last_step,seen,evidence) VALUES(?,?,?,?,1,?)
 ON CONFLICT(task_id,fact_mac) DO UPDATE SET seen=seen+1,last_step=excluded.last_step WHERE last_step<excluded.last_step`, t.TaskID, key, run.Step, run.Step, payload)
	return err
}

type planV2WebMemoryProvider interface{ planV2WebMemory() []string }

func planV2CurrentWeb(t *planV2Trace) []string {
	if p, ok := any(t).(planV2WebMemoryProvider); ok {
		return p.planV2WebMemory()
	}
	return nil
}
func (c *controlPlane) retainPlanV2Web(ctx context.Context, tx *sql.Tx, run *planV2Run) error {
	if err := c.saveResearchProgress(ctx, tx, run); err != nil {
		return err
	}
	for _, hint := range planV2CurrentWeb(&run.Trace) {
		if hint == "" || !planV2Public(hint, 160) || planV2Protected.MatchString(hint) {
			continue
		}
		if err := c.recordPlanV2Fact(ctx, tx, run, planV2Fact{Kind: "public_web_hint", Text: hint}); err != nil {
			return err
		}
	}
	return nil
}

func (c *controlPlane) planV2WorkingContext(ctx context.Context, tx *sql.Tx, in *planV2Input, run *planV2Run) error {
	t := &run.Trace
	view := &planV2WorkingView{Revision: t.Revision, Stage: 1 + (in.Step-1)/planV2StageLength}
	branches := run.Session.Tree.Branches
	view.Branches = branches[max(0, len(branches)-3):]
	// Retrieve short bounded projections only; no scan or decryption of a full
	// trajectory. Keep early findings available as well as the latest changes.
	if in.Step > 1 {
		rows, err := tx.QueryContext(ctx, `SELECT summary_json FROM control_plan_v2_stages WHERE task_id=? ORDER BY through_step DESC LIMIT 2`, in.TaskID)
		if err != nil {
			return err
		}
		for rows.Next() {
			var b []byte
			var stage planV2Stage
			if err = rows.Scan(&b); err != nil {
				rows.Close()
				return err
			}
			if err = json.Unmarshal(b, &stage); err != nil {
				rows.Close()
				return err
			}
			view.Stages = append(view.Stages, stage)
		}
		rows.Close()
		if err = rows.Err(); err != nil {
			return err
		}
		if err = c.projectPlanV2Facts(ctx, tx, run, view); err != nil {
			return err
		}
	}
	in.working = view
	// A replan can capture a different screen, but the same step cannot
	// manufacture a second corroboration. Keep patient task storage bounded.
	if in.visual() || planV2Dashboard(in.Package) || run.Session.Replans > 0 {
		return nil
	}
	var offer []planV2Node
	for _, n := range in.Controls {
		txt := strings.TrimSpace(n.Text)
		if n.Editable || !n.canProve() || txt == "" || !planV2Public(txt, 80) || planV2PrivateFact.MatchString(txt+" "+n.Resource) ||
			planV2Protected.MatchString(txt) || strings.ContainsAny(txt, "\r\n\t") {
			continue
		}
		offer = append(offer, n)
	}
	goal := normalizeAlias(run.Session.Tree.merged())
	for _, n := range planV2Select(offer, 5, func(n planV2Node) int {
		rank := 0
		if !n.Clickable {
			rank++
		}
		if n.Checked != nil {
			rank++
		}
		if s := normalizeAlias(n.Text); s != "" && strings.Contains(goal, s) {
			rank += 3
		}
		if strings.ContainsAny(n.Text, "0123456789") {
			rank += 2
		}
		return rank
	}) {
		value := strings.TrimSpace(n.Text)
		if n.Checked != nil {
			if *n.Checked {
				value += " (+)"
			} else {
				value += " (-)"
			}
		}
		if err := c.recordPlanV2Fact(ctx, tx, run, planV2Fact{Kind: "observed", Package: in.Package, Text: value}); err != nil {
			return err
		}
	}
	return nil
}

func (c *controlPlane) projectPlanV2Facts(ctx context.Context, tx *sql.Tx, run *planV2Run, view *planV2WorkingView) error {
	t, step := &run.Trace, run.Step
	rows, err := tx.QueryContext(ctx, `WITH recent AS (
  SELECT fact_mac,first_step,last_step,seen,evidence FROM control_plan_v2_facts
   WHERE task_id=? AND last_step<? ORDER BY last_step DESC,first_step LIMIT 10
 ),firsts AS (
  SELECT fact_mac,first_step,last_step,seen,evidence FROM control_plan_v2_facts
   WHERE task_id=? AND last_step<? ORDER BY first_step LIMIT 4
 )
 SELECT * FROM recent UNION ALL SELECT * FROM firsts`, t.TaskID, step, t.TaskID, step)
	if err != nil {
		return err
	}
	defer rows.Close()
	seen := map[string]bool{}
	for rows.Next() {
		var key string
		var first, last, reads int
		var raw []byte
		if err = rows.Scan(&key, &first, &last, &reads, &raw); err != nil {
			return err
		}
		if seen[key] {
			continue
		}
		seen[key] = true
		var f planV2Fact
		if err = c.openPlanV2Memory(*t, "fact", key, raw, &f); err != nil {
			return err
		}
		// The bounded web projection is rebuilt later, after reading the
		// live backend and goal revision. An old fact must not smuggle
		// stale public labels around that projection or its byte cap.
		if f.Kind == "public_web_hint" {
			continue
		}
		f.First, f.Last, f.Reads = first, last, reads
		view.Facts = append(view.Facts, f)
	}
	return rows.Err()
}
