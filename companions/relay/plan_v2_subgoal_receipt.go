package main

import (
	"regexp"
	"slices"
	"strings"
)

const (
	maxTrackedSubgoals       = 64
	maxSubgoalDedupKeys      = 512
	subgoalReceiptVerified   = "VERIFIED"
	subgoalReceiptDuplicate  = "DUPLICATE"
	subgoalReceiptFailed     = "FAILED"
)

var subgoalIDPattern = regexp.MustCompile(`^[A-Za-z0-9._:-]{1,64}$`)

// subgoalReceiptV1 is a generic, app-agnostic multi-subgoal progress and
// deduplication receipt sent by the device on authenticated step receipts.
type subgoalReceiptV1 struct {
	SubgoalID     string `json:"subgoal_id"`
	EntityKey     string `json:"entity_key"`
	Status        string `json:"status"`
	RequiredCount int    `json:"required_count,omitempty"`
	Cancelled     bool   `json:"cancelled,omitempty"`
}

type subgoalProgressV1 struct {
	ID            string   `json:"id"`
	RequiredCount int      `json:"required_count"`
	Cancelled     bool     `json:"cancelled,omitempty"`
	VerifiedKeys  []string `json:"verified_keys,omitempty"`
}

func (r *subgoalReceiptV1) valid() bool {
	if r == nil {
		return true
	}
	id := strings.TrimSpace(r.SubgoalID)
	key := strings.TrimSpace(r.EntityKey)
	if !subgoalIDPattern.MatchString(id) || id != r.SubgoalID {
		return false
	}
	if key == "" || key != r.EntityKey || len(key) > 128 || !planV2Public(key, 128) {
		return false
	}
	if r.RequiredCount < 0 || r.RequiredCount > maxSubgoalDedupKeys {
		return false
	}
	return r.Status == subgoalReceiptVerified || r.Status == subgoalReceiptDuplicate || r.Status == subgoalReceiptFailed
}

// recordSubgoalReceipt records an authenticated, deduplicated entity receipt
// into the task trace. Duplicate entity keys are idempotently ignored and never
// double-counted across retries or 8-hour session rollovers.
func (t *planV2Trace) recordSubgoalReceipt(r *subgoalReceiptV1) bool {
	if r == nil || !r.valid() {
		return false
	}
	idx := -1
	for i := range t.Subgoals {
		if t.Subgoals[i].ID == r.SubgoalID {
			idx = i
			break
		}
	}
	if idx < 0 {
		if len(t.Subgoals) >= maxTrackedSubgoals {
			return false
		}
		req := r.RequiredCount
		if req < 1 {
			req = 1
		}
		t.Subgoals = append(t.Subgoals, subgoalProgressV1{
			ID:            r.SubgoalID,
			RequiredCount: req,
			Cancelled:     r.Cancelled,
		})
		idx = len(t.Subgoals) - 1
	} else {
		if r.RequiredCount > 0 {
			t.Subgoals[idx].RequiredCount = r.RequiredCount
		}
		if r.Cancelled {
			t.Subgoals[idx].Cancelled = true
		}
	}
	if r.Status != subgoalReceiptVerified {
		return false
	}
	entry := &t.Subgoals[idx]
	if slices.Contains(entry.VerifiedKeys, r.EntityKey) {
		return false
	}
	if len(entry.VerifiedKeys) >= maxSubgoalDedupKeys {
		return false
	}
	entry.VerifiedKeys = append(entry.VerifiedKeys, r.EntityKey)
	return true
}

func (t *planV2Trace) subgoalVerdict() (verdict string, hasSubgoals bool) {
	if len(t.Subgoals) == 0 {
		return "", false
	}
	items := make([]GoalSubItem, 0, len(t.Subgoals))
	active := false
	for _, s := range t.Subgoals {
		if !s.Cancelled {
			active = true
		}
		items = append(items, GoalSubItem{
			ID:            s.ID,
			RequiredCount: s.RequiredCount,
			VerifiedCount: len(s.VerifiedKeys),
			Cancelled:     s.Cancelled,
		})
	}
	if !active {
		return stateCancelled, true
	}
	v, _ := verifyTerminalEvidence(items)
	return v, true
}
