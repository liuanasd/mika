package main

import (
	"context"
	"database/sql"
	"encoding/json"
)

// Keep the failure visible to metrics. Only an unissued, evidenced supplier
// failure with a clean device prefix can be neutral for this specific suffix.
func neutralSupplierFailure(t *planV2Trace, h trainerHit, id string) bool {
	m := t.Metrics
	if t.TaskID != id || t.State != stateFailed || t.Confirmed || t.TaskKey == "" || t.Revision != 1 || t.Guarded || t.HadHold || t.Unresolved != 0 || t.BurstBroken || t.BurstRoute != nil ||
		t.AppPackage != h.Package || t.AppVersion != h.AppVersion || t.SigningDigest != h.Signer || t.TenantID != h.Tenant || t.DeviceID != h.Device ||
		t.ArchivedSteps != 0 || t.Unchanged || t.PagePeriod != 0 || t.PageCycleSince != 0 || m == nil || m.Incomplete || m.Version != 1 || m.PageCycleStops != 0 || m.PageCycleHints != 0 || m.RefCorrections != 0 || len(m.Calls) == 0 || len(t.Steps) == 0 {
		return false
	}
	for i, s := range t.Steps {
		if s.Number != i+1 || s.EvidenceID == "" || s.Result != "APPLIED" || s.Reason != "" || s.AppPackage != h.Package || i == 0 && s.ActionType != "open_app" {
			return false
		}
		switch s.ActionType {
		case "open_app", "tap", "scroll":
		default:
			return false
		}
	}
	if t.BurstAdmission != "" && t.BurstAdmission != "confirmed" {
		return false
	}
	if len(t.Steps) > 1 && h.Kind == "knowledge" && (t.BurstSample == nil || t.BurstSample.AfterMAC == "" || t.BurstSample.AfterMAC == t.BurstSample.BeforeMAC) {
		return false
	}
	step := len(t.Steps) + 1
	last := m.Calls[len(m.Calls)-1]
	if last.Step != step {
		return false
	}
	for _, call := range m.Calls {
		if call.Step > step || call.Step <= 0 || call.Overflow {
			return false
		}
		if call.Step != step {
			continue
		}
		if call.Cap < 128 || call.Route != "primary" && call.Route != "backup" {
			return false
		}
		switch call.Status {
		case 200:
			switch call.Output {
			case "missing_content", "null_content", "blank_content", "no_choices":
			default:
				return false
			}
			if call.DecisionAdmission != "" && call.DecisionAdmission != "blank" && call.DecisionAdmission != "blank_at_length" {
				return false
			}
		case 0, 408, 429, 500, 502, 503, 504:
			if call.Output != "" || call.DecisionAdmission != "" {
				return false
			}
		default:
			return false
		}
	}
	switch t.FailureCode {
	case "MODEL_EMPTY_OUTPUT":
		return last.Status == 200
	case "MODEL_UPSTREAM_TIMEOUT":
		return last.Status == 0 || last.Status == 408 || last.Status == 504
	case "MODEL_UPSTREAM_UNAVAILABLE":
		return last.Status == 0 || last.Status == 500 || last.Status == 502 || last.Status == 503 || last.Status == 504
	case "MODEL_UPSTREAM_RATE_LIMITED":
		return last.Status == 429
	}
	return false
}

