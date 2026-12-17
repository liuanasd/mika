package main

import (
	"context"
	"database/sql"
	"errors"
	"net/http"
	"slices"
	"strings"
	"time"
)

// These fields live inside the existing task ledger. They carry no capability,
// provider session, raw input, image, generated text, app inventory or credentials.
// A retry rotates ONLY an unissued reservation. Each logical step continues to
// have exactly one control_steps row and at most one executable proposal.
const planV2ResumeLimit = 2

type planV2Checkpoint struct {
	Observation        string
	StartedAt, ReadyAt int64  // UTC milliseconds; never extend the original lease
	Cause              string `json:",omitempty"`
}

type planV2Call struct {
	DecisionAdmission string `json:"decision_admission,omitempty"` // closed class, never model text
	SummaryAdmission  string `json:"summary_admission,omitempty"`  // fixed class on validated native decisions only
	SystemBytes       int    `json:"system_json_bytes,omitempty"`
	ContextBytes      int    `json:"context_json_bytes,omitempty"`
	WebContextBytes   int    `json:"web_context_bytes,omitempty"`
	ReasoningEffort   string `json:"reasoning_effort,omitempty"`
	Prompt            *int   `json:"prompt_tokens,omitempty"`

	Step       int    `json:"step,omitempty"`
	Route      string `json:"route,omitempty"`
	Compact    uint8  `json:"compact,omitempty"`
	Cap        int    `json:"output_cap,omitempty"`
	Finish     string `json:"finish_reason,omitempty"`
	Output     string `json:"output,omitempty"`
	Completion *int   `json:"completion_tokens,omitempty"`
	Reasoning  *int   `json:"reasoning_tokens,omitempty"`
	Millis     int64  `json:"ms"`
	Status     int    `json:"http"`             // zero means no HTTP reply
	Tokens     int    `json:"tokens,omitempty"` // missing provider usage != zero
	Overflow   bool   `json:"overflow,omitempty"`
	Fast       bool   `json:"fast,omitempty"` // alternate logical route, not provider identity
}

type planV2Metrics struct {
	PageCycleHints              int `json:",omitempty"` // observations with a repeated two/three-page suffix
	PageCycleStops              int `json:",omitempty"` // authenticated holds, not merely suggested stops
	PublicSummaryMissing        int `json:",omitempty"`
	PublicSummaryFiltered       int `json:",omitempty"`
	PublicSummaryAccepted       int `json:",omitempty"` // presentation admission, not a delivery receipt
	RefCorrections              int `json:",omitempty"` // actual outbound correction calls, not model text
	ReplyCorrections            int `json:",omitempty"` // format / empty-output recovery calls
	Version, Attempts, Settled  int
	Outages, Resumes, Replanned int
	Incomplete                  bool         `json:",omitempty"`
	Calls                       []planV2Call `json:",omitempty"`
}

type planV2MeterKey struct{}

// Gateway invokes this once per actual outbound call, including failures,
// never for a cooldown, internal rejection or cache hit. V2 calls for a
// reservation are synchronous and sequential; no process-global map.
func recordPlanV2Call(ctx context.Context, elapsed time.Duration, detail planV2Call) {
	m, _ := ctx.Value(planV2MeterKey{}).(*planV2Metrics)
	if m == nil {
		return
	}
	if len(m.Calls) >= planV2MaxCalls*(planV2MaxSteps+planV2ResumeLimit) {
		m.Incomplete = true
		return
	}
	if detail.Tokens < 0 || detail.Tokens > 1<<30 {
		detail.Tokens = 0
	}
	detail.Millis = max(int64(0), elapsed.Milliseconds())
	m.Calls = append(m.Calls, detail)
}

func (run *planV2Run) planV2Live(now time.Time) bool {
	return run.planV2LeaseLive(now) && (run.Trace.Revision == 1 || run.Session != nil) &&
		run.Trace.State == stateRunning && run.Trace.Unresolved == 0 && !run.Trace.Guarded
}

// Scoped device binding and goal/app pins are verified separately. A new
// frame ID is mandatory, but not evidence of equivalent controls by itself.
func (c *controlPlane) planV2Observation(in *planV2Input) string {
	if in.Foreground != nil {
		return c.planV2MAC("linked-checkpoint", in.TaskID, in.Step, in.Package, in.Version, in.Controls, in.Capabilities, in.Receipt, in.Foreground)
	}
	return c.planV2MAC("checkpoint", in.TaskID, in.Step, in.Package, in.Version, in.Controls, in.Capabilities, in.Receipt)
}

