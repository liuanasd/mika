package main

import (
	"context"
	"crypto/hmac"
	"database/sql"

	"slices"
	"strconv"
	"strings"
)

// A two-action plan: model-selected launch + one navigation descriptor.
// The descriptor is not executable. It must be redeemed with the actual
// post-launch observation before issuing the ordinary, single-use preflight.
type burstObservation struct {
	ExactText      bool     `json:"exact_text,omitempty"`
	NavigationText []string `json:"navigation_text,omitempty"`
	Page           string   `json:"page"`
	Navigation     []string `json:"navigation,omitempty"`
	Ticket         string   `json:"ticket,omitempty"`
}
type burstWire struct {
	ExactText bool   `json:"exact_text,omitempty"`
	Position  int    `json:"position"`
	Ticket    string `json:"ticket"`
	Page      string `json:"page"`
	Index     int    `json:"index"`
	Type      string `json:"action_type"`
	Direction string `json:"direction,omitempty"`
}
type burstEdge struct {
	ExactText                                             bool `json:",omitempty"`
	Page, BeforeMAC, TargetMAC, Type, Direction, AfterMAC string
	Index, Slot                                           int
}
type burstRoute struct {
	Edge                    burstEdge
	Asset, LaunchID, Signer string
	Version                 int
	Deadline                int64
}

func (c *controlPlane) burstTicket(t *planV2Trace) string {
	return c.planV2MAC("navigation-v1", t.TaskID, t.TenantID, t.DeviceID, t.TaskKey, t.Revision, t.BurstRoute)
}
func (t *planV2Trace) breakBurst() {
	if t.BurstRoute != nil {
		t.BurstBroken = true
	}
	t.BurstRoute = nil
	t.BurstSample = nil
}
func (c *controlPlane) liveBurst(ctx context.Context, tx *sql.Tx, t *planV2Trace) bool {
	b := t.BurstRoute
	if b == nil || t.Revision != 1 || t.HadHold || t.Guarded || t.Unresolved != 0 || t.BurstBroken || c.now().UnixMilli() >= b.Deadline {
		return false
	}
	for _, h := range t.TrainerHits {
		if h.Kind == "knowledge" && h.ID == b.Asset && h.Version == b.Version && h.Status == "active" && h.Burst && h.Streak >= 5 &&
			c.trainerConsent(ctx, tx, t, "distill") && c.trainerConsent(ctx, tx, t, "private_reuse") && c.trainerBurstValid(ctx, tx, h) {
			e, ok := c.burstHistory(ctx, tx, t, h, b.Signer)
			return ok && e == b.Edge
		}
	}
	return false
}

// Do not filter unsuccessful, steered or withdrawn outcomes out before
// taking the five most recent runs. Each must qualify independently.
func (c *controlPlane) burstHistory(ctx context.Context, tx *sql.Tx, t *planV2Trace, h trainerHit, signer string) (burstEdge, bool) {
	if h.Kind != "knowledge" || h.Signer != signer || h.Tenant != t.TenantID || h.Device != t.DeviceID {
		return burstEdge{}, false
	}
	n, edge := trainerSuffix(ctx, tx, h, t)
	return edge, n == 5
}

func (c *controlPlane) burstPage(in *planV2Input) string {
	if in.Burst == nil || !validDigest(in.Burst.Page) {
		return ""
	}
	return c.planV2MAC("navigation-page", in.Package, in.Version, in.Burst.Page, in.Controls)
}

// For exact navigation, dynamic values in unrelated rows are not part
// of the target. Bind both ends to app identity and the structural page;
// exact target content and the current safety state are checked separately.
func (c *controlPlane) exactPage(in *planV2Input) string {
	if in.Burst == nil || !in.Burst.ExactText || !validDigest(in.Burst.Page) {
		return ""
	}
	return c.planV2MAC("navigation-structure-v2", in.Package, in.Version, in.Burst.Page)
}

// The device independently attests a guarded, visible navigation control.
// A text hint never supplies a label: it contains only refs in the current
// projection. Reject ambiguity even when only one duplicate is actionable.
func (c *controlPlane) exactNavigationMAC(in *planV2Input, n planV2Node) string {
	if !in.Burst.ExactText || !n.Clickable || n.Checked != nil || n.Editable || n.Scrollable ||
		planV2Resource(in.Package, n.Resource) == "" || n.Surface == "disabled" || n.Surface == "heading" || !slices.Contains(in.Burst.NavigationText, n.Ref) {
		return ""
	}
	label := strings.Join(strings.Fields(n.Text), " ")
	if label == "" || !planV2Public(label, 160) || planV2Protected.MatchString(label+" "+n.Resource) {
		return ""
	}
	for _, other := range in.Controls {
		if other.Ref != n.Ref && strings.Join(strings.Fields(other.Text), " ") == label {
			return ""
		}
	}
	// Preserve case, punctuation and numbers. No plaintext (or unkeyed
	// digest of a short label) crosses the persistent learning boundary.
	n.Text = label
	n.Ref = ""
	return c.planV2MAC("navigation-exact-v2", in.Package, in.Version, n)
}

