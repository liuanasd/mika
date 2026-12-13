package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"path/filepath"
	"strings"
	"testing"
	"unicode/utf8"
)

const qaPkg = "org.example.qa"
const qaID = qaPkg + ":id/model"

func testRuleWF() workflowContract {
	var c workflowContract
	c.ID = "device_info"
	c.Scope.AllowedPackages = []string{qaPkg}
	c.Pre.TargetPackage = qaPkg
	c.Completion.Post.Package = qaPkg
	c.Completion.Post.Resources = []string{qaID}
	c.AppIntents = []json.RawMessage{json.RawMessage(`{"id":"details","action":"android.settings.DEVICE_INFO_SETTINGS","packageName":"org.example.qa"}`)}
	return c
}
func withTool(tool, id, args, receipt string) []modelMessage {
	call := modelToolCall{ID: id, Type: "function"}
	call.Function.Name = tool
	call.Function.Arguments = args
	m := stringMessage("tool", receipt)
	m.ToolCallID = id
	return []modelMessage{{Role: "assistant", ToolCalls: []modelToolCall{call}}, m}
}
func qaScreen() []modelMessage {
	return withTool("phone_observe", "a", "{}", `{"ok":true,"currentApp":"org.example.qa","snapshotId":"p1","elements":[{"resourceId":"org.example.qa:id/model"}]}`)
}
func TestFlywheelEvidence(t *testing.T) {
	c := testRuleWF()
	full := qaScreen()
	route := withTool("phone_open_link", "r", `{"action":"android.settings.DEVICE_INFO_SETTINGS","package":"org.example.qa"}`, `{"ok":true,"changed":true,"currentApp":"org.example.qa"}`)
	compact := withTool("phone_observe", "c", "{}", `{"ok":true,"currentApp":"org.example.qa","snapshotId":"p","elements":[{"name":"org.example.qa:id/model"}]}`)
	cases := []struct {
		name     string
		ms       []modelMessage
		expected string
		target   bool
	}{
		{"structural", full, qaID, true}, {"compact text is not ID", compact, "", false}, {"prose", []modelMessage{stringMessage("user", qaID), stringMessage("assistant", qaID)}, "", false},
		{"matched verified link", route, "details", true}, {"v80 observe after verified link", append(append([]modelMessage{}, route...), compact...), "details", true},
		{"unreported link package", withTool("phone_open_link", "r", `{"action":"android.settings.DEVICE_INFO_SETTINGS","package":"org.example.qa"}`, `{"ok":true}`), "", false},
		{"rejected", withTool("phone_observe", "r", "{}", `{"ok":false,"currentApp":"org.example.qa","snapshotId":"p","elements":[{"resourceId":"org.example.qa:id/model"}]}`), "", false},
		{"stale after back", append(append([]modelMessage{}, full...), withTool("phone_back", "back", "{}", `{"ok":true}`)...), "", false},
		{"screen changed", withTool("phone_observe", "r", "{}", `{"ok":true,"screenChangedDuringRead":true,"currentApp":"org.example.qa","snapshotId":"p","elements":[{"resourceId":"org.example.qa:id/model"}]}`), "", false},
		{"wrong scope", withTool("phone_observe", "r", "{}", `{"ok":true,"currentApp":"org.example.other","snapshotId":"p","elements":[{"resourceId":"org.example.qa:id/model"}]}`), "", false},
		{"stale after tap and compact", append(append(append([]modelMessage{}, route...), withTool("phone_tap", "b", "{}", `{"ok":true}`)...), compact...), "", false},
		{"columnar", withTool("phone_observe", "r", "{}", `{"ok":true,"currentApp":"org.example.qa","snapshotId":"s","elementTables":[{"columns":["name","resourceId"],"rows":[["unused","org.example.qa:id/model"]]}]}`), qaID, true},
		{"unknown whole page", withTool("phone_observe", "r", "{}", `{"ok":true,"currentApp":"org.example.qa","snapshotId":"p","elements":[{"resourceId":"org.example.qa:id/other"}]}`), qaPkg + ":id/other", false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			s := deriveRuleScope(c, tc.ms)
			if s.anchor != tc.expected || s.onTarget != tc.target {
				t.Fatalf("scope %+v", s)
			}
		})
	}
}
func demoStore(t *testing.T) *controlStore {
	t.Helper()
	s, e := openControlStore(context.Background(), filepath.Join(t.TempDir(), "scratch.db"), "test-key")
	if e != nil {
		t.Fatal(e)
	}
	t.Cleanup(func() { s.db.Close() })
	return s
}
func TestFlywheelDBPragmasAndSchema(t *testing.T) {
	s := demoStore(t)
	ctx := context.Background()
	s.db.SetMaxOpenConns(2)
	c1, e := s.db.Conn(ctx)
	if e != nil {
		t.Fatal(e)
	}
	defer c1.Close()
	c2, e := s.db.Conn(ctx)
	if e != nil {
		t.Fatal(e)
	}
	defer c2.Close()
	for i, c := range []*sql.Conn{c1, c2} {
		for k, w := range map[string]string{"busy_timeout": "5000", "journal_mode": "wal", "temp_store": "2", "synchronous": "1", "foreign_keys": "1"} {
			var got string
			if e = c.QueryRowContext(ctx, "PRAGMA "+k).Scan(&got); e != nil || got != w {
				t.Fatalf("conn%d %s=%v: %v", i, k, got, e)
			}
		}
	}
	var n int
	if e = c1.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_schema WHERE type='table' AND name IN ('completion_specs','error_taxonomy','exception_playbooks','golden_trajectories')`).Scan(&n); e != nil || n != 4 {
		t.Fatal(n, e)
	}
	if _, e = c1.ExecContext(ctx, "INSERT INTO control_settings VALUES('marker','untouched')"); e != nil {
		t.Fatal(e)
	}
	if _, e = c1.ExecContext(ctx, flywheelSchema); e != nil {
		t.Fatal(e)
	}
	var x string
	if e = c1.QueryRowContext(ctx, "SELECT value FROM control_settings WHERE key='marker'").Scan(&x); e != nil || x != "untouched" {
		t.Fatal(x, e)
	}
}
func TestFlywheelSelectionAndBudget(t *testing.T) {
	s := demoStore(t)
	g := newGovSeed(t, s)
	ctx := g.ctx
	// Five active retry_local rules + one canary replacement (captcha v2).
	for i := 0; i < 5; i++ {
		k := fmt.Sprintf("T%d", i)
		g.errorTaxonomy(k, k, "短提示"+k, "retry_local", 1, "active")
	}
	g.errorTaxonomy("new", "T0", "新提示", "retry_local", 2, "canary")
	// Six playbooks; LIMIT 5 drops the lowest-priority "network" dismiss_tap.
	for i, k := range []string{"captcha", "risk_control", "login_expired", "popup", "ad", "network"} {
		action := "dismiss_tap"
		if i < 3 {
			action = "need_human"
		}
		g.playbook(k, action, "人工规则", 6-i, 1, "active")
	}
	c, in := g.liveTask(digest("shape:" + g.anchor))
	// Ordinary tasks read active only: canary "新提示" must not win the full fleet.
	a, e := scopedAdviceFor(ctx, s.db, c, in, false, g.tenant)
	if e != nil {
		t.Fatal(e)
	}
	if !strings.Contains(a, onPageAdvice) || strings.Contains(a, "新提示") || !strings.Contains(a, "短提示T0") || strings.Count(a, "(retry_local)") != 3 || strings.Contains(a, "network") || !strings.Contains(a, "captcha") || !strings.Contains(a, "popup") || !strings.Contains(a, "ad") {
		t.Fatalf("active-only selection incorrect: %q", a)
	}
	canaryAdvice, e := scopedAdviceFor(ctx, s.db, c, in, true, g.tenant)
	if e != nil {
		t.Fatal(e)
	}
	if strings.Contains(canaryAdvice, "短提示T0") || !strings.Contains(canaryAdvice, "新提示") {
		t.Fatalf("canary cohort selection incorrect: %q", canaryAdvice)
	}
	if _, e = s.db.Exec("UPDATE exception_playbooks SET recovery_action='dismiss_tap' WHERE exception_type='captcha'"); e == nil {
		t.Fatal("unsafe recovery was permitted")
	}
	if a, e = scopedAdvice(ctx, s.db, c, stepInput{}); e != nil || a != "" {
		t.Fatal(a, e)
	}
	for _, ch := range []string{"中", "😀", "x"} {
		t.Run("800-"+ch, func(t *testing.T) {
			scope := fwScope{"a", "b", true}
			base := assembleAdvice(scope, nil)
			remain := 800 - utf8.RuneCountInString(base) - 1
			hi := strings.Repeat(ch, remain)
			got := assembleAdvice(scope, []hintLine{{rank: 3, text: hi}, {rank: 4, text: "丢弃"}})
			if n := utf8.RuneCountInString(got); n != 800 || !strings.HasSuffix(got, hi) || strings.Contains(got, "丢弃") || !utf8.ValidString(got) {
				t.Fatalf("chars=%d", n)
			}
			if bad := assembleAdvice(scope, []hintLine{{rank: 0, text: hi + ch}, {rank: 4, text: "丢弃"}}); bad != base {
				t.Fatalf("overflow not discarded by priority: %s", bad)
			}
		})
	}
}

func TestGoldenTrajectoryAdvice(t *testing.T) {
	s := demoStore(t)
	g := newGovSeed(t, s)
	ctx := g.ctx
	c, in := g.liveTask(digest("shape:" + g.anchor))
	advice := func(useCanary bool) string {
		t.Helper()
		a, e := scopedAdviceFor(ctx, s.db, c, in, useCanary, g.tenant)
		if e != nil {
			t.Fatal(e)
		}
		return a
	}
	const label = "已审核成功路径参考（不改变门禁）："
	// Unreviewed / foreign-scope assets stay candidate and must never inject.
	for _, d := range []struct{ id, wf, anchor, hint string }{
		{"g_cand", g.wf, g.anchor, "候选轨迹不应注入"},
		{"g_otherwf", "other", g.anchor, "其他工作流轨迹"},
		{"g_otheranchor", g.wf, g.anchor + "x", "其他页面轨迹"},
	} {
		body, _ := json.Marshal(map[string]any{"kind": "trajectory_fragment", "hint": d.hint, "anchor_ids": []string{d.anchor}})
		if _, e := s.db.Exec(`INSERT INTO golden_trajectories(id,workflow_id,app_package,page_anchor,version,status,trajectory_json,tenant_id) VALUES(?,?,?,?,1,'candidate',?,?)`, d.id, d.wf, g.pkg, d.anchor, string(body), g.tenant); e != nil {
			t.Fatal(e)
		}
	}
	if _, e := s.db.Exec(`INSERT INTO completion_specs(id,workflow_id,app_package,page_anchor,version,status,spec_json,tenant_id) VALUES('c_active',?,?,?,1,'candidate','{"suggestion_only":true,"hint":"完成规格建议不应注入"}',?)`, g.wf, g.pkg, g.anchor, g.tenant); e != nil {
		t.Fatal(e)
	}
	for _, bad := range []string{"候选轨迹不应注入", "其他工作流轨迹", "其他页面轨迹", "完成规格建议不应注入"} {
		if a := advice(false); strings.Contains(a, bad) {
			t.Fatalf("unreviewed/foreign asset injected: %q", a)
		}
	}
	stepA, stepB := g.anchor, g.pkg+":id/version"
	g.goldenTrajectory("g_active", "正式黄金路径：先观察型号行。", 2, "active", stepA, stepB)
	for _, d := range []struct{ id, hint, st string; ver int }{{"g_dep", "废弃轨迹", "deprecated", 3}, {"g_stale", "过期轨迹", "stale", 4}} {
		body, _ := json.Marshal(map[string]any{"kind": "trajectory_fragment", "hint": d.hint, "anchor_ids": []string{g.anchor}})
		if _, e := s.db.Exec(`INSERT INTO golden_trajectories(id,workflow_id,app_package,page_anchor,version,status,trajectory_json,tenant_id,approved_at) VALUES(?,?,?,?,?,?,?,?,?)`, d.id, g.wf, g.pkg, g.anchor, d.ver, d.st, string(body), g.tenant, g.now-50); e != nil {
			t.Fatal(e)
		}
	}
	wantSteps := "步骤顺序：" + stepA + " → " + stepB
	for _, useCanary := range []bool{false, true} {
		a := advice(useCanary)
		if !strings.Contains(a, label+"正式黄金路径：先观察型号行。") {
			t.Fatalf("active golden missing (useCanary=%v): %q", useCanary, a)
		}
		if !strings.Contains(a, wantSteps) {
			t.Fatalf("ordered golden steps missing (useCanary=%v): %q", useCanary, a)
		}
		for _, bad := range []string{"候选轨迹不应注入", "废弃轨迹", "过期轨迹", "完成规格建议不应注入", `"anchor_ids"`} {
			if strings.Contains(a, bad) {
				t.Fatalf("%q injected (useCanary=%v): %q", bad, useCanary, a)
			}
		}
	}
	g.goldenTrajectory("g_canary", "灰度黄金路径：新型号入口。", 5, "canary")
	if a := advice(false); strings.Contains(a, "灰度黄金路径") || !strings.Contains(a, "正式黄金路径") {
		t.Fatalf("ordinary task must read active golden only: %q", a)
	}
	if a := advice(true); !strings.Contains(a, "灰度黄金路径") || strings.Contains(a, "正式黄金路径") || strings.Count(a, label) != 1 {
		t.Fatalf("canary task must take newest reviewed golden once: %q", a)
	}
	// Sealed knowledge is immutable; a newer canary version supersedes (revoke-and-recollect).
	g.goldenTrajectory("g_canary_unsafe", "联系 13800138000", 6, "canary")
	if a := advice(true); strings.Contains(a, "13800138000") {
		t.Fatalf("private golden hint injected: %q", a)
	}
	g.goldenTrajectory("g_canary_big", strings.Repeat("金", 300), 7, "canary")
	for i := 0; i < 3; i++ {
		k := fmt.Sprintf("E%d", i)
		g.errorTaxonomy(k, k, strings.Repeat("错", 200), "stop_report", 1, "active")
	}
	for i, k := range []string{"captcha", "popup", "ad"} {
		g.playbook(k, "need_human", strings.Repeat("异", 200), 3-i, 1, "active")
	}
	for _, useCanary := range []bool{false, true} {
		a := advice(useCanary)
		if n := utf8.RuneCountInString(a); n > adviceLimit {
			t.Fatalf("combined advice %d > %d (useCanary=%v)", n, adviceLimit, useCanary)
		}
		if !strings.Contains(a, "仅当出现 E0 (stop_report)") {
			t.Fatalf("safety hints missing under budget pressure (useCanary=%v): %q", useCanary, a)
		}
	}
	scope := fwScope{"a", "b", false}
	big := strings.Repeat("安", 380)
	got := assembleAdvice(scope, []hintLine{{rank: 0, text: big}, {rank: 1, text: big}, {rank: 2, key: "golden", text: "黄金"}})
	if strings.Contains(got, "黄金") || utf8.RuneCountInString(got) > adviceLimit {
		t.Fatalf("cap/priority broken: %d", utf8.RuneCountInString(got))
	}
}

func TestAdvicePriorityExceptionBeforePitfallBeforeGolden(t *testing.T) {
	scope := fwScope{"org.example.qa", "org.example.qa:id/model", false}
	exc := hintLine{rank: 0, priority: 1, key: "captcha", text: "异常线：停下交人工"}
	pit := hintLine{rank: 1, priority: 10, key: "E1", text: "避坑线：stop_report"}
	gold := hintLine{rank: 2, key: "golden", text: "黄金线：成功路径"}
	got := assembleAdvice(scope, []hintLine{gold, pit, exc})
	posExc := strings.Index(got, "异常线")
	posPit := strings.Index(got, "避坑线")
	posGold := strings.Index(got, "黄金线")
	if posExc < 0 || posPit < 0 || posGold < 0 || !(posExc < posPit && posPit < posGold) {
		t.Fatalf("order want 异常>避坑>黄金, got %q", got)
	}
	if !strings.HasPrefix(strings.TrimLeft(got, "\n"), "仅作导航提示") {
		t.Fatalf("safety preamble must stay first: %q", got)
	}

	// Truncation must drop golden first, then 避坑, keeping 异常.
	bigExc := hintLine{rank: 0, key: "captcha", text: strings.Repeat("异", 350)}
	bigPit := hintLine{rank: 1, key: "E1", text: strings.Repeat("坑", 350)}
	bigGold := hintLine{rank: 2, key: "golden", text: strings.Repeat("金", 350)}
	trimmed := assembleAdvice(scope, []hintLine{bigGold, bigPit, bigExc})
	if utf8.RuneCountInString(trimmed) > adviceLimit {
		t.Fatalf("over cap: %d", utf8.RuneCountInString(trimmed))
	}
	if !strings.Contains(trimmed, "异") {
		t.Fatalf("exception must survive truncation: %q", trimmed)
	}
	if strings.Contains(trimmed, "金") {
		t.Fatalf("golden must drop before 避坑/异常: %q", trimmed)
	}
	// With two large bands, 避坑 may also drop; if present it must still follow 异常.
	if strings.Contains(trimmed, "坑") {
		if strings.Index(trimmed, "异") > strings.Index(trimmed, "坑") {
			t.Fatalf("surviving 避坑 must remain after 异常: %q", trimmed)
		}
	}

	// Force 避坑 to survive while golden cannot: smaller 异常+避坑, huge golden.
	keep := assembleAdvice(scope, []hintLine{
		{rank: 0, key: "popup", text: strings.Repeat("异", 200)},
		{rank: 1, key: "E2", text: strings.Repeat("坑", 200)},
		{rank: 2, key: "golden", text: strings.Repeat("金", 500)},
	})
	if !strings.Contains(keep, "异") || !strings.Contains(keep, "坑") || strings.Contains(keep, "金") {
		t.Fatalf("want 异常+避坑 kept and golden dropped: %q", keep)
	}
}
