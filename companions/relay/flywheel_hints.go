package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"sort"
	"strings"
	"unicode"
	"unicode/utf8"
)

const adviceLimit = 800
const onPageAdvice = "当前已在目标页，严禁重复调用 phone_open_link，请直接 phone_observe 或滚动。"

type fwScope struct {
	app, anchor string
	onTarget    bool
}
type observed struct {
	Payment   bool            `json:"paymentPage"`
	OK        bool            `json:"ok"`
	Current   string          `json:"currentApp"`
	Snapshot  string          `json:"snapshotId"`
	Changed   bool            `json:"screenChangedDuringRead"`
	Protected bool            `json:"protected"`
	Readable  *bool           `json:"readable"`
	Capture   json.RawMessage `json:"captureError"`
	Full      *bool           `json:"full"`
	Base      json.RawMessage `json:"base"`
	Screen    *observed       `json:"screen"`
	Switched  string          `json:"app_switched"`
	Chooser   json.RawMessage `json:"chooser"`
	Covered   json.RawMessage `json:"coveredBy"`
	Settled   *bool           `json:"settled"`
	Elements  []struct {
		Resource string          `json:"resourceId"`
		Name     json.RawMessage `json:"name"`
		Editable json.RawMessage `json:"editable"`
		Hint     json.RawMessage `json:"hint"`
	} `json:"elements"`
	Tables []struct {
		Cols []string            `json:"columns"`
		Rows [][]json.RawMessage `json:"rows"`
	} `json:"elementTables"`
}

func realJSON(v json.RawMessage) bool { return len(v) > 0 && string(v) != "null" }
func scopeAllowed(c workflowContract, pkg string) bool {
	if !packagePattern.MatchString(pkg) {
		return false
	}
	for _, p := range c.Scope.AllowedPackages {
		if p == pkg {
			return true
		}
	}
	return false
}
func routeScope(c workflowContract, call modelToolCall, receipt *observed) fwScope {
	var a struct {
		Action, Package string
		URI             json.RawMessage
		URL             json.RawMessage
	}
	if json.Unmarshal([]byte(call.Function.Arguments), &a) != nil || !scopeAllowed(c, a.Package) || a.Action == "" || realJSON(a.URI) || realJSON(a.URL) ||
		receipt.Current != a.Package || !stable(receipt) || receipt.Switched != "" || realJSON(receipt.Chooser) || realJSON(receipt.Covered) || (receipt.Settled != nil && !*receipt.Settled) {
		return fwScope{}
	}
	if receipt.Screen != nil && (receipt.Screen.Current != a.Package || !stable(receipt.Screen)) {
		return fwScope{}
	}
	// The shipped client verifies a successful explicit settings intent reached the
	// resolved component / a new matching window. The model's requested action alone
	// or a matching package alone is not receipt evidence.
	var id string
	countFit, matches := 0, 0
	for _, raw := range c.AppIntents {
		var r struct {
			ID, Action, PackageName string
			URI                     string `json:"uri"`
		}
		if json.Unmarshal(raw, &r) != nil || r.PackageName != a.Package || r.Action == "" || r.URI != "" || !workflowIDPattern.MatchString(r.ID) {
			continue
		}
		countFit++
		if r.Action == a.Action {
			id = r.ID
			matches++
		}
	}
	if matches != 1 {
		return fwScope{}
	}
	return fwScope{a.Package, id, countFit == 1 && a.Package == c.Completion.Post.Package}
}
func stable(s *observed) bool {
	return !s.Payment && !s.Changed && !s.Protected && !realJSON(s.Capture) && (s.Readable == nil || *s.Readable)
}

