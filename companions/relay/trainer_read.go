package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"net/url"
	"regexp"
	"slices"
	"strconv"
)

// Public technical metadata only. No request, observation, free-text reason,
// raw ref, credential, device/user identifier, URL, text or screenshot field
// can flow through these response types.
var trainerAssetFilter = regexp.MustCompile("^[a-z][a-z0-9_]{2,47}$")
var trainerReadROM = []string{"OriginOS", "HyperOS", "ColorOS", "HarmonyOS", "OneUI", "AOSP"}
var trainerReadStatus = []string{stateVerified, stateFailed, stateCancelled, planV2Unknown, stateFalse, statePartial, stateScope}
var trainerObstacles = []string{"none", "page_cycle", "no_change", "model", "blocked", "unresolved", "other"}

// Optional, paired Unix seconds in UTC. Never reinterpret a malformed or
// incomplete window as the historical, unbounded-in-time request.
func trainerWindow(kind string, q url.Values) (from, to int64, valid bool) {
	if !q.Has("from_ts") && !q.Has("to_ts") {
		return 0, 0, true
	}
	if (kind != "trajectories" && kind != "metrics") || q.Get("status") == "pending_review" {
		return 0, 0, false
	}
	parse := func(key string) (int64, bool) {
		v := q.Get(key)
		n, err := strconv.ParseInt(v, 10, 64)
		return n, len(q[key]) == 1 && err == nil && n > 0 && strconv.FormatInt(n, 10) == v
	}
	from, okFrom := parse("from_ts")
	to, okTo := parse("to_ts")
	return from, to, okFrom && okTo && to > from && to-from <= 86400
}

func validTrainerRead(kind string, q url.Values) bool {
	pending := kind == "metrics" && q.Get("status") == "pending_review"
	for key, values := range q {
		if len(values) != 1 || values[0] == "" {
			return false
		}
		v := values[0]
		if pending && key != "status" && key != "cursor" && key != "limit" && key != "kind" {
			return false
		}
		switch key {
		case "cursor", "limit", "version":
			n, e := strconv.ParseInt(v, 10, 64)
			if e != nil || n <= 0 || strconv.FormatInt(n, 10) != v || key == "limit" && (kind != "trajectories" && !pending || n > 24) || key == "version" && kind != "metrics" {
				return false
			}
		case "rom_family":
			if !slices.Contains(trainerReadROM, v) {
				return false
			}
		case "package_name":
			if len(v) > 160 || !packagePattern.MatchString(v) {
				return false
			}
		case "status":
			if !pending && (kind != "trajectories" || !slices.Contains(trainerReadStatus, v)) {
				return false
			}
		case "obstacle_type":
			if kind != "trajectories" || !slices.Contains(trainerObstacles, v) {
				return false
			}
		case "web_search", "steered":
			if kind != "trajectories" || (v != "true" && v != "false") {
				return false
			}
		case "kind":
			if kind != "metrics" || (v != "knowledge" && v != "strategies") {
				return false
			}
		case "asset_id":
			if kind != "metrics" || !trainerAssetFilter.MatchString(v) {
				return false
			}
		case "from_ts", "to_ts":
			// Validated as a pair below.
		default:
			return false
		}
	}
	_, _, valid := trainerWindow(kind, q)
	return valid
}

// classifyFailureCause is a deterministic failure attributor for daily learning.
func classifyFailureCause(obstacle, rebindErr string, verifiedCount int) string {
	switch {
	case rebindErr == "APP_SIGNING_MISMATCH":
		return "signing_drift"
	case rebindErr == "AMBIGUOUS_TARGET_REBIND" || rebindErr == "TARGET_NOT_FOUND":
		return "dynamic_list_shift"
	case obstacle == "page_cycle":
		return "navigation_cycle"
	case obstacle == "no_change":
		return "action_no_effect"
	case verifiedCount == 0:
		return "unverified_terminal"
	default:
		return "other_obstacle"
	}
}

type trainerAction struct {
	Step   int    `json:"step"`
	Action string `json:"action"`
	Result string `json:"result"`
	From   string `json:"from,omitempty"`
	To     string `json:"to,omitempty"`
}
type trainerTrajectory struct {
	ID         string `json:"trajectory_id"`
	Package    string `json:"package_ref"`
	ROM        string `json:"rom_family"`
	API        int    `json:"android_api"`
	AppVersion string `json:"app_version"`
	Status     string `json:"status"`
	Obstacle   string `json:"obstacle_type"`
	// v4.4 C10-1: deterministic cause for non-verified runs, attributed on read
	// so daily learning can group failures without a second inference.
	Cause    string          `json:"failure_cause,omitempty"`
	Web      bool            `json:"web_search"`
	Steered  bool            `json:"steered"`
	Steps    int             `json:"steps"`
	Archived int             `json:"archived_steps"`
	Actions  []trainerAction `json:"actions"`
}

