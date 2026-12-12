package seedcatalog

import (
	"bytes"
	"encoding/json"
	"io"
)

// A journal is a proposal for the review queue, NOT a trust root. Keep its
// latest SHA-256 independently. Restoring both a journal and its pin from
// the same backup cannot detect rollback, so there is no activation API.
type Journal struct {
	valid  bool
	events []string
}

type wire struct {
	Version int      `json:"version"`
	Index   string   `json:"manifest_sha256"`
	Events  []string `json:"events"`
}

const maxEvents = 128
const maxJournalBytes = 8192

// Genesis is the empty, no-experience view. Never auto-initialize on read,
// restore or digest failure. A previous trusted pin cannot accept a reset.
func Genesis() Journal { return Journal{valid: true, events: []string{}} }

func Open(r io.Reader, expectedSHA string) (Journal, error) {
	var w wire
	if r == nil || len(expectedSHA) != 64 {
		return Journal{}, errRefused
	}
	b, err := io.ReadAll(io.LimitReader(r, maxJournalBytes+1))
	if err != nil || len(b) > maxJournalBytes || digest(b) != expectedSHA ||
		json.Unmarshal(b, &w) != nil || w.Version != 1 || w.Index != manifestSHA ||
		w.Events == nil || len(w.Events) > maxEvents {
		return Journal{}, errRefused
	}
	j := Journal{valid: true, events: w.Events}
	canonical, err := j.Encode()
	if err != nil || !bytes.Equal(canonical, b) {
		return Journal{}, errRefused
	}
	return j, nil
}

func (j Journal) Encode() ([]byte, error) {
	if _, err := j.replay(); err != nil {
		return nil, err
	}
	b, err := json.Marshal(wire{1, manifestSHA, j.events})
	if err != nil || len(b) >= maxJournalBytes {
		return nil, errRefused
	}
	return append(b, '\n'), nil
}

// Propose keeps earlier actions on rollback; no mutable bit, clock change,
// profile selection or version decrease can undo a lineage tombstone.
func (j Journal) Propose(event string) (Journal, error) {
	if !j.valid || len(j.events) >= maxEvents || len(event) > 32 {
		return Journal{}, errRefused
	}
	next := Journal{valid: true, events: append(j.events[:len(j.events):len(j.events)], event)}
	if _, err := next.replay(); err != nil {
		return Journal{}, errRefused
	}
	return next, nil
}

type decision struct {
	profile      int
	prompt, data disposition
}
type disposition uint8

const (
	available disposition = iota
	degraded
	revoked
)

func (d disposition) label() string {
	switch d {
	case available:
		return "offline_only"
	case degraded:
		return "degraded"
	case revoked:
		return "revoked"
	default:
		return "blocked"
	}
}

func (j Journal) replay() (decision, error) {
	var d decision
	if !j.valid || j.events == nil || len(j.events) > maxEvents {
		return d, errRefused
	}
	for i, event := range j.events {
		// Reserve room for both rollbacks and both lineages' irreversible
		// degradation + revocation even if there was excessive review churn.
		if i >= maxEvents-6 && (event == "review_prompt" || event == "review_combined") {
			return decision{}, errRefused
		}
		switch event {
		case "review_prompt":
			if d.profile != 0 || d.prompt != available {
				return decision{}, errRefused
			}
			d.profile = 1
		case "review_combined":
			if d.profile != 1 || d.prompt != available || d.data != available {
				return decision{}, errRefused
			}
			d.profile = 2
		case "rollback":
			if d.profile == 0 {
				return decision{}, errRefused
			}
			d.profile--
		case "degrade_prompt", "degrade_dataset", "revoke_prompt", "revoke_dataset":
			status := &d.prompt
			if event == "degrade_dataset" || event == "revoke_dataset" {
				status = &d.data
			}
			next := degraded
			if event == "revoke_prompt" || event == "revoke_dataset" {
				next = revoked
			}
			if *status >= next {
				return decision{}, errRefused
			}
			*status = next
			if d.profile == 2 && d.data != available {
				d.profile = 1
			}
			if d.prompt != available {
				d.profile = 0
			}
		default:
			return decision{}, errRefused
		}
	}
	return d, nil
}
