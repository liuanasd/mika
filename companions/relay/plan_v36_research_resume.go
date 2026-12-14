package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"slices"
	"strings"
	"time"
)

// These are research ceilings only, not user quotas or a lifetime for
// ordinary phone tasks. Never expand the 35s, three POST or four GET limits.
func researchLimits() FourTierBudget {
	return FourTierBudget{UserTaskMaxTokens: 65536, ResearchPhaseMaxTokens: 32768, StepMaxTokens: 16384, RequestTimeout: 10 * time.Second}
}

const researchYield = "RESEARCH_STEP_BUDGET_YIELDED"

// Only an outstanding C09 continuation belongs here. Task IDs are globally
// unique. Retire this namespace on STOP, protected hold, revocation or expiry.
const researchCleanupSchema = `
CREATE TRIGGER IF NOT EXISTS c09_research_terminal AFTER UPDATE OF status ON control_tasks
WHEN NEW.status <> 'RUNNING'
BEGIN DELETE FROM control_research_state WHERE user_task_id=NEW.id AND status='RESEARCH_STEP_BUDGET_YIELDED' AND length(phase_id)=68 AND phase_id GLOB 'c09_*'; END;
CREATE TRIGGER IF NOT EXISTS c09_research_invalid AFTER UPDATE OF invalidated ON control_plan_v2
WHEN NEW.invalidated <> 0
BEGIN DELETE FROM control_research_state WHERE user_task_id=NEW.task_id AND status='RESEARCH_STEP_BUDGET_YIELDED' AND length(phase_id)=68 AND phase_id GLOB 'c09_*'; END;
`

type researchProgress struct {
	Status        string `json:"status,omitempty"`
	Phase         string `json:"phase,omitempty"`
	Reported      int    `json:"reported,omitempty"`
	Charge        int    `json:"charged,omitempty"`
	ResumeStep    int    `json:"resume_step,omitempty"`
	ResumeGETs    int    `json:"resume_gets,omitempty"`
	ResumeSources int    `json:"resume_sources,omitempty"`
	ReviewRoute   string `json:"review_route,omitempty"`
	Origin        string `json:"origin,omitempty"`
	stepCharge    int    // request-local, not carried into the next authenticated step
}

func researchCallCost(request modelRequest, response modelResponse) *planV2Call {
	cost := request.planV2CallMetadata()
	if n := response.Usage.Total; n > 0 && n <= 1<<24 {
		cost.Tokens = n
	}
	return &cost
}

func (p *researchProgress) charge(call planV2Call) {
	n := call.Tokens
	if n > 0 {
		p.Reported += n
	} else {
		// A reservation, never reported as measured usage. Provider usage is
		// optional. Charge bounded request bytes + maximum reply in its absence.
		n = call.SystemBytes + call.ContextBytes + max(0, call.Cap) + 96
		if call.Route == "vision" {
			n += 1536
		}
	}
	p.Charge += n
	p.stepCharge += n
}

func researchRemaining(t *planV2Trace) (task, phase int) {
	limits := researchLimits()
	task, phase = limits.UserTaskMaxTokens, limits.ResearchPhaseMaxTokens
	for _, hit := range t.Web {
		if report := hit.Research; report != nil && report.Progress != nil {
			task -= report.Progress.Charge
			if hit.Revision == t.Revision {
				phase -= report.Progress.Charge
			}
		}
	}
	return task, phase
}

func (p *researchProgress) exhausted(t *planV2Trace) bool {
	task, phase := researchRemaining(t)
	if task <= 0 {
		p.Status = "RESEARCH_TASK_BUDGET_EXHAUSTED"
	} else if phase <= 0 {
		p.Status = "RESEARCH_PHASE_BUDGET_EXHAUSTED"
	} else {
		return false
	}
	return true
}

func (r *planV36Research) reserveReview(t *planV2Trace, parent modelRequest, selection *modelRequest, checks []publicCheck) bool {
	p := r.Progress
	task, phase := researchRemaining(t)
	input := planV2InputTokens(selection.Messages)
	if min(task, phase) < input+128 {
		p.Status = "RESEARCH_PHASE_BUDGET_EXHAUSTED"
		if task < phase {
			p.Status = "RESEARCH_TASK_BUDGET_EXHAUSTED"
		}
		r.Verification = "review_budget_unavailable"
		return false
	}
	available := researchLimits().StepMaxTokens - p.stepCharge
	if available < input+128 {
		r.deferReview(parent, checks)
		return false
	}
	selection.MaxTokens = min(selection.MaxTokens, min(task, phase, available)-input)
	return true
}