func trainerObstacle(t *planV2Trace) string {
	if t.Guarded || t.HadHold {
		return "blocked"
	}
	if t.Unresolved != 0 || t.State == planV2Unknown {
		return "unresolved"
	}
	if t.Metrics != nil {
		if t.Metrics.PageCycleHints > 0 || t.Metrics.PageCycleStops > 0 {
			return "page_cycle"
		}
		if t.Metrics.Outages > 0 || t.Metrics.ReplyCorrections > 0 {
			return "model"
		}
	}
	for _, s := range t.Steps {
		if s.Result == "NO_CHANGE" {
			return "no_change"
		}
	}
	if t.FailureCode != "" {
		return "other"
	}
	return "none"
}

type trainerSample struct {
	id, pkg, rom, appVersion, kind, asset, status       string
	row, elapsed                                        int64
	api, version, steps, hit, burst, broken, regression int
	metricCalls, metricMetered                          int
	trace                                               planV2Trace
}

func (c *controlPlane) trainerProjection(s *trainerSample) trainerTrajectory {
	t := &s.trace
	out := trainerTrajectory{
		ID:      c.planV2MAC("trainer-run", t.TenantID, s.id)[:32],
		Package: c.planV2MAC("trainer-package", t.TenantID, s.pkg)[:24],
		ROM:     s.rom, API: s.api, AppVersion: s.appVersion, Status: s.status, Steps: s.steps, Archived: t.ArchivedSteps,
		Web: len(t.Web) != 0, Steered: t.Revision > 1, Obstacle: trainerObstacle(t), Actions: []trainerAction{},
	}
	if s.status != stateVerified {
		verified := 0
		if t.Confirmed {
			verified = 1
		}
		out.Cause = classifyFailureCause(out.Obstacle, t.FailureCode, verified)
	}
	anchor := func(a string) string {
		if a == "" || t.ExperienceV1 {
			return ""
		}
		return c.planV2MAC("trainer-page", t.TenantID, s.pkg, s.appVersion, s.rom, a)[:24]
	}
	for _, a := range t.Steps {
		if !slices.Contains(planV2ActionTypes, a.ActionType) ||
			!slices.Contains([]string{"APPLIED", "VERIFIED", "NO_CHANGE", "REJECTED", "UNKNOWN", "FAILED", "CANCELLED", "HELD"}, a.Result) {
			continue
		}
		out.Actions = append(out.Actions, trainerAction{a.Number, a.ActionType, a.Result, anchor(a.BeforeAnchor), anchor(a.PageAnchor)})
	}
	return out
}

// Select only rowids for the requested terminal interval before LIMIT. The
// extra row is the first unconsumed candidate, not part of this page. Using
// this exact id set for the protected read avoids a second sparse time scan
// and keeps the page and its continuation on the same SQLite snapshot.
// ?1: exclusive cursor; ?2: inclusive from (0 = legacy); ?3: exclusive to;
// ?4: maximum number of candidates that can reach the trace reader.
const trainerPageSQL = `WITH candidates AS MATERIALIZED (
 SELECT r.rowid AS seq FROM control_trainer_runs r
 WHERE r.rowid < ?1 AND (?2 = 0 OR EXISTS (
   SELECT 1 FROM control_tasks t
   WHERE t.id = r.task_id AND t.tenant_id = r.tenant_id AND t.device_id = r.device_id
    AND t.terminal_at >= ?2 AND t.terminal_at < ?3
 ))
 ORDER BY r.rowid DESC LIMIT (?4 + 1)
)
SELECT (SELECT json_group_array(seq) FROM (SELECT seq FROM candidates ORDER BY seq DESC LIMIT ?4)),
 COALESCE((SELECT seq FROM candidates ORDER BY seq DESC LIMIT 1 OFFSET ?4), 0)`