func (c *controlPlane) navEdge(in *planV2Input, a planV2Action) *burstEdge {
	if c.burstPage(in) == "" || (a.Type != "scroll" && a.Type != "tap") || !slices.Contains(in.Capabilities, a.Type) {
		return nil
	}
	for i, n := range in.Controls {
		if n.Ref != a.Ref || n.Checked != nil || n.Editable || !planV2Ref.MatchString(n.Ref) {
			continue
		}
		if a.Type == "tap" && (!n.Clickable || n.Scrollable) || a.Type == "scroll" && !n.Scrollable {
			return nil
		}
		slot, err := strconv.Atoi(n.Ref[1:])
		if err != nil || slot <= 0 {
			return nil
		}
		if a.Type == "tap" && in.Burst.ExactText {
			mac := c.exactNavigationMAC(in, n)
			if mac == "" {
				return nil
			}
			return &burstEdge{ExactText: true, Page: in.Burst.Page, BeforeMAC: c.exactPage(in), Index: i, Slot: slot - 1, TargetMAC: mac, Type: a.Type}
		}
		if !slices.Contains(in.Burst.Navigation, n.Ref) {
			return nil
		}
		n.Ref = ""
		return &burstEdge{Page: in.Burst.Page, BeforeMAC: c.burstPage(in), Index: i, Slot: slot - 1, TargetMAC: c.planV2MAC("navigation-target", in.Package, in.Version, n), Type: a.Type, Direction: a.Direction}
	}
	return nil
}

func (c *controlPlane) continueBurst(ctx context.Context, in *planV2Input, run *planV2Run) (a planV2Action, ok bool) {
	t := &run.Trace
	b := t.BurstRoute
	if b == nil {
		return
	}
	defer func() {
		if !ok {
			t.breakBurst()
		}
	}()
	if in.Step != 2 || in.ResumeOf != "" || in.ResumeHeld || in.RevisionNote != "" || in.GoalRevision != 1 || in.Receipt == nil || in.Receipt.ActionID != b.LaunchID ||
		in.Receipt.Result != "APPLIED" || in.Burst == nil || !hmac.Equal([]byte(in.Burst.Ticket), []byte(c.burstTicket(t))) || t.Unchanged || t.PagePeriod != 0 ||
		b.Edge.Index < 0 || b.Edge.Index >= len(in.Controls) || run.Session == nil || run.Session.Replans != 0 {
		return
	}
	app, found := in.foregroundApp()
	if !found || app.Signer != b.Signer || app.Package != t.EntryPackage || app.Version != t.EntryVersion || app.System == nil {
		return
	}
	matched := false
	for _, h := range t.TrainerHits {
		if h.ID == b.Asset && h.Version == b.Version && h.Kind == "knowledge" && h.ROM == in.ROMFamily && h.AndroidAPI == in.AndroidAPI && (h.Scope == "system") == *app.System {
			matched = true
		}
	}
	if !matched {
		return
	}
	expected := b.Edge
	expected.AfterMAC = ""
	action := planV2Action{Type: expected.Type, Direction: expected.Direction, Ref: in.Controls[expected.Index].Ref}
	edge := c.navEdge(in, action)
	if edge == nil || *edge != expected {
		return
	}
	tx, err := c.store.db.BeginTx(ctx, nil)
	if err != nil {
		return
	}
	defer tx.Rollback()
	if !c.liveBurst(ctx, tx, t) {
		return
	}
	projected := *run
	projected.Offered = in
	if c.checkPlanV2Action(in, &projected, action) != "" {
		return
	}
	run.Hint = c.trainerLiveHint(ctx, tx, t)
	if run.Hint == "" {
		return
	}
	run.Offered = in
	run.Pending.AuditResource = planV2Resource(in.Package, in.Controls[expected.Index].Resource)
	return action, true
}

