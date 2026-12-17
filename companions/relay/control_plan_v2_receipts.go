package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"time"
)

func (c *controlPlane) planV2Proof(in *planV2Input, n planV2Node) string {
	if in.visual() {
		return c.planV2MAC("ocr-readback-v33", in.TaskID, in.Package, in.Version, n.Role, n.Text, n.Bounds)
	}
	if n.Checked != nil {
		// Disambiguate repeated switches without relying on the ephemeral
		// action ref. Both issuance and a fresh observation use this MAC.
		if n.RowRef != "" {
			return c.planV2MAC("checked-row-readback-v1", in.TaskID, in.Package, in.Version, n.RowRef, n.Resource, n.Role, n.Text, *n.Checked)
		}
		return c.planV2MAC("checked-readback", in.TaskID, in.Package, in.Version, n.Resource, n.Role, n.Text, *n.Checked)
	}
	return c.planV2MAC("readback", in.TaskID, in.Package, in.Version, n.Resource, n.Role, n.Text)
}

func (c *controlPlane) confirmPlanV2(in *planV2Input, p planV2Pending) bool {
	if p.Action != "finish" || !validDigest(p.Proof) || planV2Dashboard(in.Package) {
		return false
	}
	if len(in.Controls) == 0 && p.Proof == c.planV2MAC("vision-finish-v1", in.TaskID, in.Package, in.Version) {
		return true
	}
	matches := 0
	for _, n := range in.Controls {
		if n.canProve() && c.planV2Proof(in, n) == p.Proof {
			matches++
		}
	}
	return matches == 1
}

func planV2AuditRole(role string) string {
	switch strings.ToLower(role) {
	case "button", "imagebutton", "materialbutton":
		return "button"
	case "edittext":
		return "edit"
	case "switch", "switchcompat":
		return "switch"
	case "checkbox":
		return "checkbox"
	case "textview":
		return "text"
	case "imageview":
		return "image"
	default:
		return "control"
	}
}

type planV2Audit struct {
	Step     int    `json:"step"`
	Event    string `json:"event"`
	Action   string `json:"action_type"`
	Code     string `json:"deny_code"`
	Role     string `json:"target_role"`
	Resource string `json:"target_resource"`
}

// Never store free-form device reasons. Control identity comes solely from
// the server's issued proposal, not from a client-supplied target label.
func (run *planV2Run) audit(ctx context.Context, tx *sql.Tx, source, event, code string) (*planV2Audit, error) {
	p := run.Pending
	action := p.Action
	if action == "" {
		action = "unknown_tool"
	}
	a := &planV2Audit{run.Step, event, action, code, planV2AuditRole(p.Role), p.Resource}
	if p.AuditResource != "" {
		a.Resource = p.AuditResource
	}
	if p.Role == "" {
		a.Role = "target_unknown"
	}
	query := `INSERT INTO control_general_guard_audit(task_id,tenant_id,step_no,step_no_v2,step_id,source,event,action_type,deny_code,target_role,target_resource)
 VALUES(?,?,?,?,?,?,?,?,?,?,?)`
	if run.Session != nil {
		// The legacy primary key saturates at 15. Preserve every occurrence
		// under its real step in the independent, append-only audit.
		b, _ := json.Marshal(a)
		if _, err := tx.ExecContext(ctx, `INSERT INTO control_plan_v2_guards(task_id,step_no,action_id,source,guard_json) VALUES(?,?,?,?,?)`, run.Trace.TaskID, run.Step, p.ID, source, string(b)); err != nil {
			return nil, err
		}
		query += " ON CONFLICT(task_id,step_no,source,event,action_type) DO NOTHING"
	}
	_, err := tx.ExecContext(ctx, query, run.Trace.TaskID, run.Trace.TenantID, min(run.Step, 15), planV2ExtendedStep(run.Step), p.ID, source, event, a.Action, a.Code, a.Role, a.Resource)
	if err != nil {
		return nil, err
	}
	_, err = tx.ExecContext(ctx, `UPDATE control_general_routes SET
   guard_violations=guard_violations+?,human_holds=human_holds+? WHERE task_id=?`, event != "PAUSED_FOR_HUMAN", event == "PAUSED_FOR_HUMAN", run.Trace.TaskID)
	run.Trace.Guarded = true
	return a, err
}