// A row in the historical index is NEVER sufficient. Recheck signed grant,
// revocation, expiry, device, exact app signer/version and witness on every
// export. Only the bounded page above can reach the trace and JSON filters.
const trainerReadSQL = `WITH recent AS MATERIALIZED (
 SELECT rowid AS seq,* FROM control_trainer_runs WHERE rowid IN (SELECT value FROM json_each(?))
)
SELECT r.seq,r.task_id,r.package_name,r.rom_family,r.android_api,r.app_version,r.kind,
 r.asset_id,r.version,r.hit,r.outcome,r.burst_executed,r.burst_broken,r.regression,
 t.terminal_at-t.created_at,COALESCE(cp.step_no,p.step_no_v2,p.step_no),
 COALESCE(json_array_length(p.trace_json,'$.Metrics.Calls'),0),
 CASE WHEN json_type(p.trace_json,'$.Metrics')='object' AND COALESCE(json_extract(p.trace_json,'$.Metrics.Incomplete'),0)=0 THEN 1 ELSE 0 END,
 CASE WHEN ? THEN json_object(
 'TaskID',p.task_id,'State',p.state,
 'Confirmed',json(CASE WHEN json_extract(p.trace_json,'$.Confirmed')=1 THEN 'true' ELSE 'false' END),
 'ExperienceOn',json(CASE WHEN json_extract(p.trace_json,'$.ExperienceOn')=1 THEN 'true' ELSE 'false' END),
 'LearningAllowed',json(CASE WHEN json_extract(p.trace_json,'$.LearningAllowed')=1 THEN 'true' ELSE 'false' END))
 ELSE p.trace_json END
FROM recent r
JOIN control_tasks t ON t.id=r.task_id AND t.device_id=r.device_id AND t.tenant_id=r.tenant_id
 AND t.status=r.outcome AND t.terminal_at>=t.created_at
JOIN control_plan_v2 p ON p.task_id=t.id AND p.invalidated=0 AND p.state=t.status
 AND length(p.trace_json)<=32768 AND json_extract(p.trace_json,'$.Guarded')=0 AND COALESCE(json_extract(p.trace_json,'$.HadHold'),0)=0
LEFT JOIN control_plan_v2_checkpoint cp ON cp.task_id=t.id
WHERE ` + trainerPreferenceOn + ` AND ((` + trainerAnonymousSource + `) OR
 (COALESCE(json_extract(p.trace_json,'$.ExperienceV1'),0)=0 AND ` + trainerLegacyUntouched + ` AND EXISTS (SELECT 1 FROM control_plan_learning_live l
 WHERE l.task_id=t.id AND l.device_id=t.device_id AND l.tenant_id=t.tenant_id
 AND l.purpose='distill' AND l.app_package=r.package_name AND l.app_version=r.app_version
 AND l.app_signer=r.signing_digest)))
 AND ` + planLearningEnabled + `
 AND (? OR r.kind='knowledge' OR NOT EXISTS (
 SELECT 1 FROM control_trainer_runs k WHERE k.task_id=r.task_id AND k.kind='knowledge'))
ORDER BY r.seq DESC`

