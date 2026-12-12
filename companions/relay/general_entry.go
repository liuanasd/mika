package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"slices"
	"strings"
	"unicode/utf8"
)

// A logical, authenticated dashboard dispatch surface, NOT an observed Android
// resource and not a permission. Never infer it from a model goal or UI text.
const generalDashboardAnchor = "entry:com.wangzan101.mika/dashboard_v1"
const generalEntrySchema = `
CREATE TABLE IF NOT EXISTS control_general_dispatch_entries (
 task_id TEXT PRIMARY KEY REFERENCES control_tasks(id) ON DELETE CASCADE,
 tenant_id TEXT NOT NULL, task_key TEXT NOT NULL, app_package TEXT NOT NULL,
 entry_anchor TEXT NOT NULL CHECK(entry_anchor='entry:com.wangzan101.mika/dashboard_v1'));
CREATE TABLE IF NOT EXISTS control_general_entry_nav (
 task_id TEXT NOT NULL REFERENCES control_general_dispatch_entries(task_id) ON DELETE CASCADE,
 step_id TEXT NOT NULL, nav TEXT NOT NULL, PRIMARY KEY(task_id,step_id),
 FOREIGN KEY(task_id,step_id) REFERENCES control_steps(task_id,step_id) ON DELETE CASCADE);
CREATE TABLE IF NOT EXISTS control_general_entry_hint_usage (
 task_id TEXT NOT NULL, step_id TEXT NOT NULL, golden_id TEXT NOT NULL,
 advice_chars INTEGER NOT NULL CHECK(advice_chars BETWEEN 1 AND 800),
 attempts INTEGER NOT NULL CHECK(attempts>=0), upstream_http_200 INTEGER NOT NULL CHECK(upstream_http_200 BETWEEN 0 AND attempts),
 PRIMARY KEY(task_id,step_id),
 FOREIGN KEY(task_id,step_id) REFERENCES control_steps(task_id,step_id) ON DELETE CASCADE);
`

func recordGeneralDispatchEntry(ctx context.Context, tx *sql.Tx, task, tenant, key, pkg string) error {
	if !validTenantID(tenant) || !generalKeySyntax.MatchString(key) || !packagePattern.MatchString(pkg) {
		return nil
	}
	_, err := tx.ExecContext(ctx, `INSERT INTO control_general_dispatch_entries(task_id,tenant_id,task_key,app_package,entry_anchor)
    SELECT t.id,t.tenant_id,r.task_key,r.app_package,? FROM control_tasks t JOIN control_general_routes r ON r.task_id=t.id
    WHERE t.id=? AND t.workflow_id='general_explore' AND t.tenant_id=? AND r.task_key=? AND r.app_package=?`,
		generalDashboardAnchor, task, tenant, key, pkg)
	return err
}