// Compare the observed screens, not the claimed effect of the last action.
// Android can reorder nodes and regenerate both refs and child paths on a
// redraw. Keep multiplicity and every semantic field (including Checked).
// Never reorder the live controls or weaken proof/checkpoint comparisons.
// planV2ControlsLackSemanticText returns true for empty control trees OR legacy
// placeholder-only frames (e.g. a single synthetic VisualIcon box with empty text/resource)
// so Canvas/game frames ALWAYS incorporate the real JPEG digest into PageMAC.
func planV2ControlsLackSemanticText(controls []planV2Node) bool {
	if len(controls) == 0 {
		return true
	}
	for _, n := range controls {
		if strings.TrimSpace(n.Text) != "" || strings.TrimSpace(n.Hint) != "" || strings.TrimSpace(n.Resource) != "" {
			return false
		}
	}
	return true
}

func (c *controlPlane) markPlanV2Progress(in *planV2Input, t *planV2Trace) {
	nodes := make([]string, len(in.Controls))
	for i, n := range in.Controls {
		n.Ref, n.RowRef = "", ""
		nodes[i] = c.planV2MAC("page-node", n)
	}
	slices.Sort(nodes)
	current := c.planV2MAC("page-v2", in.TaskID, in.Package, in.Version, nodes)
	if in.Level == "L2" && in.Image != "" && planV2ControlsLackSemanticText(in.Controls) {
		// Pure-vision Canvas/game/WebView frames (or legacy placeholder-only frames) must hash
		// real JPEG bytes so distinct screens (e.g. CF Lobby -> Mail panel) never collide!
		current = c.planV2MAC("page-v2-visual", in.TaskID, in.Package, in.Version, digest(string(in.Image)))
	}
	history := t.PageHistory
	// Replacing an interrupted reservation's observation is not another visit.
	if in.CheckpointID != "" && in.Step > 1 && in.Receipt == nil && !in.ResumeHeld && len(history) > 0 {
		history = history[:len(history)-1]
	}
	if in.Step == 1 || in.ResumeHeld || planV2RevisionBoundary(t, in.Step) {
		// A user handoff or a new direction starts a fresh exploration window.
		history = nil
		t.NavHistory, t.PageCycleSince = nil, 0
		t.ConsecutiveWaits = 0
	} else if len(history) == 0 && t.PageMAC != "" && in.Receipt != nil {
		history = []string{t.PageMAC} // pre-window checkpoint
	}
	// Include this observation in the six-screen suffix.
	if len(history) >= 6 {
		history = history[len(history)-5:]
	}
	t.Unchanged = len(history) != 0 && history[len(history)-1] == current
	t.PageHistory = append(history, current)
	t.PageMAC = current
	previousPeriod := t.PagePeriod
	t.PagePeriod = 0
	if !t.Unchanged {
		// ABAB and ABCABC are different from a single unchanged frame.
		// Page repetition by itself is only a hint, not proof of a stall.
		n := len(t.PageHistory)
		for width := 2; width*2 <= n; width++ {
			if slices.Equal(t.PageHistory[n-width*2:n-width], t.PageHistory[n-width:]) {
				t.PagePeriod = width
				if t.Metrics != nil {
					t.Metrics.PageCycleHints++
				}
				break
			}
		}
	}
	// A replan is still the same step. Grant a full additional cycle after
	// the first warning before considering a repeated navigation for a hold.
	if t.PagePeriod == 0 {
		t.PageCycleSince = 0
	} else if t.PagePeriod != previousPeriod || t.PageCycleSince <= 0 {
		t.PageCycleSince = in.Step
	}
}

func (c *controlPlane) beginPlanV2Observation(in *planV2Input, run *planV2Run) {
	now := c.now()
	if in.ResumeOf == "" {
		c.markPlanV2Progress(in, &run.Trace)
	}
	p := &run.Pending
	*p = planV2Pending{
		ID: "act_" + digest(secret())[:32], Before: run.Trace.PageAnchor, RetiredFrames: p.RetiredFrames,
		// If the process dies without an outcome, wait beyond the existing
		// inference + finalize budgets before retiring the orphaned attempt.
		Checkpoint: &planV2Checkpoint{Observation: c.planV2Observation(in), StartedAt: now.UnixMilli(),
			ReadyAt: now.Add(planV2InferenceBudget + 5*time.Second).UnixMilli()},
	}
	if run.Trace.Metrics == nil {
		// An in-flight task predating the meter has no baseline call counts.
		run.Trace.Metrics = &planV2Metrics{Version: 1, Incomplete: true}
	}
	run.Trace.Metrics.Attempts++
}

