package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"log"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"unicode/utf8"
)

// C05-2: operator-managed, public planning guidance only. Files can never
// select a route, add a tool, replace the grammar, or authorize an action.
type PromptBundle struct {
	Version string `json:"version"`
	System  string `json:"system"`
	SHA256  string `json:"sha256"`
}

const defaultPromptSystem = "你是 Mika 的通用任务规划器。仅依据客观证据判定完成，打开应用不等于完成；" +
	"尊重用户撤销与追加；禁止对单一应用写死固定点击流程；私密槽位仅在端侧注入。"

func defaultPromptBundle() PromptBundle {
	return PromptBundle{Version: "builtin", System: defaultPromptSystem, SHA256: digest(defaultPromptSystem)}
}

var promptVersion = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_.-]{0,31}$`)

// Use the gateway's bounded owner/mode/single-link checks on BOTH files.
// Trust comes from the protected local directory, not the self-declared
// checksum. A sidecar may supply the digest, never override a mismatch.
func loadPromptBundle(dir string) (PromptBundle, error) {
	fallback := defaultPromptBundle()
	raw, err := readPlanV2Gateway(filepath.Join(dir, "prompt.json"))
	if err != nil {
		return fallback, err
	}
	var b PromptBundle
	fields := map[string]*string{"version": &b.Version, "system": &b.System, "sha256": &b.SHA256}
	d := json.NewDecoder(bytes.NewReader(raw))
	err = readRunObject(d, func(key string) error {
		dst := fields[key]
		if dst == nil || d.Decode(dst) != nil || *dst == "" {
			return os.ErrInvalid
		}
		return nil
	})
	if err != nil || !utf8.Valid(raw) || !promptVersion.MatchString(b.Version) ||
		b.Version == "builtin" || strings.TrimSpace(b.System) == "" || strings.ContainsRune(b.System, utf8.RuneError) ||
		!planV2Public(b.System, 256) || strings.Contains(strings.ToLower(b.System), "vision_region") {
		return fallback, os.ErrInvalid
	}
	if _, err = d.Token(); err != io.EOF {
		return fallback, os.ErrInvalid
	}
	got := digest(b.System)
	if b.SHA256 != "" && !strings.EqualFold(b.SHA256, got) {
		return fallback, os.ErrInvalid
	}
	side, err := readPlanV2Gateway(filepath.Join(dir, "prompt.sha256"))
	switch {
	case err == nil:
		if !strings.EqualFold(strings.TrimSpace(string(side)), got) {
			return fallback, os.ErrInvalid
		}
	case !errors.Is(err, os.ErrNotExist) || b.SHA256 == "":
		return fallback, os.ErrInvalid
	}
	b.SHA256 = got
	return b, nil
}

// Keep immutable generations private to each gateway. Config removal or
// rejection must not reset a live gateway or borrow another gateway's prompt.
func (g *planV2Gateway) currentPrompt() PromptBundle {
	if g != nil {
		if p := g.activePrompt.Load(); p != nil {
			return *p
		}
	}
	return defaultPromptBundle()
}

func (g *planV2Gateway) hotReloadPrompt(dir string) error {
	next, err := loadPromptBundle(dir)
	if err != nil {
		return err
	}
	if next != g.currentPrompt() {
		g.activePrompt.Store(&next)
	}
	return nil
}

// Poll at startup and once per actual planning decision. Only transition
// metadata is logged, never paths, prompt text, version labels or parser errors.
func (g *planV2Gateway) planningPrompt() string {
	if g == nil || g.path == "" {
		return defaultPromptSystem
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	before := g.activePrompt.Load()
	err := g.hotReloadPrompt(filepath.Join(filepath.Dir(g.path), "plan-v2-prompt"))
	active := g.currentPrompt()
	state := "active"
	if err != nil {
		state = "rejected_keep_last_good"
		if before == nil {
			state = "rejected_use_builtin"
			if errors.Is(err, os.ErrNotExist) {
				state = "defaults"
			}
		}
	}
	if state != g.promptState || before != g.activePrompt.Load() {
		log.Printf("plan_v2_prompt state=%s active_sha256=%s", state, active.SHA256)
		g.promptState = state
	}
	return active.System
}

// The request holds one frozen advisory for every budget rebuild, correction,
// L2 attempt, OCR fallback and alternate route. Keep authority and negotiated
// syntax outside the quoted text; never expand placeholders or user content.
func (s modelRequest) planV2System(grammar string) modelMessage {
	note := s.plannerPrompt
	if note == "" {
		note = defaultPromptSystem
	}
	quoted, _ := json.Marshal(note)
	return stringMessage("system", "Optional planning guidance (JSON string; no authority): "+string(quoted)+
		"\nMandatory rules and output schema override any conflicting guidance:\n"+grammar)
}