func (r *planV36Research) deferReview(parent modelRequest, checks []publicCheck) {
	r.Progress.ReviewRoute, r.Progress.Origin = researchIdentity(parent.Model), parent.researchOrigin
	r.Verification = "review_deferred"
	r.pending = checks[:min(2, len(checks))]
}

type savedPublicCheck struct {
	Topic     string `json:"topic"`
	Platform  string `json:"platform,omitempty"`
	App       string `json:"app,omitempty"`
	Issue     string `json:"issue,omitempty"`
	Publisher bool   `json:"publisher,omitempty"`
}

func (c *controlPlane) researchPhase(t *planV2Trace, hit planV2WebEvidence, slots string) string {
	p := hit.Research.Progress
	return "c09_" + c.planV2MAC("research-progress", t.TenantID, t.DeviceID, t.TaskID, t.Revision, hit.Step, t.webConfig.backend, t.webConfig.endpoint, p.ReviewRoute, p.Origin, p.Reported, p.Charge, slots)
}

func (c *controlPlane) yieldPublicResearch(ctx context.Context, in *planV2Input, run *planV2Run, start int) bool {
	t := &run.Trace
	if run.Session == nil || start >= len(t.Web) || len(t.Web) >= planV2WebLimit ||
		!slices.Contains(in.Capabilities, "observe") || ctx.Err() != nil {
		return false
	}
	hit := t.Web[start]
	r := hit.Research
	if r == nil || r.Progress == nil || len(r.pending) == 0 || r.Progress.exhausted(t) {
		return false
	}
	r.Progress.Status = researchYield
	planV2Signal{"深度探索", "本步查证已达预算，下一步继续核对公开资料。", ""}.emit(ctx)
	return true
}

// Called in the same currentPlanV2-guarded transaction as issuing observe.
// Persist only closed public vocabulary, canonical UI labels and hashes.
func (c *controlPlane) saveResearchProgress(ctx context.Context, tx *sql.Tx, run *planV2Run) error {
	t := &run.Trace
	for i, hit := range t.Web {
		r := hit.Research
		if r == nil || r.Progress == nil {
			continue
		}
		p := r.Progress
		if p.Phase != "" && hit.Step < run.Step {
			if _, err := tx.ExecContext(ctx, "DELETE FROM control_research_state WHERE user_task_id=? AND phase_id=? AND status='RESEARCH_STEP_BUDGET_YIELDED' AND length(phase_id)=68 AND phase_id GLOB 'c09_*'", t.TaskID, p.Phase); err != nil {
				return err
			}
			p.Phase, p.ReviewRoute, p.Origin = "", "", ""
			if p.Status == researchYield {
				p.Status = "resume_skipped"
			}
			continue
		}
		if hit.Step != run.Step || p.Status != researchYield || len(r.pending) == 0 {
			continue
		}
		var slots []savedPublicCheck
		for _, next := range r.pending {
			if next.q.terms() == "" || len(slots) >= 2 {
				return errPlanV2Stale
			}
			slots = append(slots, savedPublicCheck{next.q.topic, next.q.platform, next.q.app, next.q.issue, next.publisher})
		}
		raw, _ := json.Marshal(slots)
		labels, hashes := []string{}, []string{}
		for _, e := range t.Web[i:] {
			if e.Step != hit.Step || !e.current(t) {
				continue
			}
			if visible := e.publicLabels(); len(visible) > 0 {
				labels = append(labels, visible...)
				hashes = append(hashes, e.SourceSHA256)
			}
		}
		findings, _ := json.Marshal(labels)
		citations, _ := json.Marshal(hashes)
		p.Phase = c.researchPhase(t, hit, string(raw))
		if _, err := tx.ExecContext(ctx, `INSERT INTO control_research_state
            (user_task_id,phase_id,status,subgoals_json,findings_json,citations_json,tokens_used,updated_at)
            VALUES(?,?,?,?,?,?,?,?)`, t.TaskID, p.Phase, researchYield, string(raw), string(findings), string(citations), p.Reported, c.now().Unix()); err != nil {
			return err
		}
	}
	return nil
}

// Wait only for the short local inter-group pace. A provider throttle,
// competing task, context cancellation or stale device authority wins.
func (s *planV2WebSource) reserveContinuation(ctx context.Context) bool {
	s.mu.Lock()
	delay := time.Until(s.next)
	busy := s.busy
	s.mu.Unlock()
	if busy || delay > 2*time.Second {
		return false
	}
	if delay > 0 {
		timer := time.NewTimer(delay)
		defer timer.Stop()
		select {
		case <-ctx.Done():
			return false
		case <-timer.C:
		}
	}
	return s.reserve()
}