// The signed-in device reports a code, not a fact the Relay observed.
// Only literals owned by this server reach the trace, feedback or guard audit;
// an unrecognized/missing value is never misattributed to a specific guard.
func planV2Reason(r *planV2Receipt) (code, provenance string) {
	var allowed []string
	switch r.Result {
	case "NO_CHANGE":
		allowed = []string{"LAUNCH_DENIED", "LAUNCH_TIMEOUT", "NO_EFFECT", "PAGE_CHANGED", "DEVICE_GUARD", "NOT_ISSUED"}
	case "HELD", "REJECTED", "FAILED", "UNKNOWN":
		allowed = []string{
			"EXPLICIT_FORBID", "DEVICE_GUARD", "NATIVE_HOLD", "SENSITIVE_ACTION", "SENSITIVE_PAGE",
			"FORBIDDEN_ACTION", "USER_FORBID", "FINANCIAL", "PRIVACY", "CAPTCHA", "RISK_CONTROL", "AUTHENTICATION", "HUMAN_REQUIRED",
			"PROTECTED_ACTION", "SCOPE_CHANGED", "TARGET_CHANGED", "PAGE_CHANGED", "UNSAFE_TARGET", "UNAUTHORIZED_EFFECT",
			"USER_PROHIBITION", "PROTECTED_TARGET", "FINANCIAL_ACTION", "EFFECT_OUTSIDE_GOAL",
			"UNVERIFIED_EFFECT", "WINDOW_UNCERTAIN", "WINDOW_OVERLAY", "NO_SAFE_SURFACE", "PROTECTED_SCREEN", "APP_OUTSIDE_GOAL", "STOP_PRIVATE_SURFACE",
			"FINANCIAL_BLOCK", "ACCOUNT_BLOCK", "USER_RESTRICTION", "EXPLICIT_PROHIBITION",
			"DUPLICATE_EFFECT", "INPUT_UNKNOWN", "RESULT_UNKNOWN", "NATIVE_NOT_ACKNOWLEDGED", "TOGGLE_NOT_OBSERVED",
			"EFFECT_NOT_OBSERVED", "UNSTABLE_SCREEN", "NO_SAFE_SURFACE", "SCREEN_CHANGED", "STALE_FRAME", "EXPIRED_FRAME",
			"WINDOW_TRANSITION", "NO_ACTION_SUPPORT", "NO_WINDOW", "NO_PACKAGE", "APP_CHANGED", "APP_NOT_REQUESTED",
			"APP_UNAVAILABLE", "APP_IDENTITY_UNKNOWN", "SESSION_CHANGED", "STALE_TASK", "UNKNOWN_TARGET", "STALE_ENTRY",
			"EVIDENCE_MISSING", "NO_PATH", "UNSUPPORTED", "PLAN_INTERRUPTED",
			"STALL_NEED_HUMAN", "NEED_HUMAN", "EXPLORE_BUDGET_EXHAUSTED", "LOW_CONFIDENCE_NEED_HUMAN", "EXPLORE_WRITE_GUARD",
		}
	default:
		return "", ""
	}
	for _, name := range allowed {
		if r.Reason == name {
			return name, "device_reported"
		}
	}
	if r.Reason == "" {
		return "REASON_MISSING", "relay_fallback"
	}
	return "REASON_UNRECOGNIZED", "relay_fallback"
}

func (c *controlPlane) finishPlanV2(ctx context.Context, tx *sql.Tx, run *planV2Run, state, code, source string, event *planV2Audit) error {
	t := &run.Trace
	now := c.now()
	if t.BurstRoute != nil {
		t.breakBurst()
	}
	t.State = state
	t.FailureCode = code
	if state == stateHuman {
		if err := requireHoldUpdate(tx.ExecContext(ctx, `UPDATE control_tasks SET status=? WHERE id=? AND status='RUNNING'`, state, t.TaskID)); err != nil {
			return err
		}
		reason := "risk_control"
		if event != nil && event.Code == "CAPTCHA" {
			reason = "captcha"
		}
		// Durable long-running sessions allow up to 4 hours of human takeover window
		// (still bounded by the session expiration); non-durable tasks keep 30 minutes.
		timeout := defaultHumanHoldTimeout
		if t.Durable {
			timeout = 4 * time.Hour
		}
		if run.Session != nil && run.Session.ExpiresAt > now.Unix() {
			if remaining := time.Duration(run.Session.ExpiresAt-now.Unix()) * time.Second; remaining < timeout {
				timeout = remaining
			}
		}
		if err := storeHumanHoldTx(ctx, tx, t.TaskID, reason, "", now, timeout); err != nil {
			return err
		}
	} else {
		// A server-side protocol failure is not an authenticated phone result.
		// Keep its distinct code in the v2 ledger; do not forge legacy provenance.
		var provenance any
		if source != "" {
			provenance = source
		}
		if err := requireHoldUpdate(tx.ExecContext(ctx, `UPDATE control_tasks SET status=?,terminal_source=?,terminal_at=?
   WHERE id=? AND status IN ('RUNNING','PAUSED_FOR_HUMAN')`, state, provenance, now.Unix(), t.TaskID)); err != nil {
			return err
		}
	}
	if state == stateCancelled {
		if _, err := tx.ExecContext(ctx, `UPDATE control_human_holds SET resolved_at=? WHERE task_id=? AND resolved_at IS NULL`, now.Unix(), t.TaskID); err != nil {
			return err
		}
	}
	// Record evidence only. No in-process learning or legacy worker enqueue.
	if state != stateHuman {
		events := []planV2Audit{}
		if event != nil {
			events = append(events, *event)
		}
		if run.Session != nil && (event != nil || t.HadHold) {
			recent, err := run.planV2RecentGuards(ctx, tx)
			if err != nil {
				return err
			}
			events = recent
		} else if state == stateCancelled && event == nil {
			var a planV2Audit
			e := tx.QueryRowContext(ctx, `SELECT COALESCE(step_no_v2,step_no),event,action_type,deny_code,target_role,target_resource FROM control_general_guard_audit
    WHERE task_id=? AND tenant_id=? ORDER BY COALESCE(step_no_v2,step_no) DESC LIMIT 1`, t.TaskID, t.TenantID).
				Scan(&a.Step, &a.Event, &a.Action, &a.Code, &a.Role, &a.Resource)
			if e == nil {
				events = append(events, a)
			} else if !errors.Is(e, sql.ErrNoRows) {
				return e
			}
		}
		feedback := map[string]any{"task_id": t.TaskID, "status": state, "package_name": t.AppPackage,
			"target_app_version": t.AppVersion, "error_code": code, "guard_events": events, "steps": run.Step, "confirmed": t.Confirmed}
		if n := len(t.Steps); n > 0 {
			last := t.Steps[n-1]
			if last.Number == run.Step && last.ReasonSource != "" {
				// This describes the associated native step, not necessarily the
				// final Relay outcome (for example a hold followed by cancellation).
				feedback["step_result"] = last.Result
				feedback["step_reason"] = last.Reason
				feedback["step_reason_source"] = last.ReasonSource
			}
		}
		report, _ := json.Marshal(feedback)
		if _, err := tx.ExecContext(ctx, `INSERT INTO control_feedback(task_id,status,package_name,target_app_version,error_code,report,stored_at,worker_status)
   VALUES(?,?,?,?,?,?,?,'v2_recorded')`, t.TaskID, state, t.AppPackage, t.AppVersion, code, string(report), now.Unix()); err != nil {
			return err
		}
	}
	run.Pending = planV2Pending{}
	if state != stateHuman {
		c.visionCache().Delete(t.TaskID)
	}
	if err := savePlanV2(ctx, tx, run); err != nil {
		return err
	}
	if err := c.recordMemoryOutcomes(ctx, tx, t, state); err != nil {
		return err
	}
	return c.trainerRecord(ctx, tx, t, source)
}