func (run *planV2Run) canResumePlanV2(now time.Time) bool {
	p, m := run.Pending, run.Trace.Metrics
	cp := p.Checkpoint
	if run.Session != nil {
		return cp != nil && run.planV2Live(now) && !p.Checked && !p.LocalOnly && p.IssuedAt == 0 &&
			p.Action == "" && run.Session.Replans < planV2MaxReplans &&
			cp.ReadyAt < run.Session.ExpiresAt*1000 && cp.ReadyAt >= cp.StartedAt &&
			run.Trace.ArchivedSteps+len(run.Trace.Steps) == run.Step-1
	}
	return cp != nil && m != nil && m.Version == 1 && m.Resumes >= 0 && m.Resumes < planV2ResumeLimit &&
		m.Attempts > 0 && m.Attempts < planV2MaxSteps+planV2ResumeLimit && len(p.RetiredFrames) == m.Resumes &&
		run.planV2Live(now) && run.Step >= 1 && run.Step <= planV2MaxSteps && len(run.Trace.Steps) == run.Step-1 &&
		!p.Checked && !p.LocalOnly && p.Action == "" && p.IssuedAt == 0 && planV2ActionID.MatchString(p.ID) &&
		validDigest(cp.Observation) && cp.StartedAt >= run.Created*1000 && cp.StartedAt <= now.UnixMilli() &&
		cp.ReadyAt >= cp.StartedAt && cp.ReadyAt < run.Created*1000+planV2Deadline.Milliseconds()
}

// Only explicitly transient transport/provider failures qualify. No grant
// retry, account/quota rotation, context overflow retry, tool-policy retry,
// blank output retry loop, or post-issue replay is allowed.
func (c *controlPlane) holdPlanV2(run *planV2Run, err error) bool {
	if err == nil || run.Pending.Checkpoint == nil || run.Trace.Metrics == nil {
		return false
	}
	var e planV2Error
	cause := "NETWORK_INTERRUPTED"
	if errors.As(err, &e) {
		switch {
		case e.status == 429 && e.code == "MODEL_UPSTREAM_RATE_LIMITED",
			e.status == 504 && e.code == "MODEL_UPSTREAM_TIMEOUT",
			(e.status == 503 || e.status == 502) && (e.code == "MODEL_UPSTREAM_UNAVAILABLE" || e.code == "MODEL_UNAVAILABLE"):
			cause = e.code
		case run.Session != nil && ((e.status == 502 && e.code == "MODEL_EMPTY_OUTPUT") ||
			(e.status == 422 && (e.code == "INVALID_PLAN_REPLY" || e.code == "MODEL_PROPOSAL_REJECTED"))):
			// Durable long-running sessions should recover via bounded checkpoint replan
			// rather than fatally aborting a 30m/8h run on a transient upstream/reply glitch.
			cause = e.code
		default:
			return false
		}
	} else if !errors.Is(err, context.Canceled) && !errors.Is(err, context.DeadlineExceeded) {
		return false
	}
	now := c.now()
	m := run.Trace.Metrics
	m.Outages++
	count, limit := m.Resumes, planV2ResumeLimit
	if run.Session != nil {
		count, limit = run.Session.Replans, planV2MaxReplans
	}
	if count < 0 || count >= limit {
		return false
	}
	wait := 2 << min(count, 4)
	if c.upstream != nil {
		wait = max(wait, c.upstream.planV2RetryAfterSeconds())
	}
	if wait >= int(planV2Deadline/time.Second) {
		return false
	}
	cp := run.Pending.Checkpoint
	cp.Cause = cause
	cp.ReadyAt = now.Add(time.Duration(wait) * time.Second).UnixMilli()
	return run.canResumePlanV2(now)
}