func (c *controlPlane) issueBurst(ctx context.Context, tx *sql.Tx, in *planV2Input, run *planV2Run, out *planV2Output) {
	t := &run.Trace
	// Android also maps missing capability/evidence to NO_PATH. Only seal
	// the candidate on this same reservation, not after an outage or resume.
	if in.Step == 3 && t.BurstAdmission == "no_effect_candidate" && t.Unchanged && in.Receipt != nil &&
		in.ResumeOf == "" && !in.ResumeHeld && in.RevisionNote == "" &&
		out.Type == "fail" && out.Reason == "NO_SAFE_PATH" && !run.Pending.CycleStop {
		t.BurstAdmission = "no_effect_observed"
	}
	if in.Step > 2 || in.Burst == nil || !t.Durable || t.Revision != 1 || t.HadHold || t.Guarded || in.ResumeOf != "" || in.ResumeHeld || t.BurstBroken || run.Pending.CycleStop {
		return
	}
	if in.Step == 1 && out.Type == "open_app" && validDigest(in.Burst.Page) {
		app, ok := in.app(out.Package)
		if !ok {
			return
		}
		for _, h := range t.TrainerHits {
			if h.Kind != "knowledge" || !h.Burst || h.Status != "active" || h.Streak < 5 || h.Package != out.Package || h.Signer != app.Signer || h.AppVersion != app.Version || h.ROM != in.ROMFamily || h.AndroidAPI != in.AndroidAPI {
				continue
			}
			e, ok := c.burstHistory(ctx, tx, t, h, app.Signer)
			if !ok || e.Type == "tap" && e.ExactText != in.Burst.ExactText {
				continue
			}
			t.BurstRoute = &burstRoute{Edge: e, Asset: h.ID, Version: h.Version, Signer: h.Signer, LaunchID: run.Pending.ID, Deadline: c.now().Add(planV2TTL).UnixMilli()}
			if c.liveBurst(ctx, tx, t) {
				break
			}
			t.BurstRoute = nil
		}
	}
	if in.Step == 2 && in.Burst.ExactText {
		switch {
		case out.Type != "tap":
			t.BurstAdmission = "not_tap"
		case !slices.Contains(in.Burst.NavigationText, out.Ref):
			t.BurstAdmission = "not_offered"
		default:
			t.BurstAdmission = "not_eligible"
		}
	}
	if in.Step == 2 && t.TrainerContext != nil && len(t.Steps) == 1 && t.Steps[0].ActionType == "open_app" && t.Steps[0].Result == "APPLIED" &&
		t.Steps[0].AppPackage == in.Package && !t.Unchanged && t.PagePeriod == 0 && c.trainerConsent(ctx, tx, t, "distill") {
		for _, h := range t.TrainerHits {
			if h.Kind == "knowledge" && h.Package == in.Package && h.Signer == t.SigningDigest && h.AppVersion == in.Version && h.ROM == in.ROMFamily && h.AndroidAPI == in.AndroidAPI {
				t.BurstSample = c.navEdge(in, out.planV2Action)
				if t.BurstSample != nil && t.BurstSample.ExactText {
					t.BurstAdmission = "sampled"
				}
			}
		}
	}
	if b := t.BurstRoute; b != nil {
		e := b.Edge
		slot := e.Slot
		if e.ExactText {
			// Never advertise a historical slot as an executable reference.
			slot = -1
			if in.Step == 2 && t.BurstSample != nil {
				slot = t.BurstSample.Slot
			}
		}
		out.Burst = &burstWire{ExactText: e.ExactText, Position: in.Step, Ticket: c.burstTicket(t), Page: e.Page, Index: slot, Type: e.Type, Direction: e.Direction}
	}
}

func (c *controlPlane) receiveBurst(in *planV2Input, run *planV2Run) {
	t := &run.Trace
	if t.BurstRoute == nil && (t.BurstSample == nil || run.Step != 2) {
		return
	}
	if in.Receipt.Result != "APPLIED" || !run.Pending.Checked || in.RevisionNote != "" || in.ResumeHeld || in.GoalRevision != 1 || in.Burst == nil {
		if t.BurstSample != nil && t.BurstSample.ExactText {
			t.BurstAdmission = "receipt_not_eligible"
			// The new authenticated frame has already passed replay and
			// foreground checks. Compare its native structure before clearing
			// the live route. A NO_EFFECT assertion alone proves nothing.
			if b := t.BurstRoute; b != nil && run.Step == 2 && in.Step == 3 &&
				run.Pending.Action == "tap" && run.Pending.Checked && in.Receipt.ActionID == run.Pending.ID &&
				in.Receipt.Result == "NO_CHANGE" && in.Receipt.Reason == "NO_EFFECT" &&
				in.GoalRevision == 1 && in.RevisionNote == "" && !in.ResumeHeld && in.ResumeOf == "" && !in.visual() &&
				in.Package == t.EntryPackage && in.Version == t.EntryVersion && t.SigningDigest == b.Signer &&
				len(in.Controls) > 0 && c.now().UnixMilli() < b.Deadline {
				before := b.Edge
				before.AfterMAC = ""
				if *t.BurstSample == before && validDigest(before.BeforeMAC) && c.exactPage(in) == before.BeforeMAC {
					t.BurstAdmission = "no_effect_candidate"
				}
			}
		}
		t.breakBurst()
		return
	}
	if run.Step == 1 {
		if run.Pending.OpenPackage != in.Package {
			t.breakBurst()
		}
		return
	}
	after := c.burstPage(in)
	if t.BurstSample != nil && t.BurstSample.ExactText {
		after = c.exactPage(in)
	}
	if t.BurstSample == nil || after == "" || after == t.BurstSample.BeforeMAC {
		if t.BurstSample != nil && t.BurstSample.ExactText {
			t.BurstAdmission = "after_not_distinct"
		}
		t.breakBurst()
		return
	}
	t.BurstSample.AfterMAC = after
	if t.BurstSample.ExactText {
		t.BurstAdmission = "confirmed"
	}
	if b := t.BurstRoute; b != nil {
		if *t.BurstSample != b.Edge {
			t.breakBurst()
			return
		}
		t.BurstExecuted = true
		t.BurstRoute = nil
	}
}