func (c *controlPlane) receivePlanV2(ctx context.Context, tx *sql.Tx, in *planV2Input, run *planV2Run) error {
	r := in.Receipt
	reason, reasonSource := planV2Reason(r)
	p := run.Pending
	t := &run.Trace
	if t.TrainerContext != nil && len(t.TrainerHits) > 0 && p.AdviceMAC != "" && p.Checked && !in.negative() {
		t.TrainerContext.Advised = true
	}
	if r.Result == "HELD" && p.Action == "fail" && p.CycleStop && r.Reason == "NO_PROGRESS" {
		reason, reasonSource = "NO_PROGRESS", "device_reported"
		if t.Metrics != nil {
			t.Metrics.PageCycleStops++
		}
	}
	state, code := stateRunning, ""
	var event *planV2Audit
	now := c.now()
	if !in.negative() {
		if err := c.observePlanV2Foreground(in, t); err != nil {
			return err
		}
		if r.Subgoal != nil {
			t.recordSubgoalReceipt(r.Subgoal)
		}
	}
	receiptMaxAge := planV2TTL + 15*time.Second
	if p.Action == "wait" && p.WaitDurationMs > 0 {
		// Only explicit server-issued non-effect wait steps (e.g. anti-ban cooldowns
		// decoupled from delivery receipts) extend the receipt window by WaitDurationMs;
		// all effectful actions (tap/input_text/etc.) stay strictly within 75s!
		receiptMaxAge = planV2TTL + time.Duration(min(p.WaitDurationMs, int64(600_000)))*time.Millisecond + 30*time.Second
	}
	if in.negative() {
		switch r.Result {
		case "REJECTED", "HELD":
			state = stateFailed
			code = "REJECTED"
			kind := "HARD_DENY"
			if r.Result == "HELD" {
				state = stateHuman
				code = "HELD"
				kind = stateHuman
				if run.Session != nil {
					t.HadHold = true
					t.CanLeaveHold = planV2HoldMayResume(reason, p)
					t.LearningAllowed, t.ReuseAllowed, t.ExternalSeedEligible, t.LearningEpoch = false, false, false, 0
					t.disableAnonymousExperience()
				}
			}
			var err error
			event, err = run.audit(ctx, tx, "device_feedback", kind, reason)
			if err != nil {
				return err
			}
		case "UNKNOWN":
			state = planV2Unknown
			code = "UNKNOWN"
			t.Unresolved++
		case "CANCELLED":
			state = stateCancelled
			code = "CANCELLED"
		default:
			state = stateFailed
			code = "FAILED"
		}
	} else if p.IssuedAt <= 0 || now.UnixMilli() < p.IssuedAt || now.UnixMilli()-p.IssuedAt > receiptMaxAge.Milliseconds() ||
		!run.planV2LeaseLive(now) {
		// Delivery time by itself is not proof a native operation was never tried.
		state = planV2Unknown
		code = "UNKNOWN"
		t.Unresolved++
	} else if in.FolderV1 != nil {
		var err error
		state, err = run.acceptFolder(ctx, tx, in)
		if err != nil {
			return err
		}
	} else if r.Result == "VERIFIED" {
		if c.confirmPlanV2(in, p) && !t.Guarded && t.Unresolved == 0 {
			// v4.4 C05-2: a "done" is only verified when objective evidence meets
			// each required outcome; opening the app is not enough.
			verdict, err := terminalEvidenceVerdict(ctx, tx, in.TaskID)
			if err != nil {
				// Roll the receipt back. A failed read cannot manufacture a
				// terminal verdict or replace the same authenticated receipt.
				return err
			}
			// No current producer binds distinct business outcomes to the
			// requested effect, task and revision. A page MAC, APPLIED tap,
			// or unbound M03 counter cannot prove delivery. Keep the Android
			// wire state compatible; audit the missing evidence below.
			if sgVerdict, hasSubgoals := t.subgoalVerdict(); hasSubgoals {
				verdict = sgVerdict
			} else if verdict == stateVerified && run.needsOutcomeProof(in) {
				verdict = stateFailed
			}
			if verdict != stateVerified {
				state = verdict
				code = "TERMINAL_EVIDENCE_INCOMPLETE"
				t.Unresolved++
			} else {
				state = stateVerified
				t.Confirmed = true
				t.PageAnchor = p.Resource
				if t.PageAnchor == "" {
					t.PageAnchor = in.anchor()
				}
			}
		} else {
			state = stateFailed
			code = "UNVERIFIED"
		}
	} else if p.Action == "finish" || p.Action == "fail" || (r.Result != "APPLIED" && r.Result != "NO_CHANGE") {
		state = stateFailed
		code = "UNVERIFIED"
	} else if run.Session == nil && run.Step >= t.stepLimit() {
		state = stateFailed
		code = "STEP_LIMIT"
	} else if x := c.trainerCapReached(ctx, tx, in, run); x != "" {
		// The real prior receipt is appended/committed below before any
		// subsequent step reservation. Never invent an action or success.
		state, code, t.TrainerLimitStop = stateFailed, "STEP_LIMIT", x
	}
	// An unconfirmed launch or navigation cannot be a successful result,
	// but neither is it an unresolved native write. A missing receipt after
	// one-shot preflight of a tap/edit is different: never blindly repeat it.
	if state == planV2Unknown && (!p.Checked || (p.Action != "tap" && p.Action != "double_tap" && p.Action != "input_text" && p.Action != "long_press" && p.Action != "drag" && p.Action != "multi_touch" && p.Action != folderAction) || (r.Result == "NO_CHANGE" && reason == "NOT_ISSUED")) {
		state, code = stateFailed, "NATIVE_RECEIPT_MISSING"
		t.Unresolved--
	}
	c.receiveBurst(in, run)
	if p.Action == "wait" {
		if p.WaitDurationMs <= 0 {
			t.ConsecutiveWaits++
		}
	} else {
		t.ConsecutiveWaits = 0
	}
	if t.Explore != nil && t.Explore.Active && p.Action != "wait" && p.Action != "observe" && !in.negative() {
		t.Explore.Used++
	}
	if p.Action == "open_app" && r.Result == "APPLIED" && t.PendingAlias != nil && t.PendingAlias.Package == p.OpenPackage {
		_ = c.crystallizeAppAlias(ctx, tx, t.PendingAlias.Alias, t.PendingAlias.Package, t.PendingAlias.Source)
		t.PendingAlias = nil
	}
	if !in.negative() {
		if r.Result == "NO_CHANGE" || (t.Unchanged && p.Action != "wait" && p.Action != "observe" && p.Action != "open_app") {
			t.ConsecutiveNoEffect++
		} else if r.Result == "APPLIED" && !t.Unchanged {
			t.ConsecutiveNoEffect = 0
			t.ConsecutiveReflections = 0
		}
	}
	t.Steps = append(t.Steps, planV2TraceStep{
		ReasonSource:        reasonSource,
		Reason:              reason,
		ExternalSeedRelease: p.ExternalSeedRelease,
		Number:              run.Step, ActionType: p.Action, AppPackage: t.AppPackage, BeforeAnchor: p.Before,
		PageAnchor: t.PageAnchor, TargetResource: p.Resource, Result: r.Result, EvidenceID: p.ID,
		UserSummary: p.UserSummary, ThoughtSummary: p.ThoughtSummary, ActionSummary: p.ActionSummary,
		ProgressNote: p.ProgressNote, TapX: p.TapX, TapY: p.TapY, HasTapXY: p.HasTapXY, HadImage: p.HadImage,
	})
	// Keep persisted trace_json compact on long 8-hour runs by trimming prose
	// summaries on steps older than the most recent 20 while preserving all receipts.
	if len(t.Steps) > 24 {
		cutoffIdx := len(t.Steps) - 20
		for i := 0; i < cutoffIdx; i++ {
			t.Steps[i].UserSummary = ""
			t.Steps[i].ThoughtSummary = ""
			t.Steps[i].ActionSummary = ""
			t.Steps[i].ProgressNote = ""
		}
	}
	if in.grouped() && state == planV2Unknown {
		t.Steps[len(t.Steps)-1].Result = "UNKNOWN"
	}
	if in.FolderV1 != nil && state != planV2Unknown {
		step := &t.Steps[len(t.Steps)-1]
		step.FolderObject = in.FolderV1.Objects[run.Step-1]
		if in.grouped() {
			step.FolderGoal = p.FolderGoal
			step.FolderRevision = t.Revision
			step.FolderProof = digest(string(in.folderChallenge()))
		}
	}
	if run.Session != nil {
		if state == stateRunning {
			t.recordPlanV2Navigation(p, r)
		}
		if err := run.recordPlanV2Receipt(ctx, tx); err != nil {
			return err
		}
		if in.grouped() && state == stateVerified {
			if err := c.sealBatchResult(ctx, tx, run); err != nil {
				return err
			}
		}
	}
	if state == stateRunning {
		return nil
	}
	source := "device_terminal_feedback"
	if state == stateCancelled {
		source = "authenticated_device_state"
	}
	return c.finishPlanV2(ctx, tx, run, state, code, source, event)
}