func (c *controlPlane) resumePlanV2(ctx context.Context, tx *sql.Tx, r *http.Request, id controlIdentity, in *planV2Input, run *planV2Run, scope string) error {
	now := c.now()
	p := run.Pending
	if !run.canResumePlanV2(now) || in.Step != run.Step || c.planV2Scope(in) != scope ||
		!c.currentPlanV2(ctx, tx, r, id, in, run) || c.planV2Observation(in) != p.Checkpoint.Observation ||
		now.UnixMilli() < p.Checkpoint.ReadyAt || r.Header.Get("X-Mika-V2-Distill") != "" || r.Header.Get("X-Mika-V2-Reuse") != "" {
		return errPlanV2Stale
	}
	if in.Step > 1 {
		last := run.Trace.Steps[in.Step-2]
		if in.Receipt == nil || last.EvidenceID != in.Receipt.ActionID || (last.Result != "APPLIED" && last.Result != "NO_CHANGE") || in.Receipt.Result != last.Result {
			return errPlanV2Stale
		}
	}
	if !in.Learn || in.Epoch != run.Trace.LearningEpoch {
		run.Trace.LearningAllowed = false
	}
	if !in.Reuse || in.Epoch != run.Trace.LearningEpoch {
		run.Trace.ReuseAllowed = false
	}
	if !run.Trace.LearningAllowed && !run.Trace.ReuseAllowed {
		run.Trace.LearningEpoch = 0
	}
	prior := c.planV2MAC("frame", in.TaskID, in.ResumeOf)
	next := c.planV2MAC("frame", in.TaskID, in.FrameID)
	if prior == next || slices.Contains(p.RetiredFrames, next) {
		return errPlanV2Stale
	}
	run.Pending.RetiredFrames = append(p.RetiredFrames, prior)
	m := run.Trace.Metrics
	if p.Checkpoint.Cause == "" {
		// No final meter sample survived this attempt (process or connection
		// loss). Preserve that uncertainty rather than assuming zero calls.
		m.Incomplete = true
	}
	m.Resumes++
	c.beginPlanV2Observation(in, run)
	// A transaction rekeys an unissued reservation before another model call.
	// Concurrent, old or late results can no longer satisfy currentPlanV2.
	result, err := tx.ExecContext(ctx, `UPDATE control_steps SET step_id=?,request_hash=?,started_at=?
       WHERE task_id=? AND step_id=? AND request_hash=? AND finished=0 AND response IS NULL
       AND NOT EXISTS(SELECT 1 FROM control_steps WHERE task_id=? AND request_hash=?)`,
		run.Pending.ID, next, now.Unix(), in.TaskID, p.ID, prior, in.TaskID, next)
	if err != nil {
		return err
	}
	if n, err := result.RowsAffected(); err != nil || n != 1 {
		return errPlanV2Stale
	}
	return savePlanV2(ctx, tx, run)
}

// A single interrupted launch cannot include a Mika edit. This is NOT a
// successful launch, a goal receipt, an action ticket or authority to retry.
// Called only after same-snapshot authentication, tenant and binding checks.
func (run *planV2Run) planV2EntryOnly(ctx context.Context, tx *sql.Tx) string {
	t := run.Trace
	if run.Step != 1 || t.Revision != 1 || t.State != planV2Unknown || t.FailureCode != planV2Unknown ||
		t.Confirmed || t.Guarded || t.Unresolved != 1 || len(t.Steps) != 1 || run.Pending.ID != "" {
		return ""
	}
	s := t.Steps[0]
	if s.Number != 1 || s.ActionType != "open_app" || s.Result != planV2Unknown ||
		s.TargetResource != "" || !planV2ActionID.MatchString(s.EvidenceID) {
		return ""
	}
	var closed bool
	err := tx.QueryRowContext(ctx, `SELECT EXISTS(
		SELECT 1 FROM control_tasks t JOIN control_plan_v2 p ON p.task_id=t.id
		JOIN control_steps s ON s.task_id=t.id JOIN control_feedback f ON f.task_id=t.id
		WHERE t.id=? AND t.status='UNKNOWN' AND p.state=t.status AND t.step_count=p.step_no AND p.step_no=1
		AND t.terminal_source='device_terminal_feedback' AND f.status=t.status AND f.error_code='UNKNOWN'
		AND f.worker_status='v2_recorded' AND json_extract(f.report,'$.confirmed')=0
		AND s.step_id=? AND s.finished=1 AND (SELECT COUNT(*) FROM control_steps WHERE task_id=t.id)=1
		AND NOT EXISTS(SELECT 1 FROM control_general_guard_audit WHERE task_id=t.id))`, t.TaskID, s.EvidenceID).Scan(&closed)
	if err != nil || !closed {
		return ""
	}
	return digest("mika/unknown-open/v2|" + t.TaskID + "|" + s.EvidenceID + "|1")
}
