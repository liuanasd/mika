package main

import (
	"context"
	"database/sql"
	"os"

	"github.com/wangzan101/Mika/companions/relay/internal/seedpublic"
)

// Set only by the server operator, never by a task, handset, downloaded
// bundle or a learning decision. No configured directory means no lookup.
var seedPublicDir = os.Getenv("MIKA_SEED_PUBLIC_DIR")

func (c *controlPlane) planV2ExternalSeed(ctx context.Context, t planV2Trace) seedpublic.Advice {
	// Do not read administrative assets from a privileged Relay process.
	if os.Geteuid() == 0 || !t.ExternalSeedEligible || t.LearningAllowed || t.ReuseAllowed || t.LearningEpoch != 0 ||
		t.State != stateRunning || t.Guarded || t.Unresolved != 0 || t.Revision != 1 || ctx.Err() != nil {
		return seedpublic.Advice{}
	}
	// Stage groups, not a workflow: no goal matching, app names, coordinates,
	// action arguments or expected answers. A cold run stays cold. Never
	// change an experiment's source release part way through the task.
	priority := []string{"exploration planning", "operation perception"}
	if n := len(t.Steps); n != 0 {
		last := t.Steps[n-1]
		if last.ExternalSeedRelease == "" || last.Result != "APPLIED" {
			return seedpublic.Advice{}
		}
		switch {
		case last.BeforeAnchor != "" && last.BeforeAnchor == last.PageAnchor:
			priority = []string{"recovery", "evaluation planning"}
		case last.ActionType == "input_text":
			priority = []string{"evaluation", "perception planning"}
		case last.ActionType == "open_app" || t.PageAnchor == "":
			priority = []string{"perception exploration", "operation planning"}
		default:
			priority = []string{"evaluation planning", "perception operation"}
		}
	}
	a := seedpublic.Lookup(ctx, seedPublicDir, c.now().Unix(), priority)
	if a.Text == "" || !planV2Public(a.Text, 800) || (len(t.Steps) > 0 && a.Release != t.Steps[0].ExternalSeedRelease) {
		return seedpublic.Advice{}
	}
	return a
}

func (c *controlPlane) planV2LiveAdvice(ctx context.Context, tx *sql.Tx, run *planV2Run) string {
	if release := run.Pending.ExternalSeedRelease; release != "" {
		current := c.planV2ExternalSeed(ctx, run.Trace)
		if current.Release != release {
			return ""
		}
		return current.Text
	}
	if len(run.Trace.TrainerHits) > 0 || run.Trace.TrainerExpIntent != "" {
		return c.trainerLiveHint(ctx, tx, &run.Trace)
	}
	return planV2HintTx(ctx, tx, run.Trace)
}

func (c *controlPlane) planV2AdviceMAC(run *planV2Run, hint string) string {
	if release := run.Pending.ExternalSeedRelease; release != "" {
		return c.planV2MAC("external-seed-advice", run.Trace.TaskID, release, hint)
	}
	return c.planV2MAC("advice", run.Trace.TaskID, hint)
}
