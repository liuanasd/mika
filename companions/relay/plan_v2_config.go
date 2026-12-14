package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"log"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
)

// The protected document selects two *aliases* at the existing loopback
// New-API endpoint. No URL, HTTP header, executable template or credential
// is read from the document or the phone.
const planV2GatewayBytes = 8 << 10

type planV2Routes struct {
	primary, backup planV2Capabilities
	visual          []planV2Capabilities
}

func defaultPlanV2Routes() *planV2Routes {
	p, _ := planV2DefaultProfile(defaults3A.Planner)
	b, _ := planV2DefaultProfile(defaults3A.Fast)
	return &planV2Routes{primary: p, backup: b}
}

func (r *planV2Routes) profile(model string) (planV2Capabilities, bool) {
	if r != nil && model != "" {
		switch model {
		case r.primary.name:
			return r.primary, true
		case r.backup.name:
			return r.backup, true
		}
	}
	return planV2Capabilities{}, false
}

func (r *planV2Routes) budget(model string) (int, int) {
	p, _ := r.profile(model)
	return p.window, p.output
}

// Reload on the next real planning decision, without a watcher or timer.
// Keep the lock only across a small local read + parse. Snapshots are never
// mutated, so simultaneous retries cannot observe half a route change.
type planV2Gateway struct {
	activePrompt atomic.Pointer[PromptBundle]
	promptState  string
	mu           sync.Mutex
	path         string
	live         *planV2Routes
	hash         [sha256.Size]byte
	external     bool
	state        string
}

func newPlanV2Gateway(path string) *planV2Gateway {
	abs, err := filepath.Abs(path)
	if path == "" || err != nil {
		abs = ""
	}
	g := &planV2Gateway{path: abs, live: defaultPlanV2Routes()}
	g.snapshot()
	g.planningPrompt()
	return g
}

func (g *planV2Gateway) snapshot() *planV2Routes {
	if g == nil {
		return defaultPlanV2Routes()
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	raw, err := readPlanV2Gateway(g.path)
	state := "rejected_keep_last_good"
	changed := false
	switch {
	case errors.Is(err, os.ErrNotExist) && !g.external:
		state = "defaults"
	case err == nil:
		sum := sha256.Sum256(raw)
		if g.external && sum == g.hash {
			state = "active"
		} else if next, ok := parsePlanV2Gateway(raw); ok {
			g.live, g.hash, g.external = next, sum, true
			state, changed = "active", true
		}
	}
	if changed || g.state != state {
		g.state = state
		// Digest of accepted bytes only. Never log raw config or errors.
		id := "builtin"
		if g.external {
			id = hex.EncodeToString(g.hash[:])
		}
		p, b := g.live.primary, g.live.backup
		log.Printf("plan_v2_gateway state=%s active_sha256=%s primary_context=%d backup_context=%d primary_reasoning=%t backup_reasoning=%t primary_vision=%t backup_vision=%t",
			state, id, p.window, b.window, p.reasoning, b.reasoning, p.vision, b.vision)
	}
	return g.live
}

var planV2ModelAlias = regexp.MustCompile("^[A-Za-z0-9][A-Za-z0-9._:+/@-]{0,127}$")

func parsePlanV2Gateway(raw []byte) (*planV2Routes, bool) {
	var version int
	var r planV2Routes
	d := json.NewDecoder(bytes.NewReader(raw))
	err := readRunObject(d, func(key string) error {
		switch key {
		case "version":
			return d.Decode(&version)
		case "primary":
			return decodePlanV2Profile(d, &r.primary)
		case "backup":
			return decodePlanV2Profile(d, &r.backup)
		case "vision_routes":
			if tok, e := d.Token(); e != nil || tok != json.Delim('[') {
				return errPlanCapability
			}
			for d.More() {
				var profile planV2Capabilities
				if len(r.visual) >= 2 || decodePlanV2Profile(d, &profile) != nil || !profile.vision {
					return errPlanCapability
				}
				r.visual = append(r.visual, profile)
			}
			if tok, e := d.Token(); e != nil || tok != json.Delim(']') {
				return errPlanCapability
			}
			return nil
		default:
			return errPlanCapability
		}
	})
	if err != nil || version != 1 || r.primary.name == "" || r.backup.name == "" || r.primary.name == r.backup.name {
		return nil, false
	}
	aliases := map[string]bool{r.primary.name: true, r.backup.name: true}
	for _, p := range r.visual {
		if aliases[p.name] {
			return nil, false
		}
		aliases[p.name] = true
	}
	_, err = d.Token()
	return &r, err == io.EOF
}

func decodePlanV2Profile(d *json.Decoder, p *planV2Capabilities) error {
	var format, field string
	// No inherited fields across generations. Disallow null, duplicates
	// (including escaped keys), case aliases, unknown and partial profiles.
	fields := map[string]any{
		"model": &p.name, "context_tokens": &p.window, "output_tokens": &p.output,
		"format": &format, "output_field": &field, "reasoning": &p.reasoning, "vision": &p.vision,
	}
	err := readRunObject(d, func(key string) error {
		// Optional pair. An alias alone cannot prove that two New-API
		// routes use different backends or underlying models.
		if key == "backend_id" || key == "model_id" {
			var id string
			if d.Decode(&id) != nil || !planV2ModelAlias.MatchString(id) || strings.Contains(id, "//") ||
				strings.HasPrefix(strings.ToLower(id), "sk-") {
				return errPlanCapability
			}
			if key == "backend_id" {
				p.backendID = id
			} else {
				p.modelID = id
			}
			return nil
		}
		// This field is optional, but never inherited or implicitly enabled.
		// Reading a positive integer also rejects null and non-integers.
		if key == "empty_retry_reasoning_effort" {
			if d.Decode(&p.emptyRetryEffort) != nil || (p.emptyRetryEffort != "low" && p.emptyRetryEffort != "minimal" && p.emptyRetryEffort != "none") {
				return errPlanCapability
			}
			return nil
		}
		if key == "empty_retry_output_tokens" {
			if d.Decode(&p.emptyRetryOutput) != nil || p.emptyRetryOutput < 128 || p.emptyRetryOutput > 2048 {
				return errPlanCapability
			}
			return nil
		}
		dst, ok := fields[key]
		var value json.RawMessage
		if !ok || d.Decode(&value) != nil || bytes.Equal(value, []byte("null")) || json.Unmarshal(value, dst) != nil {
			return errPlanCapability
		}
		delete(fields, key)
		return nil
	})
	if err != nil || len(fields) != 0 || (p.backendID == "") != (p.modelID == "") || !planV2ModelAlias.MatchString(p.name) || strings.Contains(p.name, "//") ||
		strings.HasPrefix(strings.ToLower(p.name), "sk-") || p.window < 1024 || p.window > 65536 ||
		p.output < 128 || p.output > 1024 || p.output >= p.window ||
		(p.emptyRetryOutput != 0 && (p.emptyRetryOutput < p.output || p.emptyRetryOutput >= p.window)) ||
		(format != "text" && format != "json_object") ||
		(field != "max_tokens" && field != "max_completion_tokens") {
		return errPlanCapability
	}
	p.jsonObject, p.completionOnly = format == "json_object", field == "max_completion_tokens"
	return nil
}
