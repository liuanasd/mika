package main

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"regexp"
	"slices"
	"strings"
	"time"
)

// Trainer assets consist solely of server-known semantics. Approval of one
// version never approves its successor. Assets are public within the service;
// runtime evidence remains private to the tenant/device/application signature.
const trainerSchema = `
CREATE TABLE IF NOT EXISTS control_trainer_assets (
 asset_id TEXT NOT NULL, version INTEGER NOT NULL, kind TEXT NOT NULL,
 package_name TEXT NOT NULL, rom_family TEXT NOT NULL, android_api INTEGER NOT NULL,
 app_version TEXT NOT NULL, scope TEXT NOT NULL, intent TEXT NOT NULL, hint TEXT NOT NULL,
 route TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'canary', confidence INTEGER NOT NULL DEFAULT 60,
 created_at INTEGER NOT NULL, PRIMARY KEY(asset_id,version)
);
CREATE INDEX IF NOT EXISTS trainer_recall_v1 ON control_trainer_assets
 (package_name,android_api,app_version,scope,intent,kind,status,version DESC);
CREATE INDEX IF NOT EXISTS trainer_pending_v1 ON control_trainer_assets(status) WHERE status='pending_review';
CREATE TABLE IF NOT EXISTS control_trainer_runs (
 task_id TEXT NOT NULL REFERENCES control_plan_v2(task_id) ON DELETE CASCADE, asset_id TEXT NOT NULL,
 version INTEGER NOT NULL, kind TEXT NOT NULL, package_name TEXT NOT NULL, rom_family TEXT NOT NULL,
 android_api INTEGER NOT NULL, app_version TEXT NOT NULL, hit INTEGER NOT NULL, outcome TEXT NOT NULL,
 burst_executed INTEGER NOT NULL, burst_broken INTEGER NOT NULL, regression INTEGER NOT NULL,
 tenant_id TEXT NOT NULL, device_id TEXT NOT NULL, signing_digest TEXT NOT NULL,
 PRIMARY KEY(task_id,kind)
);
CREATE INDEX IF NOT EXISTS trainer_evidence_v1 ON control_trainer_runs
 (asset_id,version,kind,tenant_id,device_id,signing_digest,rom_family);
CREATE TABLE IF NOT EXISTS control_trainer_events (
 id INTEGER PRIMARY KEY, asset_id TEXT NOT NULL, version INTEGER NOT NULL,
 operation TEXT NOT NULL, prior_status TEXT NOT NULL, new_status TEXT NOT NULL,
 confidence INTEGER NOT NULL, recorded_at INTEGER NOT NULL, related_id TEXT NOT NULL DEFAULT '',
 related_version INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS trainer_event_log ON control_trainer_events(asset_id,version,id DESC);
CREATE TABLE IF NOT EXISTS control_learning_jobs (
 job_id TEXT PRIMARY KEY, window_from_ts INTEGER NOT NULL, window_to_ts INTEGER NOT NULL,
 status TEXT NOT NULL DEFAULT 'PENDING', stats_json TEXT NOT NULL DEFAULT '{}' CHECK(json_valid(stats_json)),
 created_at INTEGER NOT NULL, completed_at INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS learning_job_window ON control_learning_jobs(window_from_ts,window_to_ts);
CREATE TABLE IF NOT EXISTS control_trainer_experiences (
 exp_id TEXT PRIMARY KEY,
 exp_type TEXT NOT NULL CHECK(exp_type IN ('tip','shortcut')),
 package_name TEXT NOT NULL,
 app_version TEXT NOT NULL,
 intent TEXT NOT NULL,
 trigger_feature TEXT NOT NULL,
 content TEXT NOT NULL,
 status TEXT NOT NULL DEFAULT 'pending_review' CHECK(status IN ('pending_review','active','trusted','banned','demoted')),
 confidence INTEGER NOT NULL DEFAULT 60,
 hits INTEGER NOT NULL DEFAULT 0,
 successes INTEGER NOT NULL DEFAULT 0,
 failures INTEGER NOT NULL DEFAULT 0,
 ai_score INTEGER NOT NULL DEFAULT 0,
 created_at INTEGER NOT NULL,
 updated_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS trainer_exp_recall ON control_trainer_experiences(package_name, intent, status, confidence DESC);
` + trainerCapSchema + appAliasSchema + memoryLayersSchema + failureReflectionsSchema