func hasGeneralDispatchSource(ctx context.Context, tx *sql.Tx, id string, c optimizationCandidate) (bool, error) {
	var ok bool
	err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM control_candidates p
    JOIN control_general_dispatch_entries d ON p.source_task=d.task_id AND p.tenant_id=d.tenant_id AND p.task_key=d.task_key AND p.app_package=d.app_package
    JOIN control_tasks t ON t.id=d.task_id AND t.tenant_id=d.tenant_id AND t.workflow_id=p.workflow_id
    WHERE p.id=? AND p.kind='workflow_proposal' AND t.status='VERIFIED_DONE' AND d.tenant_id=? AND d.task_key=? AND d.app_package=?
      AND p.page_anchor=? AND d.entry_anchor=?)`, id, c.Tenant, c.TaskKey, c.Package, c.PageAnchor, generalDashboardAnchor).Scan(&ok)
	return ok, err
}

// Keep a tiny vocabulary of receipts for navigation only. No UI text, URLs,
// arguments, account identities or model prose are collected. Read at most one
// prior bounded row, only for a dashboard-originated task.
func recordGeneralEntryNavigation(ctx context.Context, tx *sql.Tx, store *controlStore, wf workflowContract, in stepInput) error {
	if len(in.Messages) == 0 {
		return nil
	}
	last := in.Messages[len(in.Messages)-1]
	if last.Role != "tool" || last.ToolCallID == "" {
		return nil
	}
	var sid string
	var sealed []byte
	e := tx.QueryRowContext(ctx, `SELECT s.step_id,s.response FROM control_steps s
     JOIN control_general_dispatch_entries d ON d.task_id=s.task_id
     WHERE s.task_id=? AND s.step_id<>? AND d.app_package=? AND d.task_key=?
     ORDER BY s.rowid DESC LIMIT 1`, in.TaskID, in.StepID, wf.Pre.TargetPackage, wf.TaskKey).Scan(&sid, &sealed)
	if errors.Is(e, sql.ErrNoRows) {
		return nil
	}
	if e != nil {
		return e
	}
	n := store.aead.NonceSize()
	if len(sealed) <= n || len(sealed) > 256<<10 {
		return nil
	}
	clear, e := store.aead.Open(nil, sealed[:n], sealed[n:], stepAAD(stepInput{TaskID: in.TaskID, StepID: sid}))
	if e != nil {
		return e
	}
	var res modelResponse
	if json.Unmarshal(clear, &res) != nil || len(res.Choices) != 1 || len(res.Choices[0].Message.ToolCalls) != 1 {
		return nil
	}
	call := res.Choices[0].Message.ToolCalls[0]
	if call.ID != last.ToolCallID || call.Function.Name != "phone_open_link" && call.Function.Name != "phone_launch_app" {
		return nil
	}
	var value string
	var receipt observed
	if json.Unmarshal(last.Content, &value) != nil || len(value) > 96<<10 || json.Unmarshal([]byte(value), &receipt) != nil || !receipt.OK || !stable(&receipt) {
		return nil
	}
	pkg := wf.Pre.TargetPackage
	if !scopeAllowed(wf, pkg) || receipt.Current != pkg || receipt.Switched != "" || realJSON(receipt.Covered) || realJSON(receipt.Chooser) || receipt.Settled != nil && !*receipt.Settled {
		return nil
	}
	if receipt.Screen != nil && (receipt.Screen.Current != pkg || !stable(receipt.Screen)) {
		return nil
	}
	var a struct{ Package, Action string }
	if json.Unmarshal([]byte(call.Function.Arguments), &a) != nil || a.Package != pkg {
		return nil
	}
	nav := "phone_launch_app"
	if call.Function.Name == "phone_open_link" {
		// Require the route to match an actual app intent in the server contract.
		s := routeScope(wf, call, &receipt)
		if s.app != pkg || s.anchor == "" || pkg != settingsPkg || !readonlySettingsActions[a.Action] {
			return nil
		}
		nav = a.Action
	}
	_, e = tx.ExecContext(ctx, `INSERT OR IGNORE INTO control_general_entry_nav(task_id,step_id,nav) VALUES(?,?,?)`, in.TaskID, sid, nav)
	return e
}

// Source plan only contains public, confirmed navigation identifiers and the
// originally validated terminal resource; never replay a gesture or export raw history.
func sourceEntryNavigation(ctx context.Context, tx *sql.Tx, sourceID, pkg string) ([]string, error) {
	rows, e := tx.QueryContext(ctx, `SELECT n.nav FROM control_general_entry_nav n JOIN control_steps s ON s.task_id=n.task_id AND s.step_id=n.step_id
    JOIN control_candidates p ON p.source_task=n.task_id WHERE p.id=? AND p.app_package=? AND s.finished=1 ORDER BY s.rowid LIMIT 15`, sourceID, pkg)
	if e != nil {
		return nil, e
	}
	defer rows.Close()
	var out []string
	for rows.Next() {
		var v string
		if e = rows.Scan(&v); e != nil {
			return nil, e
		}
		if !slices.Contains(out, v) && (v == "phone_launch_app" || pkg == settingsPkg && readonlySettingsActions[v]) && len(out) < 4 {
			out = append(out, v)
		}
	}
	return out, rows.Err()
}

type generalEntryUse struct {
	id, line                string
	chars, attempts, httpOK int
}

func (h *generalEntryUse) inRequest(ms []modelMessage) bool {
	if h.line == "" || len(ms) == 0 || ms[0].Role != "system" {
		return false
	}
	var s string
	return json.Unmarshal(ms[0].Content, &s) == nil && strings.Contains(s, h.line)
}
func (h *generalEntryUse) record(ctx context.Context, tx *sql.Tx, in stepInput) error {
	_, e := tx.ExecContext(ctx, `INSERT INTO control_general_entry_hint_usage(task_id,step_id,golden_id,advice_chars,attempts,upstream_http_200) VALUES(?,?,?,?,?,?)`, in.TaskID, in.StepID, h.id, h.chars, h.attempts, h.httpOK)
	return e
}
func withGeneralEntry(ctx context.Context, tx *sql.Tx, c workflowContract, input stepInput, tenant, prior string) (string, *generalEntryUse, error) {
	pkg := c.Pre.TargetPackage
	if c.ID != generalID || !validTenantID(tenant) || !generalKeySyntax.MatchString(c.TaskKey) || !scopeAllowed(c, pkg) || !knowledgeVersion(input.AppVersion) {
		return prior, nil, nil
	}
	var id, hint, anchor, routes string
	e := tx.QueryRowContext(ctx, `SELECT g.id,json_extract(g.trajectory_json,'$.hint'),p.page_anchor,COALESCE(json_extract(g.trajectory_json,'$.entry_navigation'),'[]')
    FROM control_general_dispatch_entries d
    JOIN control_tasks t ON t.id=d.task_id AND t.tenant_id=d.tenant_id AND t.workflow_id='general_explore'
    JOIN control_general_routes r ON r.task_id=t.id AND r.task_key=d.task_key AND r.app_package=d.app_package
    JOIN golden_trajectories g ON g.workflow_id=t.workflow_id AND g.tenant_id=d.tenant_id AND g.task_key=d.task_key AND g.app_package=d.app_package AND g.page_anchor=d.entry_anchor
    `+generalGoldenSourceJoin+`
    JOIN control_general_dispatch_entries src ON src.task_id=p.source_task AND src.tenant_id=d.tenant_id AND src.task_key=d.task_key AND src.app_package=d.app_package AND src.entry_anchor=d.entry_anchor
    WHERE d.task_id=? AND d.entry_anchor=? AND d.tenant_id=? AND d.task_key=? AND d.app_package=?
    AND t.step_count=1 AND t.status='RUNNING' AND (SELECT s.step_id FROM control_steps s WHERE s.task_id=t.id ORDER BY s.rowid LIMIT 1)=?
    AND p.page_anchor=json_extract(g.trajectory_json,'$.verified_result_anchor')
    AND g.status='active' AND g.approved_at IS NOT NULL AND `+generalHintSourceOK+` AND `+knowledgeRead("golden_trajectories")+` ORDER BY g.version DESC,g.id LIMIT 1`,
		input.TaskID, generalDashboardAnchor, tenant, c.TaskKey, pkg, input.StepID, input.TaskID, input.TaskID, input.AppVersion).Scan(&id, &hint, &anchor, &routes)
	if errors.Is(e, sql.ErrNoRows) {
		return prior, nil, nil
	}
	if e != nil {
		return prior, nil, e
	}
	if !reviewedHint(hint) || scrubUpload(hint) != hint || !safeResource(anchor, pkg) || scrubUpload(anchor) != anchor {
		return prior, nil, nil
	}
	var nav []string
	if json.Unmarshal([]byte(routes), &nav) != nil || len(nav) > 4 {
		return prior, nil, nil
	}
	for _, n := range nav {
		if n != "phone_launch_app" && !(pkg == settingsPkg && readonlySettingsActions[n]) {
			return prior, nil, nil
		}
	}
	line := "已审核的同类任务入口参考（不可替代现场观察、跳过门禁或执行历史动作）："
	if len(nav) > 0 {
		line += "已验证的导航标识 " + strings.Join(nav, " → ") + "；"
	}
	line += "现场核对目标 " + anchor + "。" + hint
	// If a safe terminal hint already applies, give it first priority; do not
	// truncate either hint midway or create a second 800-rune budget.
	var result string
	if prior == "" {
		result = assembleAdvice(fwScope{app: pkg, anchor: generalDashboardAnchor}, []hintLine{{rank: 2, key: id, text: line}})
	} else {
		result = prior + "\n" + line
	}
	if !strings.Contains(result, line) || utf8.RuneCountInString(result) > adviceLimit {
		return prior, nil, nil
	}
	return result, &generalEntryUse{id: id, line: line, chars: utf8.RuneCountInString(result)}, nil
}
