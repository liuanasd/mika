package seedpublic

import (
	"context"
	"strings"
	"unicode/utf8"
)

// The text is authored by Mika. Neither the model nor the handset sees
// dataset text, examples, support counts, identifiers or executable content.
type lesson struct{ key, description string }

var lessons = map[string]lesson{
	"evaluation":  {"verify_outcome", "A visible result and an independently checked state change carry more evidence than an attempted action."},
	"exploration": {"inspect_unseen_state", "A new surface can expose unfamiliar affordances; a missing example does not imply a missing capability."},
	"operation":   {"ground_before_action", "The current role and visible state of a control matter more than its position or a previous layout."},
	"perception":  {"distinguish_controls", "Similar labels can belong to different controls; the current context and role distinguish them."},
	"planning":    {"replan_from_observation", "A change of page can invalidate assumptions about what remains possible."},
	"recovery":    {"check_before_retry", "An unchanged surface is not proof that a prior operation had no effect; retrying can duplicate it."},
}

type publication struct {
	Source source `json:"source"`
	Review string `json:"review_sha256"`
	At     int64  `json:"at"`
}

type snapshot struct {
	Schema    string        `json:"schema"`
	Epoch     uint64        `json:"epoch"`
	Published []publication `json:"published"`
}

const publishedSchema = "mika.seed.publications.v2"

type Advice struct {
	Text string
	// Bind the advice to a particular reviewed release, not just its text.
	Release string
}

type rank struct {
	quality, support int
}

// Lookup is deliberately independent of user text, app identity, task ID,
// scores of evaluation tasks and private learning consent. Re-read the seal
// and publication file on each use; no cached fallback to stale advice.
func Lookup(ctx context.Context, dir string, now int64, priority []string) Advice {
	if dir == "" || ctx.Err() != nil {
		return Advice{}
	}
	b, err := readPublished(dir)
	var snap snapshot
	if err != nil || ctx.Err() != nil || !decode(b, &snap) || snap.Schema != publishedSchema || snap.Epoch == 0 ||
		len(snap.Published) < 1 || len(snap.Published) > 9 {
		return Advice{}
	}
	selected := make(map[string]rank)
	prev := ""
	for _, pub := range snap.Published {
		s := pub.Source
		if s.Name <= prev || !s.valid() || !validHash(pub.Review, 64) || pub.At <= 0 || pub.At > now {
			return Advice{}
		}
		prev = s.Name
		if now-pub.At >= authorityLifetime {
			continue
		}
		for _, c := range s.Concepts {
			old := selected[c.Category]
			if s.Quality > old.quality || s.Quality == old.quality && c.Support > old.support {
				selected[c.Category] = rank{s.Quality, c.Support}
			}
		}
	}
	// Use only primitives relevant to this stage, at most two. The
	// evidence rank breaks ties within a stage, never prescribes a path.
	lines := make([]string, 0, 2)
	for _, group := range priority {
		best := ""
		var top rank
		for _, k := range strings.Fields(group) {
			r, ok := selected[k]
			if ok && (best == "" || r.quality > top.quality || r.quality == top.quality && r.support > top.support) {
				best = k
				top = r
			}
		}
		if best != "" {
			lines = append(lines, lessons[best].description)
			delete(selected, best)
			if len(lines) == 2 {
				break
			}
		}
	}
	text := strings.Join(lines, " ")
	if text == "" || utf8.RuneCountInString(text) > 800 || ctx.Err() != nil {
		return Advice{}
	}
	return Advice{Text: text, Release: sha(b)}
}
