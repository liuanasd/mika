package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"strings"
)

// bridgeCandidateAssets copies a distilled control_candidates row into the typed
// flywheel tables. Every insert is forced to status=candidate. Never touches
// live completion_boundary / scope_boundary and never auto-promotes.
func bridgeCandidateAssets(ctx context.Context, tx *sql.Tx, candidate optimizationCandidate, sourceID string) error {
	if sourceID == "" || candidate.Workflow == "" || candidate.Package == "" {
		return nil
	}
	anchor := pageAnchorFor(candidate)
	if candidate.Workflow == "general_explore" {
		// A workflow proposal is distinct from the human-readable golden sample.
		// Neither is a published contract; no surrogate L2/canary is activated.
		if candidate.Kind != "workflow_proposal" {
			return nil
		} // negatives are only control_candidates.
		if !validTenantID(candidate.Tenant) || !validGeneralKey(candidate.TaskKey) || !safeResource(candidate.PageAnchor, candidate.Package) {
			return fmt.Errorf("invalid general trajectory scope")
		}
		// New dashboard-proven runs get an entry-scoped golden; the associated
		// control candidate still carries the verified final resource. Legacy rows
		// and sources without authenticated dispatch metadata keep their old scope.
		qualifying, e := hasGeneralDispatchSource(ctx, tx, sourceID, candidate)
		if e != nil {
			return e
		}
		if qualifying {
			return insertGoldenCandidate(ctx, tx, candidate, sourceID, generalDashboardAnchor)
		}
		return insertGoldenCandidate(ctx, tx, candidate, sourceID, candidate.PageAnchor)
	}
	switch candidate.Kind {
	case "trajectory_fragment":
		if err := insertGoldenCandidate(ctx, tx, candidate, sourceID, anchor); err != nil {
			return err
		}
		return insertCompletionSuggestion(ctx, tx, candidate, sourceID, anchor)
	case "l2_rule":
		if err := insertErrorCandidate(ctx, tx, candidate, sourceID, anchor); err != nil {
			return err
		}
		return insertExceptionCandidate(ctx, tx, candidate, sourceID, anchor)
	default:
		return nil
	}
}

func pageAnchorFor(candidate optimizationCandidate) string {
	if safeResource(candidate.PageAnchor, candidate.Package) {
		return candidate.PageAnchor
	}
	for _, a := range candidate.Anchors {
		if a != "" {
			return a
		}
	}
	return "*"
}

func nextAssetVersion(ctx context.Context, tx *sql.Tx, table, where string, args ...any) (int, error) {
	var n int
	q := fmt.Sprintf("SELECT COALESCE(MAX(version),0)+1 FROM %s WHERE %s", table, where)
	if err := tx.QueryRowContext(ctx, q, args...).Scan(&n); err != nil {
		return 0, err
	}
	return n, nil
}