func (c *controlPlane) issuePlanV2(ctx context.Context, r *http.Request, id controlIdentity, in *planV2Input, run *planV2Run, out *planV2Output, modelErr error) error {
	tx, err := c.store.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if !c.currentPlanV2(ctx, tx, r, id, in, run) {
		return errPlanV2Stale
	}
	if modelErr == nil && run.Hint != "" && c.planV2LiveAdvice(ctx, tx, run) != run.Hint {
		modelErr = planV2Error{409, "KNOWLEDGE_SCOPE_CHANGED"}
	}
	p := &run.Pending
	if run.Session != nil {
		if err = c.retainPlanV2Web(ctx, tx, run); err != nil {
			return err
		}
	}
	// Settle just the planning attempt. A provider outage is not a native
	// failure or a new logical step, and no action was sent to the device.
	if run.Trace.Metrics != nil {
		run.Trace.Metrics.Settled++
	}
	if c.holdPlanV2(run, modelErr) {
		if err = savePlanV2(ctx, tx, run); err != nil {
			return err
		}
		if err = tx.Commit(); err != nil {
			return err
		}
		return modelErr
	}
	p.Checkpoint = nil
	if err = requireHoldUpdate(tx.ExecContext(ctx, `UPDATE control_steps SET finished=1 WHERE task_id=? AND step_id=? AND finished=0`, in.TaskID, p.ID)); err != nil {
		return err
	}
	if modelErr != nil {
		var e planV2Error
		var event *planV2Audit
		code := "MODEL_UNAVAILABLE"
		if errors.As(modelErr, &e) {
			code = e.code
			if e.status == 422 {
				event, err = run.audit(ctx, tx, "relay", "REJECTED", code)
				if err != nil {
					return err
				}
			}
		}
		if err = c.finishPlanV2(ctx, tx, run, stateFailed, code, "", event); err != nil {
			return err
		}
		if err = tx.Commit(); err != nil {
			return err
		}
		return modelErr
	}
	if err = c.checkPlanV2Cycle(ctx, tx, in, run, out); err != nil {
		return err
	}
	if run.Hint != "" && !p.CycleStop {
		p.AdviceMAC = c.planV2AdviceMAC(run, run.Hint)
	}
	if (in.ResumeOf != "" || run.Session != nil && run.Session.Replans > 0) && run.Trace.Metrics != nil {
		run.Trace.Metrics.Replanned++
	}
	p.Action = out.Type
	if out.Type == "wait" && out.DurationMs > 0 {
		p.WaitDurationMs = int64(min(out.DurationMs, 600_000))
	} else {
		p.WaitDurationMs = 0
	}
	userSum := summarizeUserFrameForHistory(in)
	actionSum := summarizeActionForHistory(out.planV2Action, in)
	p.ProgressNote = out.progressNote
	p.HadImage = in.Level == "L2"
	// Store redacted multi-turn text history strictly in memory (never written to SQLite trace_json).
	c.visionCache().PutTurn(in.TaskID, cachedTurnMemory{
		Step:           in.Step,
		UserSummary:    userSum,
		ThoughtSummary: out.summary,
		ActionSummary:  actionSum,
		ProgressNote:   out.progressNote,
		HadImage:       in.Level == "L2",
	})
	if out.progressNote != "" {
		run.Trace.ProgressNote = out.progressNote
	}
	if out.intentBrief != nil {
		run.Trace.Intent = out.intentBrief
		applyIntentBriefToExplore(in, &run.Trace, out.intentBrief)
	}
	if run.Trace.Explore != nil && run.Trace.Explore.Active {
		out.ExploreMode = true
	}
	if out.Type == "fail" && out.summary != "" {
		switch out.Reason {
		case "STALL_NEED_HUMAN", "NEED_HUMAN", "EXPLORE_BUDGET_EXHAUSTED", "LOW_CONFIDENCE_NEED_HUMAN", "EXPLORE_WRITE_GUARD":
			out.HumanPrompt = out.summary
			out.StageLabel = "等待你提示或示范"
		}
	}
	// Persist up to 3 ultra-compact sanitized turn lines in trace_json so resuming after
	// Relay restart or >30m hold retains continuity even if in-memory cache was cleared.
	if compact := strings.TrimSpace(scrubUpload(out.Type + ":" + out.Direction + ":" + out.Package)); compact != "" {
		run.Trace.RecentTurnSummaries = append(run.Trace.RecentTurnSummaries, compact)
		if len(run.Trace.RecentTurnSummaries) > 3 {
			run.Trace.RecentTurnSummaries = run.Trace.RecentTurnSummaries[len(run.Trace.RecentTurnSummaries)-3:]
		}
	}
	if txCoord, tyCoord, ok := actionTapCoords(out.planV2Action, in); ok && out.Type == "tap" {
		p.TapX, p.TapY, p.HasTapXY = txCoord, tyCoord, true
	} else {
		p.TapX, p.TapY, p.HasTapXY = 0, 0, false
	}
	if in.grouped() {
		p.FolderGoal = out.SubgoalID
	}
	p.IssuedAt = c.now().UnixMilli()
	if n, ok := in.node(out.Ref); ok {
		p.Resource = planV2Resource(in.Package, n.Resource)
		p.Role = n.Role
		if out.Type == "finish" {
			p.Proof = c.planV2Proof(in, n)
		}
	} else if out.Type == "finish" && in.Level == "L2" {
		// Pure-vision (Zero-A11y) finish binds cryptographic proof to exact TaskID + foreground app/version.
		p.Proof = c.planV2MAC("vision-finish-v1", in.TaskID, in.Package, in.Version)
	}
	if out.Type == "open_app" {
		p.OpenPackage = out.Package
	}
	c.issueBurst(ctx, tx, in, run, out)
	if in.grouped() {
		// Reservation already rotated the checkpoint. Seal the actual issued
		// ticket and consumption bit, not merely the requested proposal.
		run.Session.priorRevision = run.Trace.Revision - run.Trace.RevisionBase
		if err = c.sealBatchResult(ctx, tx, run); err != nil {
			return err
		}
	}
	if err = savePlanV2(ctx, tx, run); err != nil {
		return err
	}
	return tx.Commit()
}

