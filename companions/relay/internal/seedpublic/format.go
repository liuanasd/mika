// Package seedpublic deals only in aggregate, non-executable public concepts.
// It has no access to control.db, user observations, model clients or actions.
package seedpublic

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"strings"
)

const (
	namespace               = "external_public_review"
	maxBundle               = 16 << 10
	maxRegistry             = 2 << 20
	authorityLifetime int64 = 30 * 24 * 60 * 60
)

var refused = errors.New("seed: untrusted input or invalid transition")

type bundle struct {
	Schema    string   `json:"schema"`
	Namespace string   `json:"namespace"`
	State     string   `json:"state"`
	Published int      `json:"published"`
	Sources   []source `json:"sources"`
}

type source struct {
	Name            string    `json:"source"`
	Revision        string    `json:"revision"`
	License         string    `json:"license"`
	SHA             string    `json:"sha256"`
	LicenseVerified bool      `json:"license_verified"`
	PrivacyChecked  bool      `json:"privacy_checked"`
	EvalIsolated    bool      `json:"eval_isolated"`
	Accepted        int       `json:"accepted_rows"`
	Quality         int       `json:"quality"`
	Concepts        []concept `json:"concepts"`
}

type concept struct {
	Category string `json:"category"`
	Concept  string `json:"concept"`
	Support  int    `json:"support_rows"`
}

func sha(b []byte) string {
	h := sha256.Sum256(b)
	return hex.EncodeToString(h[:])
}

func validHash(s string, size int) bool {
	if len(s) != size || s == strings.Repeat("0", size) || strings.ToLower(s) != s {
		return false
	}
	_, err := hex.DecodeString(s)
	return err == nil
}

// Canonical compact UTF-8 plus LF; all values are closed enums, lower-case
// digests, bools or bounded integers. Reject aliases, duplicate/missing keys,
// extra instructions, escapes, coordinates and nested extensions.
func encode(v any) []byte {
	b, err := json.Marshal(v)
	if err != nil {
		return nil
	}
	return append(b, '\n')
}

func decode(b []byte, v any) bool {
	return len(b) > 0 && json.Unmarshal(b, v) == nil && bytes.Equal(b, encode(v))
}

// This is a wire vocabulary, NOT a grant. The separate administration tool
// also pins the exact reviewed bundle and provenance digest at intake and
// manual release. No source can promote by setting a flag in its bundle.
func (s source) valid() bool {
	switch s.Name {
	case "ui_genie_agent_16k", "ui_genie_rm_517k", "uni_gui_openmobile", "droidtask",
		"gui_odyssey", "openmobile_data_v2", "androidcontrol", "android_in_the_wild", "aguvis_stage2":
	default:
		return false
	}
	switch s.License {
	case "CC-BY-4.0", "Apache-2.0", "MIT":
	default:
		return false
	}
	if (!validHash(s.Revision, 40) && !validHash(s.Revision, 64)) ||
		!validHash(s.SHA, 64) || !s.LicenseVerified || !s.PrivacyChecked || !s.EvalIsolated ||
		s.Accepted < 1 || s.Accepted > 10_000_000 || s.Quality < 0 || s.Quality > 100 ||
		len(s.Concepts) < 1 || len(s.Concepts) > len(lessons) {
		return false
	}
	previous := ""
	for _, c := range s.Concepts {
		l, ok := lessons[c.Category]
		if !ok || c.Category <= previous || c.Concept != l.key || c.Support < 1 || c.Support > s.Accepted {
			return false
		}
		previous = c.Category
	}
	return true
}

// A repack, changed label or different revision cannot resurrect an already
// revoked aggregate with the same source and provenance digest.
func (s source) id() string {
	return sha([]byte(namespace + "\x00" + s.Name + "\x00" + s.SHA))
}

func parse(b []byte, pin string) (bundle, error) {
	var v bundle
	if len(b) > maxBundle || !validHash(pin, 64) || sha(b) != pin || !decode(b, &v) ||
		v.Schema != "mika.seed.v2" || v.Namespace != namespace || v.State != "candidate" ||
		v.Published != 0 || len(v.Sources) < 1 || len(v.Sources) > 9 {
		return bundle{}, refused
	}
	previous := ""
	for _, s := range v.Sources {
		if s.Name <= previous || !s.valid() {
			return bundle{}, refused
		}
		previous = s.Name
	}
	return v, nil
}