// Use structural resource IDs only, never display labels, text, goal, model
// prose, cached terminal feedback from another task, or caller-supplied scope.
func seenScope(c workflowContract, s *observed, prev fwScope) fwScope {
	if !stable(s) || s.Snapshot == "" || !scopeAllowed(c, s.Current) {
		return fwScope{}
	}
	if s.Full != nil && !*s.Full || realJSON(s.Base) {
		return fwScope{}
	}
	ids := map[string]bool{}
	add := func(x string) {
		if safeResource(x, s.Current) {
			ids[x] = true
		}
	}
	for _, e := range s.Elements {
		add(e.Resource)
	}
	for _, t := range s.Tables {
		idx := -1
		for i, k := range t.Cols {
			if k == "resourceId" {
				idx = i
				break
			}
		}
		if idx < 0 {
			continue
		}
		for _, r := range t.Rows {
			if len(r) != len(t.Cols) {
				continue
			}
			var x string
			if json.Unmarshal(r[idx], &x) == nil {
				add(x)
			}
		}
	}
	resolve := func(x string) string {
		if !strings.Contains(x, ":") {
			return s.Current + ":id/" + x
		}
		return x
	}
	onTarget := s.Current == c.Completion.Post.Package && len(c.Completion.Post.Resources) > 0
	first := ""
	for _, r := range c.Completion.Post.Resources {
		x := resolve(r)
		if !ids[x] {
			onTarget = false
		} else if first == "" {
			first = x
		}
	}
	if first != "" {
		return fwScope{s.Current, first, onTarget}
	}
	for _, p := range c.Completion.Checkpoints {
		if x := resolve(p.Resource); ids[x] {
			return fwScope{s.Current, x, false}
		}
	}
	// A compact v80 observation omits resource IDs. A previous exact intent
	// landing remains usable only along a contiguous chain of stable reads.
	if prev.app == s.Current && prev.anchor != "" && !strings.Contains(prev.anchor, ":id/") {
		return prev
	}
	// For a non-terminal screen with reported resource IDs, use an exact
	// structural anchor. Selection is canonical when several IDs are visible.
	if len(ids) > 0 {
		names := make([]string, 0, len(ids))
		for id := range ids {
			names = append(names, id)
		}
		sort.Strings(names)
		return fwScope{s.Current, names[0], false}
	}
	return fwScope{}
}
func safeResource(id, pkg string) bool {
	return strings.HasPrefix(id, pkg+":id/") && resourcePattern.MatchString(id)
}
func deriveRuleScope(c workflowContract, ms []modelMessage) fwScope {
	prev := fwScope{}
	pending := map[string]modelToolCall{}
	seen := map[string]bool{}
	for _, m := range ms {
		switch m.Role {
		case "assistant":
			if len(pending) != 0 {
				prev = fwScope{}
				clear(pending)
			}
			for _, call := range m.ToolCalls {
				if seen[call.ID] {
					return fwScope{}
				}
				seen[call.ID] = true
				pending[call.ID] = call
			}
		case "tool":
			call, ok := pending[m.ToolCallID]
			delete(pending, m.ToolCallID)
			var raw string
			var res observed
			if !ok || json.Unmarshal(m.Content, &raw) != nil || json.Unmarshal([]byte(raw), &res) != nil || !res.OK {
				prev = fwScope{}
				continue
			}
			switch call.Function.Name {
			case "phone_observe", "phone_list_elements":
				snap := &res
				if res.Screen != nil {
					snap = res.Screen
				}
				prev = seenScope(c, snap, prev)
			case "phone_open_link":
				prev = routeScope(c, call, &res)
			default:
				// Navigation/writes/screenshot/non-observation receipts cannot establish
				// presence. Never resurrect before-action scope after an ambiguous step.
				prev = fwScope{}
				if res.Screen != nil {
					prev = seenScope(c, res.Screen, prev)
				}
			}
		}
	}
	if len(pending) > 0 {
		return fwScope{}
	}
	return prev
}

type hintLine struct {
	rank, priority int
	text, key      string
}

// assembleAdvice sorts rule hints as 异常(rank0) > 避坑(rank1) > 黄金(rank2),
// then truncates at adviceLimit by dropping lower-priority (higher rank) lines first.
// The fixed safety preamble is always prepended first. onTarget page advice uses
// rank -1 so it stays an operational constraint ahead of training assets without
// disturbing the 异常>避坑>黄金 band order among those assets.
func assembleAdvice(scope fwScope, hints []hintLine) string {
	if scope.app == "" || scope.anchor == "" {
		return ""
	}
	if scope.onTarget {
		hints = append(hints, hintLine{rank: -1, text: onPageAdvice})
	}
	sort.SliceStable(hints, func(i, j int) bool {
		if hints[i].rank != hints[j].rank {
			return hints[i].rank < hints[j].rank
		}
		if hints[i].priority != hints[j].priority {
			return hints[i].priority > hints[j].priority
		}
		return hints[i].key < hints[j].key
	})
	if len(hints) > 0 {
		hints = append([]hintLine{{text: "仅作导航提示，不改变原工作流门禁；验证码、登录及风控必须停下交由人工。"}}, hints...)
	}
	var out strings.Builder
	n := 0
	for _, line := range hints {
		if line.text == "" {
			continue
		}
		l := 1 + utf8.RuneCountInString(line.text)
		if n+l > adviceLimit {
			break
		}
		n += l
		out.WriteByte('\n')
		out.WriteString(line.text)
	}
	return out.String()
}
func reviewedHint(v string) bool {
	return validCandidateHint(v) && strings.TrimSpace(v) != "" && strings.IndexFunc(v, func(r rune) bool { return unicode.IsControl(r) || unicode.In(r, unicode.Cf) }) == -1
}