// The caller already checked the owner or authenticated device and tenant
// in this snapshot. Preserve the v1 status URL for diagnostics but do not
// manufacture a legacy read receipt or expose any fields usable for dispatch.
// VC89 may retire a VC88 residual after an in-place upgrade. Callers must
// first verify the live device in this transaction. Only the version input to
// the old MAC changes; the request, token, fingerprint, tenant, device, task,
// invalidation check and durable/extended domain stay bound. Never call this
// from execution, resume or preflight, or accept a caller-selected old version.
func (c *controlPlane) readVC88Residual(ctx context.Context, tx *sql.Tx, r *http.Request, id controlIdentity, task string, run *planV2Run) error {
	lock := r.Header.Values("X-Mika-Lock")
	if id.owner || id.cutoverOnly || id.version != 89 || len(lock) != 1 || lock[0] != "v1" {
		return sql.ErrNoRows
	}
	id.version = 88 // local copy only
	if _, err := c.readPlanV2(ctx, tx, r, id, task, run); err != nil {
		return err
	}
	switch run.Trace.State {
	case stateRunning, stateHuman, stateCancelled:
		return nil
	}
	return sql.ErrNoRows
}

// readPriorVersionCancelResidual allows an in-place upgraded client (e.g. VC97 -> VC98)
// on the SAME authenticated device token & fingerprint to cancel its own prior-version residual lock.
func (c *controlPlane) readPriorVersionCancelResidual(ctx context.Context, tx *sql.Tx, r *http.Request, id controlIdentity, task string, run *planV2Run) error {
	if id.owner || id.cutoverOnly || id.version < 89 {
		return sql.ErrNoRows
	}
	if id.version == 89 {
		return c.readVC88Residual(ctx, tx, r, id, task, run)
	}
	minPrev := max(89, id.version-12)
	for prev := id.version - 1; prev >= minPrev; prev-- {
		cand := id
		cand.version = prev
		var tmp planV2Run
		if _, err := c.readPlanV2(ctx, tx, r, cand, task, &tmp); err != nil {
			continue
		}
		switch tmp.Trace.State {
		case stateRunning, stateHuman, stateCancelled:
			*run = tmp
			return nil
		}
	}
	return sql.ErrNoRows
}

