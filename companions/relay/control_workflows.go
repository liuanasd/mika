package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"
	"regexp"
	"strings"
)

type modelRoles struct {
	Fast    string `json:"fast_model"`
	Planner string `json:"planner_model"`
	Vision  string `json:"vision_model"`
}

var defaults3A = modelRoles{"cn:hy4flash-free", "cn:deepseek-v4.1-flash", "global:hy4flash-free"}

type scopeBoundary struct {
	AllowedPackages []string `json:"allowed_packages"`
	MaxSteps        int      `json:"max_steps"`
	MaxDurationSec  int      `json:"max_duration_sec"`
	QuotaPerRun     int      `json:"quota_per_run"`
}

type workflowContract struct {
	TaskKey         string            `json:"-"`
	ExecutionPolicy *generalPolicy    `json:"execution_policy,omitempty"`
	IntentAliases   []string          `json:"intent_aliases,omitempty"` // author-controlled exact natural-intent bindings, stripped from claim
	ID              string            `json:"workflow_id"`
	Version         int               `json:"version"`
	MinClient       int               `json:"min_client_version"`
	Prompt          string            `json:"system_prompt"`
	Models          modelRoles        `json:"model_roles"`
	Scope           scopeBoundary     `json:"scope_boundary"`
	AppIntents      []json.RawMessage `json:"app_intents"`
	L2Rules         []l2Rule          `json:"l2_rules"`
	Pre             struct {
		TargetPackage string   `json:"target_package"`
		Visible       []string `json:"required_resource_ids"`
		LoginVisible  []string `json:"login_visible_resource_ids"`
	} `json:"pre_conditions"`
	Completion struct {
		Checkpoints []checkpoint `json:"required_checkpoints"`
		Post        struct {
			Package   string   `json:"package_name"`
			Resources []string `json:"required_resource_ids"`
		} `json:"post_conditions"`
		Evidence struct {
			Required []string `json:"required"`
		} `json:"evidence_schema"`
	} `json:"completion_boundary"`
	Error struct {
		FalseDone string   `json:"on_false_done"`
		HardStop  []string `json:"hard_stop_patterns"`
		Sleep     []string `json:"sleep_patterns"`
		Pause     []string `json:"pause_patterns"`
	} `json:"error_boundary"`
}

type checkpoint struct {
	ID       string `json:"id"`
	Resource string `json:"resource_id"`
}

type l2Rule struct {
	Package string `json:"package_name"`
	Version string `json:"target_app_version"`
	Code    string `json:"error_code"`
	Hint    string `json:"hint"`
}

var (
	workflowIDPattern = regexp.MustCompile(`^[A-Za-z0-9_-]{1,80}$`)
	packagePattern    = regexp.MustCompile(`^[A-Za-z][A-Za-z0-9_]{0,63}(\.[A-Za-z][A-Za-z0-9_]{0,63}){1,11}$`)
	resourcePattern   = regexp.MustCompile(`^([A-Za-z][A-Za-z0-9_.]{0,199}:id/)?[A-Za-z_][A-Za-z0-9_]{0,100}$`)
)