type trainerAsset struct {
	ID         string `json:"asset_id"`
	Version    int    `json:"version"`
	Package    string `json:"package_name"`
	ROM        string `json:"rom_family"`
	AndroidAPI int    `json:"android_api"`
	AppVersion string `json:"app_version"`
	Scope      string `json:"scope"`
	Intent     string `json:"intent"`
	Hint       string `json:"hint"`
	Route      string `json:"route,omitempty"`
	MaxSteps   *int   `json:"max_steps,omitempty"`
	ScopeTask  string `json:"scope_task_id,omitempty"`
}

func trainerDaily(id string) bool { return strings.HasPrefix(id, "daily_") }

type trainerEval struct {
	ContentDigest *string `json:"content_digest,omitempty"`
	ID            string  `json:"asset_id"`
	Version       int     `json:"version"`
	Operation     string  `json:"operation"`
	Delta         int     `json:"delta,omitempty"`
	Into          string  `json:"merge_into,omitempty"`
	IntoVersion   int     `json:"merge_version,omitempty"`
}

var trainerAssetKey = regexp.MustCompile("^[a-z][a-z0-9_]{2,47}$")
var trainerVersion = regexp.MustCompile("^[1-9][0-9]{0,18}$")

func trainerROM(rom string) bool {
	return slices.Contains([]string{"OriginOS", "HyperOS", "ColorOS", "HarmonyOS", "OneUI", "AOSP"}, rom)
}
func (a trainerAsset) valid(kind string) bool {
	if !trainerAssetKey.MatchString(a.ID) || a.Version < 1 || a.Version > 1000000 || !trainerROM(a.ROM) ||
		a.AndroidAPI < 23 || a.AndroidAPI > 100 || !trainerVersion.MatchString(a.AppVersion) ||
		!packagePattern.MatchString(a.Package) || len(a.Package) > 160 || planV2Dashboard(a.Package) ||
		(a.Scope != "system" && a.Scope != "third_party") || len(trainerVocabulary[a.Intent]) == 0 || trainerHints[a.Hint] == "" {
		return false
	}
	if a.MaxSteps != nil || a.ScopeTask != "" {
		if a.MaxSteps == nil || *a.MaxSteps < 1 || *a.MaxSteps > trainerCapMax || !planV2TaskID.MatchString(a.ScopeTask) ||
			kind != "strategies" || a.Scope != "third_party" {
			return false
		}
	}
	return kind == "knowledge" && a.Route == "" || kind == "strategies" && slices.Contains([]string{"primary", "backup", "adaptive"}, a.Route)
}

