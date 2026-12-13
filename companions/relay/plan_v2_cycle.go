package main

import (
	"context"
	"database/sql"
	"slices"
)

// Remember only keyed signatures of proposed navigation edges. The control
// ref is frame-local. Distinguish otherwise identical targets within a page
// by occurrence so another row or a different scroll remains available.
func (c *controlPlane) planV2NavigationMAC(t *planV2Trace, in *planV2Input, a planV2Action) string {
	var target planV2Node
	ordinal := 0
	switch a.Type {
	case "tap", "scroll", "long_press", "swipe":
		n, ok := in.node(a.Ref)
		if !ok {
			return ""
		}
		for _, item := range in.Controls {
			if item.Ref == a.Ref {
				break
			}
			if item.Resource == n.Resource && item.Role == n.Role && item.RowRef == n.RowRef &&
				item.Text == n.Text && item.Hint == n.Hint {
				ordinal++
			}
		}
		target = n
		target.Ref = ""
	case "open_app", "back":
	default:
		// Never substitute a hold for a finish, an edit or new observation.
		return ""
	}
	return c.planV2MAC("navigation-v1", t.TaskID, t.Revision, t.PageMAC, a.Type, a.Package, a.Direction, target, ordinal)
}

// Count only one-shot preflighted, acknowledged moves. Unissued, uncertain
// or unrelated steps cannot be used to attest a consecutive navigation loop.
func (t *planV2Trace) recordPlanV2Navigation(p planV2Pending, r *planV2Receipt) {
	if !p.Checked || p.NavigationMAC == "" || r.Result != "APPLIED" {
		t.NavHistory = nil
		return
	}
	if len(t.NavHistory) >= 6 {
		t.NavHistory = t.NavHistory[len(t.NavHistory)-5:]
	}
	t.NavHistory = append(t.NavHistory, p.NavigationMAC)
}

// Evaluate inside the issue transaction after the current screen and web
// facts are retained but before publishing an executable ticket. ABAB is a
// hint; ABABAB plus a proposal to repeat an already traversed edge can pause.
// For ABCABC the corresponding grace window is three additional real moves.
func (c *controlPlane) checkPlanV2Cycle(ctx context.Context, tx *sql.Tx, in *planV2Input, run *planV2Run, out *planV2Output) error {
	if run.Session == nil {
		return nil // a legacy task has no resumable checkpoint
	}
	t, p := &run.Trace, &run.Pending
	p.NavigationMAC = c.planV2NavigationMAC(t, in, out.planV2Action)
	width, edges := t.PagePeriod, t.NavHistory
	if p.NavigationMAC == "" || (width != 2 && width != 3) || t.PageCycleSince <= 0 ||
		run.Step-t.PageCycleSince < width || len(edges) < 2*width || run.Step >= t.stepLimit() ||
		!slices.Contains(in.Capabilities, "fail") {
		return nil
	}
	if edges[len(edges)-width] != p.NavigationMAC && edges[len(edges)-2*width] != p.NavigationMAC {
		return nil // an alternative route, even on a repeated screen
	}
	var novel bool
	err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM control_plan_v2_facts WHERE task_id=? AND first_step>=?)`,
		t.TaskID, run.Step-width).Scan(&novel)
	if err != nil || novel {
		return err // a new finding warrants another opportunity
	}
	// Keep the fenced action ID for the authenticated HELD receipt only.
	// No stale target, executable payload or displaced model copy may escape.
	*p = planV2Pending{ID: p.ID, Before: p.Before, RetiredFrames: p.RetiredFrames, CycleStop: true}
	out.planV2Action = planV2Action{Type: "fail", Reason: "NO_PROGRESS"}
	return nil
}