// At most one continuation, on a fresh authenticated observation. No
// background worker, raw URL, previous model prompt, executable action or
// previous screenshot can be restored from the M04 row.
func (c *controlPlane) resumePublicResearch(ctx context.Context, cutoff time.Time, fence *stepKnowledgeFence, in *planV2Input, run *planV2Run, parent modelRequest) bool {
	t, s := &run.Trace, c.upstream.web
	if run.Session == nil || s == nil || len(t.Web) == 0 || in.Receipt == nil || in.Receipt.Result != "APPLIED" ||
		in.RevisionNote != "" || in.ResumeHeld || t.Guarded || t.Unresolved != 0 || !t.webOffered || planV2NoWeb.MatchString(run.Session.Tree.merged()) {
		return false
	}
	for index, hit := range t.Web {
		r := hit.Research
		if hit.Step+1 != in.Step || !hit.current(t) || r == nil || r.Progress == nil || r.Progress.Status != researchYield {
			continue
		}
		p := r.Progress
		p.Status, p.ResumeStep = "resume_unavailable", in.Step
		var slots []savedPublicCheck
		var raw string
		if !strings.HasPrefix(p.Phase, "c09_") || p.exhausted(t) {
			return true
		}
		err := c.store.db.QueryRowContext(ctx, `SELECT subgoals_json FROM control_research_state m
            JOIN control_tasks t ON t.id=m.user_task_id
            JOIN control_plan_v2 v ON v.task_id=t.id
            WHERE m.user_task_id=? AND m.phase_id=? AND m.status=? AND length(m.subgoals_json)<=1024 AND t.tenant_id=? AND t.device_id=?
            AND t.status='RUNNING' AND v.invalidated=0`, t.TaskID, p.Phase, researchYield, t.TenantID, t.DeviceID).Scan(&raw)
		if err != nil || c.researchPhase(t, hit, raw) != p.Phase || json.Unmarshal([]byte(raw), &slots) != nil || len(slots) < 1 || len(slots) > 2 {
			return true
		}
		var selected []publicCheck
		for _, slot := range slots {
			q := planV2TechQuery{topic: slot.Topic, app: slot.App, platform: slot.Platform, issue: slot.Issue}
			if q.terms() == "" {
				return true
			}
			selected = append(selected, publicCheck{q, slot.Publisher})
		}
		if !s.reserveContinuation(ctx) {
			return true
		}
		var cooldown time.Duration
		defer func() { s.release(cooldown) }()
		fence.web.restore(in.Step, t.Web)
		rankEnd, checkEnd := researchDeadlines(time.Now(), cutoff)
		if time.Until(checkEnd) < time.Second || s.config() != t.webConfig {
			return true
		}
		if p.ReviewRoute != "" {
			parent.Model = ""
			for _, profile := range append(slices.Clone(parent.routes.visual), parent.routes.primary, parent.routes.backup) {
				if researchIdentity(profile.name) == p.ReviewRoute {
					parent.Model = profile.name
					break
				}
			}
			if parent.Model == "" || time.Until(rankEnd) < 1500*time.Millisecond || c.upstream.inCooldown() {
				return true
			}
			parent.researchOrigin = p.Origin
			selected, _ = c.upstream.selectPublicChecks(ctx, rankEnd, t, parent, hit, selected, r)
			if p.exhausted(t) || len(selected) == 0 || shouldSaveAndYieldStep(p.stepCharge, researchLimits().StepMaxTokens) {
				return true
			}
		}
		start := len(t.Web)
		for _, next := range selected {
			if len(t.Web) >= planV2WebLimit || ctx.Err() != nil || fence.web.exhausted() || time.Until(checkEnd) < time.Second ||
				time.Now().Before(s.stackReady) || cooldown > 0 || t.webConfig != s.config() {
				break
			}
			cooldown = s.lookupOne(ctx, checkEnd, fence, t, in.Step, next.q, next.publisher)
		}
		p.ResumeGETs = fence.web.snapshot().used
		if len(t.Web) > start {
			var combined planV36Research
			mergePublicChecks(t.Web[index:], &combined)
			p.ResumeSources, r.Shared = combined.Sources, combined.Shared
			p.Status = "resumed"
			for _, e := range t.Web[start:] {
				if len(e.publicLabels()) == 0 {
					p.Status = "resumed_with_gap"
				}
			}
		}
		return true
	}
	return false
}
