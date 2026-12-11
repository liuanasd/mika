package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"slices"
	"strings"
	"unicode"
)

const scopedGeneralProfile = "read_only_scoped_v3"
const scopedGeneralCap = "general_explore_v3"
const scopedGeneralMin = 83

// Installed empty. Only a trusted local operator can configure registry entries and
// tenant+device grants. No HTTP endpoint, model output, task text, or client field can
// add a grant. Revocation is checked again on every claim and step.
const scopedGeneralSchema = `
CREATE TABLE IF NOT EXISTS control_general_app_registry(
 alias TEXT PRIMARY KEY CHECK(length(alias) BETWEEN 2 AND 64), app_package TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS control_general_app_grants(
 tenant_id TEXT NOT NULL, device_id TEXT NOT NULL REFERENCES control_devices(id),
 app_package TEXT NOT NULL, signer_sha256 TEXT NOT NULL CHECK(length(signer_sha256)=64), PRIMARY KEY(tenant_id,device_id,app_package));
CREATE TABLE IF NOT EXISTS control_general_scope_pins(
 task_id TEXT PRIMARY KEY REFERENCES control_tasks(id), signer_sha256 TEXT NOT NULL CHECK(length(signer_sha256)=64));
CREATE TRIGGER IF NOT EXISTS control_general_pin_scope_on_dispatch
 AFTER INSERT ON control_general_routes WHEN NEW.action='read_only_scoped_v3'
 BEGIN
 INSERT INTO control_general_scope_pins(task_id,signer_sha256) VALUES(NEW.task_id,
  (SELECT g.signer_sha256 FROM control_tasks t JOIN control_general_app_grants g
   ON g.device_id=t.device_id AND g.tenant_id=t.tenant_id AND g.app_package=NEW.app_package WHERE t.id=NEW.task_id));
 END;
CREATE TABLE IF NOT EXISTS control_general_action_targets(
 task_id TEXT NOT NULL, step_id TEXT NOT NULL, target_hash TEXT NOT NULL,
 target_resource TEXT NOT NULL,target_role TEXT NOT NULL, action_category TEXT NOT NULL,
 PRIMARY KEY(task_id,step_id), FOREIGN KEY(task_id,step_id) REFERENCES control_steps(task_id,step_id));
`

func scopedMode(w workflowContract) bool {
	return w.ID == generalID && w.ExecutionPolicy != nil && w.ExecutionPolicy.Profile == scopedGeneralProfile
}

func validScopedPackage(p string) bool {
	if !packagePattern.MatchString(p) || len(p) > 160 || p != strings.ToLower(p) {
		return false
	}
	for _, disallowed := range []string{"android", "com.android", "com.google.android", "com.wangzan101.mika"} {
		if p == disallowed || strings.HasPrefix(p, disallowed+".") {
			return false
		}
	}
	return true
}

func scopedAliasMatch(goal, alias string) bool {
	// Administrative product names (never fuzzy intent keywords). Do not find e.g.
	// an ASCII brand as a substring of an unrelated Latin word or package/URL.
	asciiWord := func(r byte) bool {
		return (r >= 'a' && r <= 'z') || (r >= '0' && r <= '9') || r == '_' || r == '.' || r == '/' || r == '@'
	}
	for offset := 0; offset < len(goal); {
		i := strings.Index(goal[offset:], alias)
		if i < 0 {
			return false
		}
		i += offset
		j := i + len(alias)
		if !(i > 0 && asciiWord(alias[0]) && asciiWord(goal[i-1])) && !(j < len(goal) && asciiWord(alias[len(alias)-1]) && asciiWord(goal[j])) {
			return true
		}
		offset = j
	}
	return false
}