func validWorkflow(c *workflowContract) bool {
	scope := c.Scope
	if !workflowIDPattern.MatchString(c.ID) || c.Version < 1 || c.MinClient < controlAPIVersion ||
		strings.TrimSpace(c.Prompt) == "" || len(c.Prompt) > 24<<10 ||
		scope.MaxSteps < 1 || scope.MaxSteps > 80 || scope.MaxDurationSec < 15 || scope.MaxDurationSec > 1800 ||
		scope.QuotaPerRun < 1 || scope.QuotaPerRun > 100 || len(scope.AllowedPackages) == 0 || len(scope.AllowedPackages) > 12 ||
		len(c.AppIntents) > 20 || len(c.L2Rules) > 48 {
		return false
	}
	if c.Models != defaults3A && c.Models != (modelRoles{}) {
		return false
	}
	c.Models = defaults3A
	packages := make(map[string]bool)
	for _, name := range scope.AllowedPackages {
		if !packagePattern.MatchString(name) || packages[name] {
			return false
		}
		packages[name] = true
	}
	if !packages[c.Pre.TargetPackage] || !packages[c.Completion.Post.Package] {
		return false
	}
	for _, ids := range [][]string{c.Pre.Visible, c.Pre.LoginVisible, c.Completion.Post.Resources} {
		if len(ids) > 24 {
			return false
		}
		for _, id := range ids {
			if !resourcePattern.MatchString(id) {
				return false
			}
		}
	}
	// Only the v2 authenticated readback contract may replace a preconfigured resource with
	// independent runtime structural and scalar evidence; all legacy proofs remain mandatory.
	inspection := c.ID == generalID && c.ExecutionPolicy != nil && c.ExecutionPolicy.Profile == "settings_readonly_v1" && c.ExecutionPolicy.VerificationMode == "observed_v2" && c.MinClient >= generalMin && scope.MaxSteps <= 15 && scope.QuotaPerRun <= 15 && len(scope.AllowedPackages) == 1 && scope.AllowedPackages[0] == settingsPkg && c.Pre.TargetPackage == settingsPkg && c.Completion.Post.Package == settingsPkg
	inspection = inspection || (scopedMode(*c) && validDigest(c.ExecutionPolicy.TargetSigner) && c.ExecutionPolicy.VerificationMode == "inspection_only" && c.MinClient >= scopedGeneralMin && c.Scope.MaxSteps <= 15 && c.Scope.QuotaPerRun <= 15 && len(c.AppIntents) == 0 && len(c.L2Rules) == 0 && len(scope.AllowedPackages) == 1 && validScopedPackage(c.Pre.TargetPackage) && scope.AllowedPackages[0] == c.Pre.TargetPackage && c.Completion.Post.Package == c.Pre.TargetPackage)
	if inspection && (len(c.Completion.Checkpoints) != 0 || len(c.Completion.Post.Resources) != 0 || len(c.Completion.Evidence.Required) != 0) {
		return false
	}
	points := make(map[string]bool)
	if n := len(c.Completion.Checkpoints); (!inspection && n < 1) || n > 24 {
		return false
	}
	for _, point := range c.Completion.Checkpoints {
		if !workflowIDPattern.MatchString(point.ID) || !resourcePattern.MatchString(point.Resource) || points[point.ID] {
			return false
		}
		points[point.ID] = true
	}
	if n := len(c.Completion.Evidence.Required); (!inspection && n < 1) || n > len(points) {
		return false
	}
	for _, required := range c.Completion.Evidence.Required {
		if !points[required] {
			return false
		}
		delete(points, required)
	}
	if c.Error.FalseDone != "retry_once" && c.Error.FalseDone != "switch_model" {
		return false
	}
	for _, set := range [][]string{c.Error.HardStop, c.Error.Sleep, c.Error.Pause} {
		if len(set) > 20 {
			return false
		}
		for _, pattern := range set {
			if _, err := regexp.Compile(pattern); err != nil || len(pattern) > 180 || pattern == "" {
				return false
			}
		}
	}
	for _, rule := range c.L2Rules {
		if !packages[rule.Package] || !safeVersion(rule.Version) || !safeCode(rule.Code) || !validCandidateHint(rule.Hint) {
			return false
		}
	}
	return true
}

func (s *controlStore) workflow(ctx context.Context, id string, version int) (workflowContract, error) {
	var encrypted []byte
	var err error
	if version == 0 {
		err = s.db.QueryRowContext(ctx, "SELECT version,contract FROM control_workflows WHERE id=? AND active=1", id).Scan(&version, &encrypted)
	} else {
		err = s.db.QueryRowContext(ctx, "SELECT contract FROM control_workflows WHERE id=? AND version=?", id, version).Scan(&encrypted)
	}
	if err != nil {
		return workflowContract{}, err
	}
	return s.unprotect(id, version, encrypted)
}