func (s *trainerSample) read(rows *sql.Rows) error {
	var raw []byte
	if e := rows.Scan(&s.row, &s.id, &s.pkg, &s.rom, &s.api, &s.appVersion, &s.kind, &s.asset, &s.version,
		&s.hit, &s.status, &s.burst, &s.broken, &s.regression, &s.elapsed, &s.steps, &s.metricCalls, &s.metricMetered, &raw); e != nil {
		return e
	}
	if !planV2TaskID.MatchString(s.id) || !slices.Contains(trainerReadROM, s.rom) || !planKnowledgeVersion.MatchString(s.appVersion) ||
		!slices.Contains(trainerReadStatus, s.status) || s.kind != "knowledge" && s.kind != "strategies" ||
		s.asset != "" && !trainerAssetFilter.MatchString(s.asset) || json.Unmarshal(raw, &s.trace) != nil ||
		s.trace.TaskID != s.id || s.trace.State != s.status || (!s.trace.LearningAllowed && !s.trace.ExperienceOn) || s.trace.Guarded || s.trace.HadHold {
		return errors.New("invalid trainer source")
	}
	return nil
}
func (c *controlPlane) trainerRead(ctx context.Context, kind string, q url.Values) (any, error) {
	const scan = 64
	from, to, ok := trainerWindow(kind, q)
	if !ok {
		return nil, errors.New("invalid trainer window")
	}
	cursor := int64(1<<63 - 1)
	if q.Has("cursor") {
		cursor, _ = strconv.ParseInt(q.Get("cursor"), 10, 64)
	}
	limit := 12
	if q.Has("limit") {
		limit, _ = strconv.Atoi(q.Get("limit"))
	}
	tx, e := c.store.db.BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if e != nil {
		return nil, e
	}
	defer tx.Rollback()
	if kind == "metrics" && q.Get("status") == "pending_review" {
		return trainerPending(ctx, tx, q.Get("kind"), cursor, limit)
	}
	var page string
	var firstUnconsumed int64
	if e = tx.QueryRowContext(ctx, trainerPageSQL, cursor, from, to, scan).Scan(&page, &firstUnconsumed); e != nil {
		return nil, e
	}
	rows, e := tx.QueryContext(ctx, trainerReadSQL, page, kind == "metrics", kind == "metrics")
	if e != nil {
		return nil, e
	}
	defer rows.Close()
	output := map[string]any{}
	items := []trainerTrajectory{}
	groups := map[trainerKey]*trainerTotals{}
	var keys []trainerKey
	counts := map[string]int{}
	if firstUnconsumed > 0 {
		output["next_cursor"] = strconv.FormatInt(firstUnconsumed+1, 10)
	}
	for rows.Next() {
		var s trainerSample
		if e = s.read(rows); e != nil {
			return nil, e
		}
		if q.Has("package_name") && s.pkg != q.Get("package_name") || q.Has("rom_family") && s.rom != q.Get("rom_family") {
			continue
		}
		if kind == "metrics" {
			if q.Has("kind") && s.kind != q.Get("kind") {
				continue
			}
			counts[s.kind]++
			if q.Has("asset_id") && s.asset != q.Get("asset_id") || q.Has("version") && strconv.Itoa(s.version) != q.Get("version") {
				continue
			}
			key := trainerKey{s.kind, s.asset, s.version}
			if groups[key] == nil {
				groups[key] = &trainerTotals{}
				keys = append(keys, key)
			}
			groups[key].add(&s)
			continue
		}
		p := c.trainerProjection(&s)
		if q.Has("status") && q.Get("status") != p.Status || q.Has("web_search") && q.Get("web_search") != strconv.FormatBool(p.Web) ||
			q.Has("steered") && q.Get("steered") != strconv.FormatBool(p.Steered) || q.Has("obstacle_type") && q.Get("obstacle_type") != p.Obstacle {
			continue
		}
		if len(items) == limit {
			output["next_cursor"] = strconv.FormatInt(s.row+1, 10)
			break
		}
		items = append(items, p)
	}
	if e = rows.Err(); e != nil {
		return nil, e
	}
	if e = rows.Close(); e != nil {
		return nil, e
	}
	if e = tx.Commit(); e != nil {
		return nil, e
	}
	// Acknowledge the exact bounds bound to trainerPageSQL, including for
	// empty and continuation pages. Legacy and queue reads omit both fields.
	if from != 0 {
		output["from_ts"], output["to_ts"] = from, to
	}
	if kind == "metrics" {
		stats := make([]map[string]any, 0, len(keys))
		for _, k := range keys {
			stats = append(stats, groups[k].report(k, counts[k.kind]))
		}
		output["metrics"] = stats
		output["eligible_by_kind"] = counts
	} else {
		output["trajectories"] = items
	}
	return output, nil
}

type trainerKey struct {
	kind, asset string
	version     int
}
type trainerTotals struct {
	n, hits, verified, steps, calls, metered, bursts, breaks, regressions int
	seconds                                                               int64
}

func (m *trainerTotals) add(s *trainerSample) {
	m.n++
	m.hits += s.hit
	if s.status == stateVerified && s.trace.Confirmed {
		m.verified++
	}
	m.steps += s.steps
	m.seconds += s.elapsed
	if s.metricMetered == 1 {
		m.metered++
		m.calls += s.metricCalls
	}
	m.bursts += max(s.burst, s.broken)
	m.breaks += s.broken
	m.regressions += s.regression
}
func trainerRate(n, d int) any {
	if d == 0 {
		return nil
	}
	return float64(n) / float64(d)
}
func (m *trainerTotals) report(k trainerKey, eligible int) map[string]any {
	return map[string]any{
		"kind": k.kind, "asset_id": k.asset, "version": k.version,
		"tasks": m.n, "hits": m.hits, "eligible": eligible, "verified": m.verified,
		"hit_rate": trainerRate(m.hits, eligible), "success_rate": trainerRate(m.verified, m.n),
		"total_steps": m.steps, "avg_steps": trainerRate(m.steps, m.n),
		"total_seconds": m.seconds, "avg_seconds": trainerRate(int(m.seconds), m.n),
		"model_calls": m.calls, "metered_tasks": m.metered, "avg_model_calls": trainerRate(m.calls, m.metered),
		"bursts": m.bursts, "burst_breaks": m.breaks, "burst_break_rate": trainerRate(m.breaks, m.bursts),
		"regressions": m.regressions, "regression_rate": trainerRate(m.regressions, m.n),
	}
}