func (c *controlPlane) writePlanV2Projection(ctx context.Context, tx *sql.Tx, w http.ResponseWriter, r *http.Request, id controlIdentity, task controlTask) bool {
	var binding string
	var invalid, proven, durable, grouped bool
	var step int
	err := tx.QueryRowContext(ctx, `SELECT p.binding_hash, p.invalidated, `+planV2LogicalStep+`,d.task_id IS NOT NULL, json_type(p.trace_json,'$.FolderV1.Batch') IS NOT NULL,
		EXISTS(SELECT 1 FROM control_feedback f WHERE f.task_id=p.task_id AND f.status=p.state
		AND p.state='VERIFIED_DONE' AND f.worker_status='v2_recorded' AND json_extract(f.report,'$.confirmed')=1
		AND json_extract(p.trace_json,'$.Confirmed')=1 AND json_extract(p.trace_json,'$.Guarded')=0
		AND json_extract(p.trace_json,'$.Unresolved')=0 AND json_array_length(p.trace_json,'$.Steps')+COALESCE(json_extract(p.trace_json,'$.ArchivedSteps'),0)=`+planV2LogicalStep+`
		AND (d.task_id IS NULL OR (SELECT count(*) FROM control_plan_v2_ledger l WHERE l.task_id=p.task_id)=`+planV2LogicalStep+`)
		AND json_extract(p.trace_json,'$.Steps[#-1].Result')='VERIFIED')
		FROM control_plan_v2 p LEFT JOIN control_plan_v2_checkpoint d ON d.task_id=p.task_id WHERE p.task_id=?`, task.ID).Scan(&binding, &invalid, &step, &durable, &grouped, &proven)
	if errors.Is(err, sql.ErrNoRows) {
		return false
	}
	if err != nil {
		controlStorageError(w)
		return true
	}
	wanted := c.planV2StepBinding(r, id, step)
	if durable {
		wanted = c.planV2SessionBinding(r, id)
	}
	if !id.owner && (invalid || binding != wanted) {
		var old planV2Run
		if invalid || r.URL.RawQuery != "task_id="+task.ID {
			controlError(w, http.StatusNotFound, "TASK_NOT_FOUND")
			return true
		}
		err = c.readPriorVersionCancelResidual(ctx, tx, r, id, task.ID, &old)
		if errors.Is(err, sql.ErrNoRows) {
			controlError(w, http.StatusNotFound, "TASK_NOT_FOUND")
			return true
		}
		if err != nil || old.Step != step || old.Trace.State != task.Status {
			controlStorageError(w)
			return true
		}
		w.Header().Set("X-Mika-Lock", "v1")
	}
	if task.Status == stateVerified && (!proven || grouped && !c.verifiedBatchProjection(ctx, tx, task.ID, step)) {
		controlStorageError(w)
		return true
	}
	if grouped {
		task.Status = legacyGroupState(task.Status)
	}
	projection := map[string]any{"task_id": task.ID, "step": step, "status": task.Status, "control_only": true}
	if task.Status == stateRunning || task.Status == stateHuman {
		projection["status"] = "CONTROL_ONLY"
		projection["relay_status"] = task.Status
	}
	if tx.Commit() != nil {
		controlStorageError(w)
		return true
	}
	writeJSON(w, http.StatusOK, projection)
	return true
}