type hintQuerier interface {
	QueryContext(context.Context, string, ...any) (*sql.Rows, error)
}

func scopedAdvice(ctx context.Context, q hintQuerier, c workflowContract, input stepInput) (string, error) {
	return scopedAdviceFor(ctx, q, c, input, false, "")
}

// useCanary=true only for tasks explicitly assigned a canary workflow version.
// Ordinary traffic reads active rules exclusively and never mixes canary in.
func scopedAdviceFor(ctx context.Context, q hintQuerier, c workflowContract, input stepInput, useCanary bool, tenantID string) (string, error) {
	scope := deriveRuleScope(c, input.Messages)
	if scope.app == "" || scope.anchor == "" {
		return "", nil
	}
	if !validTenantID(tenantID) || !knowledgeVersion(input.AppVersion) || !safeResource(scope.anchor, scope.app) {
		return assembleAdvice(scope, nil), nil
	}
	if c.ID == generalID {
		if !generalKeySyntax.MatchString(c.TaskKey) {
			return "", nil
		}
		return generalScopeAdvice(ctx, q, c, scope, tenantID, input)
	}
	args := []any{c.ID, scope.app, scope.anchor, tenantID, input.TaskID, input.AppVersion}
	tenantClause := `tenant_id=?`
	statusFilter := `status='active'`
	if useCanary {
		statusFilter = `status IN ('active','canary')`
	}
	// Pick a single reviewed version per logical rule. Canary only participates
	// when the task carries an explicit canary mark; otherwise active alone.
	rows, err := q.QueryContext(ctx, `WITH choices AS (SELECT error_code,action_policy,hint_text,version,
 ROW_NUMBER() OVER (PARTITION BY error_code ORDER BY version DESC) AS rn FROM error_taxonomy
 WHERE workflow_id=? AND app_package=? AND page_anchor=? AND `+statusFilter+` AND `+tenantClause+` AND approved_at IS NOT NULL AND `+knowledgeRead("error_taxonomy")+`)
 SELECT error_code,action_policy,hint_text FROM choices WHERE rn=1
 ORDER BY CASE action_policy WHEN 'stop_report' THEN 0 WHEN 'block_negative' THEN 1 WHEN 'fallback_slow' THEN 2 ELSE 3 END,version DESC,error_code LIMIT 3`, args...)
	if err != nil {
		return "", err
	}
	var hints []hintLine
	for rows.Next() {
		var k, p, v string
		if err = rows.Scan(&k, &p, &v); err != nil {
			rows.Close()
			return "", err
		}
		if safeCode(k) && reviewedHint(v) && scrubUpload(v) == v {
			// Rank 1 = 避坑. stop_report/block_negative still sort earlier inside
			// the band via a higher priority so safety policy stays first among 避坑.
			pri := 0
			if p == "stop_report" || p == "block_negative" {
				pri = 10
			}
			hints = append(hints, hintLine{rank: 1, priority: pri, key: k, text: "仅当出现 " + k + " (" + p + ")：" + v})
		}
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return "", err
	}
	rows, err = q.QueryContext(ctx, `WITH choices AS (SELECT exception_type,recovery_action,recovery_hint,priority,version,
 ROW_NUMBER() OVER (PARTITION BY exception_type ORDER BY version DESC) AS rn FROM exception_playbooks
 WHERE workflow_id=? AND app_package=? AND page_anchor=? AND `+statusFilter+` AND `+tenantClause+` AND approved_at IS NOT NULL AND `+knowledgeRead("exception_playbooks")+`)
 SELECT exception_type,recovery_action,recovery_hint,priority FROM choices WHERE rn=1
 ORDER BY CASE WHEN recovery_action IN ('need_human','abort') THEN 0 ELSE 1 END,priority DESC,version DESC,exception_type LIMIT 5`, args...)
	if err != nil {
		return "", err
	}
	defer rows.Close()
	for rows.Next() {
		var k, a, v string
		var pri int
		if err = rows.Scan(&k, &a, &v, &pri); err != nil {
			return "", err
		}
		if !reviewedHint(v) || scrubUpload(v) != v {
			continue
		}
		// Rank 0 = 异常. Every exception outranks every 避坑 and golden.
		// need_human/abort keep a priority boost inside the exception band.
		if a == "need_human" || a == "abort" {
			pri += 1_000_000
		}
		text := "仅当出现 " + k + " (" + a + ")：" + v
		if k == "captcha" || k == "risk_control" || k == "login_expired" {
			// No free-text recovery directions for protected challenges.
			text = "若出现 " + k + "，停止自动操作，等待人工处理。"
		}
		hints = append(hints, hintLine{rank: 0, priority: pri, key: k, text: text})
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return "", err
	}
	golden, err := goldenAdvice(ctx, q, args, statusFilter)
	if err != nil {
		return "", err
	}
	hints = append(hints, golden...)
	return assembleAdvice(scope, hints), nil
}