// Decode exact field names only; reject aliases, duplicate keys and nulls.
func trainerRead(raw []byte, fields map[string]any) bool {
	d := json.NewDecoder(bytes.NewReader(raw))
	e := readRunObject(d, func(k string) error {
		if fields[k] == nil {
			return errInvalidRunJSON
		}
		var b json.RawMessage
		if d.Decode(&b) != nil || string(b) == "null" {
			return errInvalidRunJSON
		}
		return json.Unmarshal(b, fields[k])
	})
	if e != nil {
		return false
	}
	_, e = d.Token()
	return e == io.EOF
}
func (c *controlPlane) trainerMutation(ctx context.Context, kind string, raw []byte) (any, int) {
	bad := map[string]string{"error": "INVALID_TRAINER_MUTATION"}
	conflict := map[string]string{"error": "TRAINER_VERSION_CONFLICT"}
	unavailable := map[string]string{"error": "TRAINER_STORE_UNAVAILABLE"}
	var a trainerAsset
	var v trainerEval
	var requestedStatus *string
	if kind == "evaluations" {
		if !trainerRead(raw, map[string]any{"asset_id": &v.ID, "version": &v.Version, "operation": &v.Operation, "delta": &v.Delta, "merge_into": &v.Into, "merge_version": &v.IntoVersion, "content_digest": &v.ContentDigest}) ||
			(v.ContentDigest != nil && (v.Operation != "approve" || !validDigest(*v.ContentDigest))) ||
			(v.Operation == "approve" && trainerDaily(v.ID) && v.ContentDigest == nil) ||
			!trainerAssetKey.MatchString(v.ID) || v.Version < 1 || !slices.Contains([]string{"adjust", "merge", "stale", "approve", "reject"}, v.Operation) ||
			(v.Operation == "adjust" && (v.Delta == 0 || v.Delta < -20 || v.Delta > 20)) || (v.Operation != "adjust" && v.Delta != 0) ||
			(v.Operation == "merge" && (!trainerAssetKey.MatchString(v.Into) || v.IntoVersion < 1 || v.Into == v.ID)) ||
			(v.Operation != "merge" && (v.Into != "" || v.IntoVersion != 0)) {
			return bad, 400
		}
	} else {
		fields := map[string]any{"status": &requestedStatus, "asset_id": &a.ID, "version": &a.Version, "package_name": &a.Package, "rom_family": &a.ROM, "android_api": &a.AndroidAPI, "app_version": &a.AppVersion, "scope": &a.Scope, "intent": &a.Intent, "hint": &a.Hint, "route": &a.Route}
		if kind == "strategies" {
			fields["max_steps"], fields["scope_task_id"] = &a.MaxSteps, &a.ScopeTask
		}
		if !trainerRead(raw, fields) || !a.valid(kind) ||
			(trainerDaily(a.ID) && requestedStatus == nil) ||
			(requestedStatus != nil && (*requestedStatus != "pending_review" || a.MaxSteps != nil)) {
			return bad, 400
		}
	}
	ctx, cancel := context.WithTimeout(ctx, 750*time.Millisecond)
	defer cancel()
	tx, e := c.store.db.BeginTx(ctx, nil)
	if e != nil {
		return unavailable, 503
	}
	defer tx.Rollback()
	now := c.now().Unix()
	var id, prev, next, operation, related string
	var vers, score, relatedVersion int
	if kind == "evaluations" {
		id, vers, operation, related, relatedVersion = v.ID, v.Version, v.Operation, v.Into, v.IntoVersion
		e = tx.QueryRowContext(ctx, `SELECT status,confidence FROM control_trainer_assets WHERE asset_id=? AND version=?`, id, vers).Scan(&prev, &score)
		if errors.Is(e, sql.ErrNoRows) {
			return conflict, 409
		}
		if e != nil {
			return unavailable, 503
		}
		if v.Operation == "approve" || v.Operation == "reject" {
			// Review has its own closed grammar. It never edits a draft, raises
			// its score, reuses another asset's history or grants active status.
			if !trainerRead(raw, map[string]any{"asset_id": &v.ID, "version": &v.Version, "operation": &v.Operation, "content_digest": &v.ContentDigest}) {
				return bad, 400
			}
			if prev != "pending_review" {
				return conflict, 409
			}
			return trainerDecide(ctx, tx, v, score, now)
		}
		if prev != "active" && prev != "canary" {
			return conflict, 409
		}
		next = prev
		switch v.Operation {
		case "merge":
			var compatible bool
			// A merge can retire a duplicate, never transfer unverified counts.
			e = tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM control_trainer_assets a JOIN control_trainer_assets b
 ON a.kind=b.kind AND a.package_name=b.package_name AND a.android_api=b.android_api AND a.app_version=b.app_version
 AND a.scope=b.scope AND a.rom_family=b.rom_family AND a.intent=b.intent
 LEFT JOIN control_trainer_strategy_limits ca ON ca.asset_id=a.asset_id AND ca.version=a.version
 LEFT JOIN control_trainer_strategy_limits cb ON cb.asset_id=b.asset_id AND cb.version=b.version
 WHERE a.asset_id=? AND a.version=? AND b.asset_id=? AND b.version=? AND b.status='active'
 AND COALESCE(ca.scope_mac,'')=COALESCE(cb.scope_mac,'') AND COALESCE(ca.max_steps,0)=COALESCE(cb.max_steps,0))`, id, vers, v.Into, v.IntoVersion).Scan(&compatible)
			if e != nil {
				return unavailable, 503
			}
			if !compatible {
				return conflict, 409
			}
			next = "merged"
		case "stale":
			next = "stale"
		case "adjust":
			score = min(100, max(0, score+v.Delta))
			if score < 40 {
				next = "degraded"
			}
		}
		if _, e = tx.ExecContext(ctx, `UPDATE control_trainer_assets SET status=?,confidence=? WHERE asset_id=? AND version=?`, next, score, id, vers); e != nil {
			return unavailable, 503
		}
	} else {
		id, vers, operation, next, score = a.ID, a.Version, "publish", "canary", 60
		if requestedStatus != nil {
			operation, next = "submit", *requestedStatus
		}
		limit, binding := 0, ""
		if a.MaxSteps != nil {
			limit = *a.MaxSteps
			if binding, e = c.trainerScopeFromWitness(ctx, tx, a); errors.Is(e, sql.ErrNoRows) {
				return conflict, 409
			} else if e != nil {
				return unavailable, 503
			}
		}
		var version int
		var compatible, identical bool
		e = tx.QueryRowContext(ctx, `SELECT version,kind=? AND package_name=? AND rom_family=? AND android_api=? AND scope=? AND intent=?,
 app_version=? AND hint=? AND route=?,status,confidence FROM control_trainer_assets WHERE asset_id=? ORDER BY version DESC LIMIT 1`,
			kind, a.Package, a.ROM, a.AndroidAPI, a.Scope, a.Intent, a.AppVersion, a.Hint, a.Route, id).Scan(&version, &compatible, &identical, &prev, &score)
		if e != nil && !errors.Is(e, sql.ErrNoRows) {
			return unavailable, 503
		}
		if version > 0 && compatible && identical && vers == version {
			var same bool
			if e = tx.QueryRowContext(ctx, `SELECT COALESCE(l.max_steps,0)=? AND COALESCE(l.scope_mac,'')=?
 FROM control_trainer_assets a LEFT JOIN control_trainer_strategy_limits l USING(asset_id,version)
 WHERE a.asset_id=? AND a.version=?`, limit, binding, id, vers).Scan(&same); e != nil {
				return unavailable, 503
			} else if !same {
				return conflict, 409
			}
			return trainerMutationReply(id, vers, prev, score, true), 200
		}
		if vers != version+1 || version > 0 && (!compatible || prev == "pending_review") {
			return conflict, 409
		}
		// A measured trial must have a stable, uncapped fallback for the
		// identical asset and installed app version. It cannot replace it.
		if limit > 0 {
			var baseline bool
			if e = tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM control_trainer_assets a LEFT JOIN control_trainer_strategy_limits l USING(asset_id,version)
 WHERE a.asset_id=? AND a.app_version=? AND a.status='active' AND a.confidence>=40 AND l.scope_mac IS NULL)`, id, a.AppVersion).Scan(&baseline); e != nil {
				return unavailable, 503
			}
			if !baseline {
				return conflict, 409
			}
		}
		var duplicate bool
		e = tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM control_trainer_assets a LEFT JOIN control_trainer_strategy_limits l USING(asset_id,version) WHERE package_name=? AND android_api=? AND app_version=?
 AND scope=? AND (rom_family=? OR scope='third_party') AND intent=? AND kind=? AND hint=? AND route=? AND status IN ('active','canary','pending_review')
 AND COALESCE(l.scope_mac,'')=? AND COALESCE(l.max_steps,0)=?)`,
			a.Package, a.AndroidAPI, a.AppVersion, a.Scope, a.ROM, a.Intent, kind, a.Hint, a.Route, binding, limit).Scan(&duplicate)
		if e != nil {
			return unavailable, 503
		}
		if duplicate {
			return conflict, 409
		}
		// A superseded trial must not outlive a new version. Active snapshots
		// remain immutable fallbacks until explicitly revoked or degraded.
		if next == "canary" && trainerRetireTrial(ctx, tx, id, a.AppVersion, binding) != nil {
			return unavailable, 503
		}
		score = 60
		_, e = tx.ExecContext(ctx, `INSERT INTO control_trainer_assets(asset_id,version,kind,package_name,rom_family,android_api,app_version,scope,intent,hint,route,status,created_at)
 VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)`, id, vers, kind, a.Package, a.ROM, a.AndroidAPI, a.AppVersion, a.Scope, a.Intent, a.Hint, a.Route, next, now)
		if e != nil {
			return unavailable, 503
		}
		if limit > 0 {
			if _, e = tx.ExecContext(ctx, `INSERT INTO control_trainer_strategy_limits(asset_id,version,scope_mac,max_steps) VALUES(?,?,?,?)`, id, vers, binding, limit); e != nil {
				return unavailable, 503
			}
		}
	}
	if trainerEvent(ctx, tx, id, vers, operation, prev, next, score, now, related, relatedVersion) != nil || tx.Commit() != nil {
		return unavailable, 503
	}
	status := 201
	if kind == "evaluations" {
		status = 200
	}
	return trainerMutationReply(id, vers, next, score, false), status
}
func trainerMutationReply(id string, version int, status string, score int, duplicate bool) any {
	return map[string]any{"asset_id": id, "version": version, "status": status, "confidence": score, "duplicate": duplicate}
}
func trainerEvent(ctx context.Context, tx *sql.Tx, id string, version int, op, prior, next string, score int, now int64, related string, rv int) error {
	_, err := tx.ExecContext(ctx, `INSERT INTO control_trainer_events(asset_id,version,operation,prior_status,new_status,confidence,recorded_at,related_id,related_version)
 VALUES(?,?,?,?,?,?,?,?,?)`, id, version, op, prior, next, score, now, related, rv)
	return err
}