// Independent STOP/status path: no model slot, no execution permissions or
// resumption. A Stop racing the initial POST places a bounded tombstone. It
// cannot assert the disposition of an operation already handed to Android.
func (c *controlPlane) planV2State(w http.ResponseWriter, r *http.Request, id controlIdentity) {
	var in struct {
		TaskID               string `json:"task_id"`
		State                string `json:"state"`
		Status               string `json:"status,omitempty"`
		ActionID             string `json:"action_id,omitempty"`
		ExpectedState        string `json:"expected_state,omitempty"`
		ExpectedLockEpoch    int64  `json:"expected_lock_epoch,omitempty"`
		CancelIdempotencyKey string `json:"cancel_idempotency_key,omitempty"`
	}
	if !decodeControl(w, r, 1024, &in) {
		return
	}
	if in.State == "" && in.Status != "" {
		in.State = in.Status
	}
	lockV1 := r.Header.Get("X-Mika-Lock") == "v1"
	var cancelGen int64
	if lockV1 {
		w.Header().Set("X-Mika-Lock", "v1")
	}
	if in.State == stateCancelled && !validCancelLock(r, in.ExpectedLockEpoch, in.CancelIdempotencyKey) {
		controlError(w, http.StatusBadRequest, "LOCK_FIELDS_REQUIRED")
		return
	}
	if !planV2TaskID.MatchString(in.TaskID) || (in.State != "STATUS" && in.State != stateCancelled) || (in.ActionID != "" && (in.State != "STATUS" || !planV2ActionID.MatchString(in.ActionID))) {
		controlError(w, 400, "INVALID_PLAN_STATE")
		return
	}
	if in.ExpectedState != "" && (in.ExpectedState != stateHuman || in.State != stateCancelled) {
		controlError(w, 400, "INVALID_PLAN_STATE")
		return
	}
	if id.cutoverOnly && in.State != stateCancelled {
		controlError(w, http.StatusUpgradeRequired, "CLIENT_UPDATE_REQUIRED")
		return
	}
	if c.limitState(w, id, in.State) {
		return
	}
	ctx := r.Context()
	tx, err := c.store.db.BeginTx(ctx, nil)
	if err != nil {
		controlStorageError(w)
		return
	}
	defer tx.Rollback()
	if err = c.planV2Bound(ctx, tx, r, id); err != nil {
		planV2WriteError(w, err)
		return
	}
	var run planV2Run
	_, err = c.readPlanV2(ctx, tx, r, id, in.TaskID, &run)
	var residual *planV2Run
	if lockV1 && in.State == stateCancelled {
		// Negotiated cancellations name an observed row. Never turn a missing,
		// invalidated or differently bound one into a successful startup STOP.
		if errors.Is(err, sql.ErrNoRows) && in.ExpectedState == "" && in.Status == "" {
			err = c.readPriorVersionCancelResidual(ctx, tx, r, id, in.TaskID, &run)
			if err == nil {
				residual = &run
			}
		}
		if errors.Is(err, sql.ErrNoRows) {
			controlError(w, http.StatusNotFound, "TASK_NOT_FOUND")
			return
		}
		if err == nil && replayCancel(w, ctx, tx, id, in.CancelIdempotencyKey, in.TaskID, residual) {
			return
		}
	}
	if in.ExpectedState != "" && (errors.Is(err, sql.ErrNoRows) || err == nil && run.Trace.State != in.ExpectedState) {
		controlError(w, 409, "PLAN_STATE_CHANGED")
		return
	}
	if errors.Is(err, sql.ErrNoRows) {
		if in.State != stateCancelled {
			controlError(w, 404, "TASK_NOT_FOUND")
			return
		}
		c.visionCache().Delete(in.TaskID)
		now := c.now()
		if _, err = tx.ExecContext(ctx, `DELETE FROM control_plan_v2_cancel WHERE until_at<?`, now.Unix()); err == nil {
			_, err = tx.ExecContext(ctx, `INSERT OR IGNORE INTO control_plan_v2_cancel(stop_digest,until_at) VALUES(?,?)`,
				c.planV2MAC("stop", id.tenant, id.id, in.TaskID), now.Add(planV2SessionLifetime).Unix())
		}
		run.Trace.State = stateCancelled
	} else if err == nil && in.State == stateCancelled && (run.Trace.State == stateRunning || run.Trace.State == stateHuman) {
		// In this same transaction reserve the generation before creating any
		// terminal state. The stale response must never see our own speculative
		// CANCELLED row as an empty lock, even if defer would roll it back.
		if lockV1 {
			res, gerr := tx.ExecContext(ctx, `UPDATE control_tasks SET lock_epoch=lock_epoch+1
 WHERE id=? AND device_id=? AND tenant_id=? AND lock_epoch=?
 AND status IN ('RUNNING','PAUSED_FOR_HUMAN')`, in.TaskID, id.id, id.tenant, in.ExpectedLockEpoch)
			if gerr != nil {
				controlStorageError(w)
				return
			}
			n, gerr := res.RowsAffected()
			if gerr != nil {
				controlStorageError(w)
				return
			}
			if n != 1 {
				writeJSON(w, http.StatusConflict, lockConflictBody(ctx, tx, id))
				return
			}
			cancelGen = in.ExpectedLockEpoch + 1
		}
		if run.Pending.Action == "tap" || run.Pending.Action == "double_tap" || run.Pending.Action == "input_text" || run.Pending.Action == "long_press" || run.Pending.Action == "drag" || run.Pending.Action == "multi_touch" || (run.Pending.Action == folderAction && run.Pending.Checked) {
			run.Trace.Unresolved++
		}
		if _, err = tx.ExecContext(ctx, `UPDATE control_steps SET finished=1 WHERE task_id=? AND finished=0`, in.TaskID); err == nil {
			src := "authenticated_device_state"
			if lockV1 {
				src = "device_cancel"
			}
			err = c.finishPlanV2(ctx, tx, &run, stateCancelled, "CANCELLED", src, nil)
		}
	}
	if err != nil {
		planV2WriteError(w, err)
		return
	}
	if in.State == "STATUS" && in.ActionID != "" {
		now := c.now()
		p := run.Pending
		if run.Trace.State != stateRunning || in.ActionID != p.ID || !p.requiresPreflight() || p.Checked || p.IssuedAt <= 0 || now.UnixMilli() < p.IssuedAt ||
			now.UnixMilli()-p.IssuedAt > planV2TTL.Milliseconds() || !run.planV2Live(now) || dispatchPaused(ctx, tx) {
			planV2WriteError(w, errPlanV2Stale)
			return
		}
		if p.FolderGoal != "" || run.Trace.FolderV1 != nil && run.Trace.FolderV1.Batch != nil {
			if e := c.verifyBatchSnapshot(ctx, tx, &run); e != nil {
				planV2WriteError(w, e)
				return
			}
			if next, _ := run.Trace.FolderV1.Batch.outcomes(); p.FolderGoal != next || next == "" || p.Action != folderAction {
				planV2WriteError(w, errPlanV2Stale)
				return
			}
		}
		if p.LocalOnly {
			// A pre-upgrade, device-only proposal is not an executable ticket.
			planV2WriteError(w, errPlanV2Stale)
			return
		}
		if run.Trace.BurstRoute != nil && !c.liveBurst(ctx, tx, &run.Trace) {
			planV2WriteError(w, errPlanV2Stale)
			return
		}
		if p.AdviceMAC != "" && c.planV2AdviceMAC(&run, c.planV2LiveAdvice(ctx, tx, &run)) != p.AdviceMAC {
			controlError(w, 409, "KNOWLEDGE_SCOPE_CHANGED")
			return
		}
		// The handset has to revalidate the window and journal locally after
		// this one-shot check; a lost response must not re-arm a proposal.
		run.Pending.Checked = true
		if p.FolderGoal != "" {
			if e := c.sealBatchResult(ctx, tx, &run); e != nil {
				planV2WriteError(w, e)
				return
			}
		}
		if err = savePlanV2(ctx, tx, &run); err != nil {
			planV2WriteError(w, err)
			return
		}
	}
	state := run.Trace.State
	if f := run.Trace.FolderV1; f != nil && f.Batch != nil {
		if state == stateVerified {
			if e := c.verifyBatchSnapshot(ctx, tx, &run); e != nil {
				planV2WriteError(w, e)
				return
			}
		}
		state = legacyGroupState(state)
	}
	status := planV2Status(in.TaskID, run.Step, state)
	if residual == nil {
		run.addPlanV2Checkpoint(status, c.now())
	}
	if run.Session != nil && in.State == "STATUS" && in.ActionID == "" && dispatchPaused(ctx, tx) && run.Trace.State == stateRunning {
		status["checkpoint_mode"] = "BLOCKED"
		delete(status, "next_observation_in_ms")
	}
	if run.Session == nil && in.State == "STATUS" && in.ActionID == "" && run.canResumePlanV2(c.now()) && !dispatchPaused(ctx, tx) {
		status["next_observation_in_ms"] = max(int64(0), run.Pending.Checkpoint.ReadyAt-c.now().UnixMilli())
	}
	if in.State == "STATUS" && in.ActionID == "" && run.Trace.State == planV2Unknown {
		if proof := run.planV2EntryOnly(ctx, tx); proof != "" {
			status["unknown_open_digest"] = proof
		}
	}
	if lockV1 && in.State == stateCancelled && in.CancelIdempotencyKey != "" {
		if raw, merr := json.Marshal(status); merr == nil {
			if serr := cancelIdempotencyStore(ctx, tx, id, in.CancelIdempotencyKey, in.TaskID, run.Trace.State, cancelGen, string(raw)); serr != nil {
				controlStorageError(w)
				return
			}
		}
	}
	if tx.Commit() != nil {
		controlStorageError(w)
		return
	}
	writeJSON(w, http.StatusOK, status)
}