func insertGoldenCandidate(ctx context.Context, tx *sql.Tx, candidate optimizationCandidate, sourceID, anchor string) error {
	var exists int
	if err := tx.QueryRowContext(ctx, `SELECT COUNT(*) FROM golden_trajectories WHERE source_cand_id=?`, sourceID).Scan(&exists); err != nil {
		return err
	}
	if exists > 0 {
		return nil
	}
	version, err := nextAssetVersion(ctx, tx, "golden_trajectories",
		"workflow_id=? AND app_package=? AND page_anchor=?", candidate.Workflow, candidate.Package, anchor)
	if err != nil {
		return err
	}
	meta := map[string]any{
		"observed_tools":     candidate.ObservedTools,
		"kind":               candidate.Kind,
		"package_name":       candidate.Package,
		"target_app_version": candidate.AppVersion,
		"anchor_ids":         candidate.Anchors,
		"hint":               candidate.Hint,
		"base_version":       candidate.Version,
	}
	if anchor == generalDashboardAnchor && candidate.Workflow == generalID {
		nav, e := sourceEntryNavigation(ctx, tx, sourceID, candidate.Package)
		if e != nil {
			return e
		}
		if nav == nil {
			nav = []string{}
		}
		meta["entry_navigation"] = nav
		meta["verified_result_anchor"] = candidate.PageAnchor
	}
	body, err := json.Marshal(meta)
	if err != nil {
		return err
	}
	id := "gt_" + secret()[:24]
	tenant := candidate.Tenant
	if !validTenantID(tenant) {
		return fmt.Errorf("missing tenant on private trajectory")
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO golden_trajectories
		(id,workflow_id,app_package,page_anchor,version,status,trajectory_json,source_cand_id,tenant_id,task_key)
		VALUES(?,?,?,?,?,'candidate',?,?,?,?)`,
		id, candidate.Workflow, candidate.Package, anchor, version, string(body), sourceID, tenant, candidate.TaskKey)
	return err
}

func insertCompletionSuggestion(ctx context.Context, tx *sql.Tx, candidate optimizationCandidate, sourceID, anchor string) error {
	// Read-only suggestion archive only. Never updates an active/canary row and
	// never rewrites the live workflow completion_boundary.
	var exists int
	if err := tx.QueryRowContext(ctx, `SELECT COUNT(*) FROM completion_specs WHERE source_cand_id=?`, sourceID).Scan(&exists); err != nil {
		return err
	}
	if exists > 0 {
		return nil
	}
	version, err := nextAssetVersion(ctx, tx, "completion_specs",
		"workflow_id=? AND app_package=? AND page_anchor=?", candidate.Workflow, candidate.Package, anchor)
	if err != nil {
		return err
	}
	resources := candidate.Anchors
	if len(resources) == 0 {
		resources = []string{anchor}
	}
	body, err := json.Marshal(map[string]any{
		"suggestion_only": true,
		"resources":       resources,
		"note":            "candidate archive; does not alter live completion_boundary",
		"hint":            candidate.Hint,
	})
	if err != nil {
		return err
	}
	id := "cs_" + secret()[:24]
	_, err = tx.ExecContext(ctx, `INSERT INTO completion_specs
		(id,workflow_id,app_package,page_anchor,version,status,spec_json,source_cand_id,tenant_id)
		VALUES(?,?,?,?,?,'candidate',?,?,?)`,
		id, candidate.Workflow, candidate.Package, anchor, version, string(body), sourceID, candidate.Tenant)
	return err
}

func insertErrorCandidate(ctx context.Context, tx *sql.Tx, candidate optimizationCandidate, sourceID, anchor string) error {
	var exists int
	if err := tx.QueryRowContext(ctx, `SELECT COUNT(*) FROM error_taxonomy WHERE source_cand_id=?`, sourceID).Scan(&exists); err != nil {
		return err
	}
	if exists > 0 {
		return nil
	}
	code := candidate.Code
	if code == "" || !safeCode(code) {
		code = "EXECUTION_UNKNOWN"
	}
	version, err := nextAssetVersion(ctx, tx, "error_taxonomy",
		"workflow_id=? AND app_package=? AND page_anchor=? AND error_code=?",
		candidate.Workflow, candidate.Package, anchor, code)
	if err != nil {
		return err
	}
	hint := candidate.Hint
	if !validCandidateHint(hint) {
		hint = "观察到执行态异常时先 phone_observe 再局部重试。"
	}
	fp, _ := json.Marshal(map[string]string{"error_code": code})
	id := "et_" + secret()[:24]
	_, err = tx.ExecContext(ctx, `INSERT INTO error_taxonomy
		(id,workflow_id,app_package,page_anchor,error_code,category,fingerprint_json,action_policy,hint_text,version,status,source_cand_id,tenant_id)
		VALUES(?,?,?,?,?,'execution',?,'retry_local',?,?, 'candidate',?,?)`,
		id, candidate.Workflow, candidate.Package, anchor, code, string(fp), hint, version, sourceID, candidate.Tenant)
	return err
}

func insertExceptionCandidate(ctx context.Context, tx *sql.Tx, candidate optimizationCandidate, sourceID, anchor string) error {
	excType, action, ok := classifyException(candidate.Code)
	if !ok {
		return nil
	}
	var exists int
	if err := tx.QueryRowContext(ctx, `SELECT COUNT(*) FROM exception_playbooks WHERE source_cand_id=?`, sourceID).Scan(&exists); err != nil {
		return err
	}
	if exists > 0 {
		return nil
	}
	version, err := nextAssetVersion(ctx, tx, "exception_playbooks",
		"workflow_id=? AND app_package=? AND page_anchor=? AND exception_type=?",
		candidate.Workflow, candidate.Package, anchor, excType)
	if err != nil {
		return err
	}
	hint := candidate.Hint
	if !validCandidateHint(hint) {
		if action == "need_human" || action == "abort" {
			hint = "若出现该异常，停止自动操作，等待人工处理。"
		} else {
			hint = "先观察现场，再按已批准方式关闭或返回重试。"
		}
	}
	fp, _ := json.Marshal(map[string]string{"error_code": candidate.Code, "exception_type": excType})
	id := "ep_" + secret()[:24]
	_, err = tx.ExecContext(ctx, `INSERT INTO exception_playbooks
		(id,workflow_id,app_package,page_anchor,exception_type,fingerprint_json,recovery_action,recovery_hint,priority,version,status,source_cand_id,tenant_id)
		VALUES(?,?,?,?,?,?,?,?,0,?,'candidate',?,?)`,
		id, candidate.Workflow, candidate.Package, anchor, excType, string(fp), action, hint, version, sourceID, candidate.Tenant)
	return err
}

func classifyException(code string) (excType, action string, ok bool) {
	c := strings.ToUpper(strings.TrimSpace(code))
	switch {
	case strings.Contains(c, "CAPTCHA"):
		return "captcha", "need_human", true
	case strings.Contains(c, "LOGIN"):
		return "login_expired", "need_human", true
	case strings.Contains(c, "RISK"):
		return "risk_control", "need_human", true
	case strings.Contains(c, "POPUP"):
		return "popup", "dismiss_tap", true
	case strings.Contains(c, "AD") && (c == "AD" || strings.HasPrefix(c, "AD_") || strings.HasSuffix(c, "_AD")):
		return "ad", "dismiss_tap", true
	case strings.Contains(c, "NETWORK") || strings.Contains(c, "TIMEOUT") || c == "HTTP_429" || c == "HTTP_502":
		return "network", "back_retry", true
	default:
		return "", "", false
	}
}
