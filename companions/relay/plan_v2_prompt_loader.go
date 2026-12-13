package main

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"log"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
)

// v4.4 C05-2: hot-reloadable prompt bundle. Reads are lock-free via an atomic
// pointer; a corrupt or SHA256-mismatched file falls back to the built-in default
// and logs a warning rather than crashing the planner. No per-app hardcoding.
type PromptBundle struct {
	Version string `json:"version"`
	System  string `json:"system"`
	SHA256  string `json:"sha256"`
}

const defaultPromptSystem = "你是 Mika 的通用任务规划器。仅依据客观证据判定完成，打开应用不等于完成；" +
	"尊重用户撤销与追加；禁止对单一应用写死固定点击流程；私密槽位仅在端侧注入。"

func defaultPromptBundle() PromptBundle {
	sum := sha256.Sum256([]byte(defaultPromptSystem))
	return PromptBundle{Version: "builtin", System: defaultPromptSystem, SHA256: hex.EncodeToString(sum[:])}
}

var activePrompt atomic.Pointer[PromptBundle]

func init() {
	b := defaultPromptBundle()
	activePrompt.Store(&b)
}

// currentPrompt returns the active bundle with a lock-free read.
func currentPrompt() PromptBundle {
	if p := activePrompt.Load(); p != nil {
		return *p
	}
	return defaultPromptBundle()
}

// loadPromptBundle reads dir/prompt.json plus an optional dir/prompt.sha256 sidecar.
// On any read/parse/integrity failure it returns the built-in default (and a non-nil
// error describing the fallback) so callers can log a warning and keep serving.
func loadPromptBundle(dir string) (PromptBundle, error) {
	fallback := func(reason string) (PromptBundle, error) {
		log.Printf("mika: prompt bundle fallback to builtin: %s", reason)
		return defaultPromptBundle(), fmt.Errorf("prompt fallback: %s", reason)
	}
	raw, err := os.ReadFile(filepath.Join(dir, "prompt.json"))
	if err != nil {
		return fallback(err.Error())
	}
	var b PromptBundle
	if err := json.Unmarshal(raw, &b); err != nil {
		return fallback("invalid json: " + err.Error())
	}
	if strings.TrimSpace(b.System) == "" {
		return fallback("empty system prompt")
	}
	sum := sha256.Sum256([]byte(b.System))
	got := hex.EncodeToString(sum[:])
	want := strings.TrimSpace(b.SHA256)
	if side, err := os.ReadFile(filepath.Join(dir, "prompt.sha256")); err == nil {
		want = strings.TrimSpace(string(side))
	}
	if want != "" && !strings.EqualFold(want, got) {
		return fallback("sha256 mismatch")
	}
	b.SHA256 = got
	if b.Version == "" {
		b.Version = "hot"
	}
	return b, nil
}

// hotReloadPrompt loads a bundle from dir and atomically publishes it on success.
func hotReloadPrompt(dir string) error {
	b, err := loadPromptBundle(dir)
	if err != nil {
		return err
	}
	activePrompt.Store(&b)
	return nil
}