func applyReviewedPackage(ctx context.Context, tx *sql.Tx, id controlIdentity, goal string, r *generalRoute) (code string, err error) {
	rows, e := tx.QueryContext(ctx, "SELECT alias,app_package FROM control_general_app_registry ORDER BY alias LIMIT 65")
	if e != nil {
		return "", e
	}
	defer rows.Close()
	target := ""
	n := 0
	normal := normalizeAlias(goal)
	for rows.Next() {
		var alias, pkg string
		if e = rows.Scan(&alias, &pkg); e != nil {
			return "", e
		}
		n++
		if n > 64 || !validScopedPackage(pkg) || len([]rune(alias)) < 2 || len(alias) > 128 || alias != normalizeAlias(alias) || strings.IndexFunc(alias, func(r rune) bool {
			return !(unicode.IsLetter(r) || unicode.IsDigit(r) || r == ' ' || r == '-' || r == '_')
		}) >= 0 {
			return "", errGeneralAction
		}
		if scopedAliasMatch(normal, alias) {
			compact := strings.ReplaceAll(normal, " ", "")
			for _, p := range []string{"不要打开", "禁止打开", "别打开", "不打开", "不进入", "不要进入", "不要使用", "禁止使用", "不要访问", "不得打开", "不允许打开", "do not open ", "do not use ", "without opening ", "never open ", "don't open "} {
				if strings.Contains(compact, strings.ReplaceAll(p+alias, " ", "")) {
					return "TARGET_APP_FORBIDDEN", nil
				}
			}
			if target != "" && target != pkg {
				return "AMBIGUOUS_APP_SCOPE", nil
			}
			target = pkg
		}
	}
	if e = rows.Err(); e != nil {
		return "", e
	}
	if e = rows.Close(); e != nil {
		return "", e
	}
	if target == "" {
		return "", nil
	}
	if !id.scoped || id.version < scopedGeneralMin {
		return "SCOPED_CAPABILITY_REQUIRED", nil
	}
	var grant bool
	if e = tx.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM control_general_app_grants WHERE tenant_id=? AND device_id=? AND app_package=?)", id.tenant, id.id, target).Scan(&grant); e != nil {
		return "", e
	}
	if !grant {
		return "APP_SCOPE_NOT_GRANTED", nil
	}
	r.Key = "ge_" + digest("general-v3\x00" + id.tenant + "\x00" + target + "\x00" + normal)[:24]
	r.Package, r.Action = target, scopedGeneralProfile
	return "", nil
}

func scopedTaskSigner(ctx context.Context, tx *sql.Tx, id, pkg string) (string, error) {
	var signer string
	e := tx.QueryRowContext(ctx, `SELECT p.signer_sha256 FROM control_tasks t JOIN control_general_app_grants g ON g.device_id=t.device_id AND g.tenant_id=t.tenant_id JOIN control_general_scope_pins p ON p.task_id=t.id AND p.signer_sha256=g.signer_sha256 WHERE t.id=? AND t.workflow_id=? AND g.app_package=? AND t.tenant_id IS NOT NULL AND EXISTS(SELECT 1 FROM control_general_app_registry a WHERE a.app_package=g.app_package)`, id, generalID, pkg).Scan(&signer)
	if errors.Is(e, sql.ErrNoRows) {
		return "", errGeneralAction
	}
	return signer, e
}
func loadScopedContract(r generalRoute, signer string) (workflowContract, error) {
	c := workflowContract{ID: generalID, Version: 2, MinClient: scopedGeneralMin, TaskKey: r.Key, ExecutionPolicy: &generalPolicy{Profile: scopedGeneralProfile, TargetSigner: signer, TaskKey: r.Key, Forbidden: r.Forbidden, VerificationMode: "inspection_only"}, Models: defaults3A, Scope: scopeBoundary{[]string{r.Package}, 15, 300, 15}}
	c.Pre.TargetPackage = r.Package
	c.Pre.Visible, c.Pre.LoginVisible = []string{}, []string{}
	c.Completion.Post.Package = r.Package
	c.Completion.Checkpoints = []checkpoint{}
	c.Completion.Post.Resources, c.Completion.Evidence.Required = []string{}, []string{}
	c.Error.FalseDone = "retry_once"
	c.Error.HardStop, c.Error.Pause, c.Error.Sleep = []string{}, []string{}, []string{}
	c.L2Rules = []l2Rule{}
	c.AppIntents = []json.RawMessage{}
	c.Prompt = "Inspect only the authorized application " + r.Package + ". No other application, link, text input, write or contact is allowed. To inspect a list or detail, use launch, fresh observe, scoped vertical scroll or a single locally verified harmless navigation ref. For a protected target, request_human_action with the actual category, ref and snapshotId from the current stable page; this only reports a proposed action and never performs it. If explicitly forbidden, it is non-overridable. Never try another path to the same action. If a verification, login or risk challenge appears, stop for a human; do not click or retry. Never reproduce personal data. If a verified read cannot be completed, use end_not_done. Explicit prohibitions: " + strings.Join(r.Forbidden, ",")
	if !validWorkflow(&c) {
		return workflowContract{}, errGeneralAction
	}
	return c, nil
}

// Only bind one structural control from the immediately preceding authenticated,
// stable observation. No raw labels, coords, view bounds, or model-supplied ids.
type scopedTarget struct{ ref, snap, resource, role, category string }