// goldenAdvice loads at most one human-reviewed golden trajectory for the exact
// scope triple. statusFilter is the same canary-isolation filter used above, so
// ordinary tasks see active only and canary-marked tasks see active+canary.
// The distilled hint plus an ordered, reviewed-only anchor step sequence are
// rendered as reference-only advice (rank 2, after 异常 and 避坑). Raw
// trajectory_json is never injected wholesale. completion_specs is deliberately
// not read here: it is a suggestion-only archive and never influences execution.
func goldenAdvice(ctx context.Context, q hintQuerier, args []any, statusFilter string) ([]hintLine, error) {
	rows, err := q.QueryContext(ctx, `SELECT trajectory_json FROM golden_trajectories g
 WHERE workflow_id=? AND app_package=? AND page_anchor=? AND `+statusFilter+` AND tenant_id=? AND approved_at IS NOT NULL AND `+knowledgeRead("golden_trajectories")+`
 ORDER BY version DESC,id LIMIT 1`, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var hints []hintLine
	for rows.Next() {
		var raw string
		if err = rows.Scan(&raw); err != nil {
			return nil, err
		}
		var body struct {
			Hint      string   `json:"hint"`
			AnchorIDs []string `json:"anchor_ids"`
		}
		if json.Unmarshal([]byte(raw), &body) != nil || !reviewedHint(body.Hint) || scrubUpload(body.Hint) != body.Hint {
			continue
		}
		text := "已审核成功路径参考（不改变门禁）：" + body.Hint
		if steps := formatGoldenSteps(body.AnchorIDs); steps != "" {
			text += "\n" + steps
		}
		hints = append(hints, hintLine{rank: 2, key: "golden", text: text})
	}
	if err = rows.Err(); err != nil {
		return nil, err
	}
	return hints, nil
}

// formatGoldenSteps keeps only reviewed-safe anchors and renders them as a
// compact ordered path. Rejected anchors are skipped; an empty result omits
// the step line entirely. Reference-only: never changes gates.
func formatGoldenSteps(ids []string) string {
	var steps []string
	for _, id := range ids {
		id = strings.TrimSpace(id)
		if !reviewedHint(id) {
			continue
		}
		steps = append(steps, id)
	}
	if len(steps) == 0 {
		return ""
	}
	return "步骤顺序：" + strings.Join(steps, " → ")
}

// A reviewed golden is a separate asset. Its original proposal normally stays
// candidate; neither a missing source nor an unknown/revoked status is usable.
const generalGoldenSourceJoin = `
 JOIN control_candidates p ON p.id=g.source_cand_id AND p.kind='workflow_proposal'
  AND (p.status='candidate' OR (p.status='active' AND p.approved_at IS NOT NULL))
  AND p.tenant_id=g.tenant_id AND p.task_key=g.task_key AND p.app_package=g.app_package AND p.workflow_id=g.workflow_id`

// Recheck the source and consuming task in the hint query's own snapshot.
// Do not retain or reread raw reports to do this: those expire independently.
// For a scoped app, loadTaskContract already verifies the live grant. Also
// require the source device's current grant and the same signer on both tasks.
// The only unpinned profile is the built-in Settings reader.
const generalHintSourceOK = `EXISTS (
 SELECT 1 FROM control_tasks origin
 JOIN control_devices od ON od.id=origin.device_id AND od.tenant_id=origin.tenant_id AND od.revoked=0
 JOIN control_users owner ON owner.id=od.user_id AND owner.tenant_id=origin.tenant_id
 JOIN control_general_routes old_route ON old_route.task_id=origin.id
 JOIN control_tasks live ON live.id=? AND live.status='RUNNING' AND live.tenant_id=origin.tenant_id
  AND live.workflow_id=origin.workflow_id AND live.workflow_version=origin.workflow_version
 JOIN control_devices ld ON ld.id=live.device_id AND ld.tenant_id=live.tenant_id AND ld.user_id=owner.id AND ld.revoked=0
 JOIN control_general_routes cur ON cur.task_id=live.id AND cur.task_key=old_route.task_key
  AND cur.app_package=old_route.app_package AND cur.action=old_route.action AND cur.forbid_json=old_route.forbid_json
 WHERE origin.id=p.source_task AND origin.tenant_id=p.tenant_id AND origin.workflow_id=p.workflow_id
  AND origin.workflow_version=p.base_version AND old_route.task_key=p.task_key AND old_route.app_package=p.app_package
  AND ((p.kind='general_avoidance' AND origin.status IN ('FAILED','CANCELLED','PARTIAL_DONE','FALSE_DONE','OUT_OF_SCOPE','VERIFIED_DONE'))
   OR (p.kind='workflow_proposal' AND origin.status='VERIFIED_DONE'
   AND old_route.guard_violations=0 AND old_route.human_holds=0
   AND NOT EXISTS (SELECT 1 FROM control_task_user_ratings u WHERE u.task_id=origin.id AND u.rating='not_as_expected')))
  AND ((cur.action='' AND cur.app_package='` + settingsPkg + `') OR (cur.action='` + scopedGeneralProfile + `' AND EXISTS (
   SELECT 1 FROM control_general_scope_pins op
   JOIN control_general_scope_pins lp ON lp.task_id=live.id AND lp.signer_sha256=op.signer_sha256
   JOIN control_general_app_grants grant_src ON grant_src.tenant_id=origin.tenant_id AND grant_src.device_id=od.id
    AND grant_src.app_package=cur.app_package AND grant_src.signer_sha256=op.signer_sha256
   WHERE op.task_id=origin.id))))`

// Generic proposals are never directly executable. Read only human-approved,
// tenant/intent/package/page-exact hints and keep their shared 800-rune budget.
// Unlike legacy workflows there is deliberately NO "global" fallback.
func generalScopeAdvice(ctx context.Context, q hintQuerier, c workflowContract, scope fwScope, tenant string, input stepInput) (string, error) {
	args := []any{c.ID, tenant, c.TaskKey, scope.app}
	pageClause := "page_anchor=?"
	if c.ExecutionPolicy != nil && c.ExecutionPolicy.VerificationMode == "observed_v2" {
		// Only actual, authenticated current-step observations may select a hint.
		// Do not assume a sorted first element is the reviewed result anchor.
		pageClause = `page_anchor IN (SELECT resource_id FROM control_general_observation_atoms
		 WHERE task_id=? AND step_id=? AND app_package=? ORDER BY resource_id LIMIT 48)`
		args = append(args, input.TaskID, input.StepID, scope.app)
	} else {
		args = append(args, scope.anchor)
	}
	args = append(args, input.TaskID, input.TaskID, input.AppVersion)
	var hints []hintLine
	rows, e := q.QueryContext(ctx, `SELECT p.id,json_extract(p.payload,'$.hint') FROM control_candidates p
         WHERE p.workflow_id=? AND p.tenant_id=? AND p.task_key=? AND p.app_package=? AND p.`+pageClause+`
         AND p.kind='general_avoidance' AND p.status='active' AND p.approved_at IS NOT NULL
         AND `+generalHintSourceOK+` AND `+knowledgeRead("control_candidates")+` ORDER BY p.approved_at DESC,p.id LIMIT 3`, args...)
	if e != nil {
		return "", e
	}
	for rows.Next() {
		var id, v string
		if e = rows.Scan(&id, &v); e != nil {
			rows.Close()
			return "", e
		}
		if reviewedHint(v) && scrubUpload(v) == v {
			hints = append(hints, hintLine{rank: 1, key: id, text: "已审核的同类问题提示：" + v})
		}
	}
	e = rows.Err()
	rows.Close()
	if e != nil {
		return "", e
	}
	rows, e = q.QueryContext(ctx, `SELECT g.id,json_extract(g.trajectory_json,'$.hint') FROM golden_trajectories g`+generalGoldenSourceJoin+`
         WHERE g.workflow_id=? AND g.tenant_id=? AND g.task_key=? AND g.app_package=? AND g.`+pageClause+`
         AND p.page_anchor=g.page_anchor AND g.status='active' AND g.approved_at IS NOT NULL
         AND `+generalHintSourceOK+` AND `+knowledgeRead("golden_trajectories")+` ORDER BY g.version DESC,g.id LIMIT 1`, args...)
	if e != nil {
		return "", e
	}
	defer rows.Close()
	for rows.Next() {
		var id, v string
		if e = rows.Scan(&id, &v); e != nil {
			return "", e
		}
		if reviewedHint(v) && scrubUpload(v) == v {
			hints = append(hints, hintLine{rank: 2, key: id, text: "已审核的同类成功路径参考：" + v})
		}
	}
	if e = rows.Err(); e != nil {
		return "", e
	}
	return assembleAdvice(scope, hints), nil
}