func (c *controlPlane) workflows(w http.ResponseWriter, r *http.Request, identity controlIdentity) {
	if id := r.URL.Query().Get("id"); id != "" {
		contract, err := c.store.workflow(r.Context(), id, 0)
		if errors.Is(err, sql.ErrNoRows) || err == nil && !identity.owner && identity.version < contract.MinClient {
			controlError(w, http.StatusNotFound, "WORKFLOW_NOT_AVAILABLE")
		} else if err != nil {
			controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		} else {
			out := contract
			if !identity.owner {
				out = clientFacingContract(contract)
			}
			writeJSON(w, http.StatusOK, map[string]workflowContract{"workflow": out})
		}
		return
	}
	rows, err := c.store.db.QueryContext(r.Context(), "SELECT id,version,contract FROM control_workflows WHERE active=1 ORDER BY id")
	if err != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	defer rows.Close()
	contracts := make([]workflowContract, 0)
	for rows.Next() {
		var id string
		var version int
		var encrypted []byte
		if err := rows.Scan(&id, &version, &encrypted); err != nil {
			controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
			return
		}
		contract, err := c.store.unprotect(id, version, encrypted)
		if err != nil {
			controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
			return
		}
		if identity.owner || identity.version >= contract.MinClient {
			if !identity.owner {
				contract = clientFacingContract(contract)
			}
			contracts = append(contracts, contract)
		}
	}
	if rows.Err() != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	writeJSON(w, http.StatusOK, map[string][]workflowContract{"workflows": contracts})
}

func (c *controlPlane) publishWorkflow(w http.ResponseWriter, r *http.Request) {
	var contract workflowContract
	if !decodeControl(w, r, 64<<10, &contract) {
		return
	}
	if contract.ID == generalID || contract.ExecutionPolicy != nil || !validIntentAliases(contract.IntentAliases) || !validWorkflow(&contract) {
		controlError(w, http.StatusBadRequest, "INVALID_WORKFLOW_CONTRACT")
		return
	}
	ctx := r.Context()
	tx, err := c.store.db.BeginTx(ctx, nil)
	if err != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	defer tx.Rollback()
	var previous sql.NullInt64
	if err = tx.QueryRowContext(ctx, "SELECT MAX(version) FROM control_workflows WHERE id=?", contract.ID).Scan(&previous); err != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	if previous.Valid && contract.Version <= int(previous.Int64) {
		controlError(w, http.StatusConflict, "WORKFLOW_VERSION_CONFLICT")
		return
	}
	if err = c.publishWorkflowTx(ctx, tx, contract, ""); err != nil || tx.Commit() != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	writeJSON(w, http.StatusCreated, map[string]any{"workflow_id": contract.ID, "version": contract.Version, "status": "active"})
}

func (c *controlPlane) publishWorkflowTx(ctx context.Context, tx *sql.Tx, contract workflowContract, candidateID string) error {
	var previous sql.NullInt64
	if err := tx.QueryRowContext(ctx, "SELECT MAX(version) FROM control_workflows WHERE id=? AND active=1", contract.ID).Scan(&previous); err != nil {
		return err
	}
	encrypted, err := c.store.protect(contract)
	if err != nil {
		return err
	}
	if candidateID == "" {
		if _, err = tx.ExecContext(ctx, "UPDATE control_workflows SET active=0 WHERE id=? AND active=1", contract.ID); err != nil {
			return err
		}
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO control_workflows (id,version,contract,active,candidate_id,previous_version,activated_at)
		VALUES(?,?,?,?,NULLIF(?,''),?,?)`, contract.ID, contract.Version, encrypted, candidateID == "", candidateID, previous, c.now().Unix())
	if err != nil {
		return err
	}
	for _, alias := range contract.IntentAliases {
		if _, err = tx.ExecContext(ctx, "INSERT INTO control_intent_aliases(workflow_id,version,alias_hash) VALUES(?,?,?)", contract.ID, contract.Version, digest(normalizeAlias(alias))); err != nil {
			return err
		}
	}
	return nil
}