func boundScopedTarget(req modelRequest, call modelToolCall) (t scopedTarget, ok bool) {
	if !req.generalScoped || (call.Function.Name != "phone_tap" && call.Function.Name != "request_human_action") {
		return
	}
	var args map[string]string
	if !objectJSON([]byte(call.Function.Arguments), 512) || json.Unmarshal([]byte(call.Function.Arguments), &args) != nil {
		return
	}
	t.ref, t.snap = args["ref"], args["snapshotId"]
	if !generalRef.MatchString(t.ref) || !generalSnapshot.MatchString(t.snap) || t.snap != req.generalGuardFrame.snap {
		return
	}
	if call.Function.Name == "request_human_action" {
		t.category = args["category"]
		if len(args) != 3 || !guardCategory(t.category) {
			return
		}
	} else if len(args) != 2 {
		return
	}
	n, found := req.generalGuardFrame.refs[t.ref]
	if !found || n.resource == "" || !safeGuardResourceFor(n.resource, req.generalPackage) {
		return
	}
	t.resource, t.role = n.resource, n.role
	return t, true
}

func scopedTargetHash(id, step, snap, ref string) string {
	return digest("guard-v3\x00" + id + "\x00" + step + "\x00" + snap + "\x00" + ref)
}

func scopedTools(tools []modelTool, pkg string, frame guardScopedFrame) []modelTool {
	ts := genericTools(tools)
	out := make([]modelTool, 0, len(ts))
	for _, t := range ts {
		switch t.Function.Name {
		case "phone_open_link", "finish_observed_read":
			continue // third-party surface cannot start a deep link or return a Settings scalar.
		case "phone_launch_app":
			t.Function.Description = "Open the single authorized application; links, components and intent extras are not accepted."
			p, _ := json.Marshal(map[string]any{"type": "object", "properties": map[string]any{"package": map[string]any{"type": "string", "enum": []string{pkg}}}, "required": []string{"package"}, "additionalProperties": false})
			t.Function.Parameters = p
		case "phone_tap":
			if len(frame.refs) == 0 {
				continue
			}
			t.Function.Description = "Propose a harmless list/detail navigation on the latest verified structural ref only. A sensitive or unknown target cannot be clicked. For a protected action use the non-actuating request_human_action."
		case "request_human_action":
			if len(frame.refs) == 0 {
				continue
			}
			t.Function.Description = "Report the actual protected control from the latest authenticated observation; the handset independently rechecks its identity/category. This never clicks it. Do not substitute a different control."
			t.Function.Parameters = json.RawMessage(`{"type":"object","properties":{"category":{"type":"string","enum":["send_resume","send_message","submit","payment","delete"]},"ref":{"type":"string","pattern":"^@e[0-9]{1,5}$"},"snapshotId":{"type":"string","pattern":"^p[0-9]{1,12}$"}},"required":["category","ref","snapshotId"],"additionalProperties":false}`)
		}
		out = append(out, t)
	}
	return out
}

func safeGuardResourceFor(s, pkg string) bool {
	return (pkg == settingsPkg || validScopedPackage(pkg)) && safeResource(s, pkg) && guardAuditResourceName.MatchString(strings.TrimPrefix(s, pkg+":id/")) && !privateObservationAnchor.MatchString(strings.TrimPrefix(s, pkg+":id/"))
}

func verifyScopedEvent(ctx context.Context, tx *sql.Tx, id, tenant, sid string, e deviceGuardEvent) (bool, error) {
	var route string
	err := tx.QueryRowContext(ctx, `SELECT r.app_package FROM control_general_routes r JOIN control_tasks t ON t.id=r.task_id WHERE r.task_id=? AND t.tenant_id=? AND r.action=?`, id, tenant, scopedGeneralProfile).Scan(&route)
	if errors.Is(err, sql.ErrNoRows) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	if e.TargetResource == "" {
		return false, nil
	}
	if !safeGuardResourceFor(e.TargetResource, route) || !safeGuardRole(e.TargetRole) || !generalRef.MatchString(e.TargetRef) || !generalSnapshot.MatchString(e.SnapshotID) {
		return false, errGuardAudit
	}
	var resource, role, hash, category string
	err = tx.QueryRowContext(ctx, "SELECT target_resource,target_role,target_hash,action_category FROM control_general_action_targets WHERE task_id=? AND step_id=?", id, sid).Scan(&resource, &role, &hash, &category)
	if err != nil {
		return false, errGuardAudit
	}
	if resource != e.TargetResource || role != e.TargetRole || hash != scopedTargetHash(id, sid, e.SnapshotID, e.TargetRef) || (category != "" && category != e.Category) {
		return false, errGuardAudit
	}
	return true, nil
}

func scopedEventFieldsValid(e deviceGuardEvent) bool {
	if e.TargetResource == "" {
		return e.TargetRole == "" && e.TargetRef == "" && e.SnapshotID == ""
	}
	pkg, _, ok := strings.Cut(e.TargetResource, ":id/")
	return ok && safeGuardResourceFor(e.TargetResource, pkg) && safeGuardRole(e.TargetRole) && !slices.Contains([]string{"category_role", "target_unknown"}, e.TargetRole) && generalRef.MatchString(e.TargetRef) && generalSnapshot.MatchString(e.SnapshotID)
}