// One bounded scan for both promotion and burst. Never prefilter outcomes:
// expired evidence, missing traces, UI failures and regressions break the suffix.
// A neutral row contributes zero successes; even it cannot bridge a changed edge.
func trainerSuffix(ctx context.Context, tx *sql.Tx, h trainerHit, burst *planV2Trace) (int, burstEdge) {
	var first burstEdge
	rows, err := tx.QueryContext(ctx, `SELECT r.task_id,r.outcome,
 (p.invalidated=0 AND p.state=r.outcome AND r.hit=1 AND r.regression=0 AND r.burst_broken=0 AND `+trainerPreferenceOn+` AND ((`+trainerAnonymousSource+`) OR
 (COALESCE(json_extract(p.trace_json,'$.ExperienceV1'),0)=0 AND `+trainerLegacyUntouched+` AND EXISTS(SELECT 1 FROM control_plan_learning_live l
 WHERE l.task_id=r.task_id AND l.purpose='distill' AND l.app_signer=r.signing_digest
 AND l.app_version=r.app_version AND l.app_package=r.package_name AND l.device_id=r.device_id AND l.tenant_id=r.tenant_id)))),
 CASE WHEN r.outcome='FAILED' AND length(p.trace_json)<=131072 THEN p.trace_json
 WHEN r.outcome='VERIFIED_DONE' THEN json_object('TaskKey',json_extract(p.trace_json,'$.TaskKey'),
 'Edge',json_extract(p.trace_json,'$.BurstSample'),
 'Eligible',COALESCE(json_extract(p.trace_json,'$.Revision')=1 AND json_extract(p.trace_json,'$.Confirmed')=1
 AND json_extract(p.trace_json,'$.Guarded')=0 AND json_extract(p.trace_json,'$.Unresolved')=0 AND coalesce(json_extract(p.trace_json,'$.HadHold'),0)=0,0)) END
 FROM control_trainer_runs r LEFT JOIN control_plan_v2 p ON p.task_id=r.task_id
 WHERE r.asset_id=? AND r.version=? AND r.kind=? AND r.tenant_id=? AND r.device_id=? AND r.signing_digest=? AND r.rom_family=?
 AND r.android_api=? AND r.package_name=? AND r.app_version=? ORDER BY r.rowid DESC LIMIT 12`,
		h.ID, h.Version, h.Kind, h.Tenant, h.Device, h.Signer, h.ROM, h.AndroidAPI, h.Package, h.AppVersion)
	if err != nil {
		return 0, first
	}
	defer rows.Close()
	seen := map[string]bool{}
	count := 0
	var bridge *burstEdge
	for count < 5 && rows.Next() {
		var id, outcome string
		var live bool
		var raw []byte
		if rows.Scan(&id, &outcome, &live, &raw) != nil || !live || id == "" || seen[id] || burst != nil && id == burst.TaskID {
			break
		}
		seen[id] = true
		var edge *burstEdge
		if outcome == stateFailed {
			var trace planV2Trace
			if json.Unmarshal(raw, &trace) != nil || !neutralSupplierFailure(&trace, h, id) || burst != nil && trace.TaskKey != burst.TaskKey {
				break
			}
			if len(trace.Steps) == 1 || burst == nil && h.Kind != "knowledge" {
				continue
			}
			edge = trace.BurstSample
			if burst == nil {
				if bridge != nil && *edge != *bridge {
					break
				}
				bridge = edge
				continue
			}
		} else if outcome == stateVerified {
			var proof struct {
				TaskKey  string
				Eligible int
				Edge     *burstEdge
			}
			if json.Unmarshal(raw, &proof) != nil || proof.Eligible != 1 {
				break
			}
			if burst == nil {
				// A normal promotion needs the same confirmed, unguarded
				// terminal proof as a burst. Only a bridge needs an edge.
				if bridge != nil && (proof.Edge == nil || *proof.Edge != *bridge) {
					break
				}
				bridge = nil
				count++
				continue
			}
			if proof.TaskKey != burst.TaskKey {
				break
			}
			edge = proof.Edge
		} else {
			break
		}
		if edge == nil || edge.AfterMAC == "" || edge.Index < 0 || edge.Type != "tap" && edge.Type != "scroll" || first.AfterMAC != "" && first != *edge {
			break
		}
		first = *edge
		if outcome == stateVerified {
			count++
		}
	}
	if rows.Err() != nil {
		return 0, burstEdge{}
	}
	return count, first
}
