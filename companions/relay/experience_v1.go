package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"io"
	"mime"
	"net/http"
)

// Default-on applies only to the negotiated anonymous Trainer lane, never to
// the older private sample/worker or raw task transport. No goal/screen body
// is put in the policy table.
const experienceSchema = `
CREATE TABLE IF NOT EXISTS control_device_experience (
 device_id TEXT NOT NULL REFERENCES control_devices(id) ON DELETE CASCADE,
 tenant_id TEXT NOT NULL,
 enabled INTEGER NOT NULL CHECK(enabled IN (0,1)),
 epoch INTEGER NOT NULL CHECK(epoch>=1),
 PRIMARY KEY(device_id,tenant_id)
);
`

const experienceModeHeader = "X-Mika-Experience"
const experiencePolicyHeader = "X-Mika-Experience-Policy"

func experienceMode(r *http.Request) (on, present bool) {
	x := r.Header.Values(experienceModeHeader)
	return len(x) == 1 && x[0] == "v1-on", len(x) != 0
}

type experienceQuery interface {
	QueryRowContext(context.Context, string, ...any) *sql.Row
}

func experiencePreference(ctx context.Context, db experienceQuery, tenant, device string) (bool, int64, error) {
	var on bool
	var epoch int64
	err := db.QueryRowContext(ctx, `SELECT enabled,epoch FROM control_device_experience
 WHERE tenant_id=? AND device_id=?`, tenant, device).Scan(&on, &epoch)
	if err == sql.ErrNoRows {
		return true, 0, nil
	}
	return on, epoch, err
}

func (c *controlPlane) setDeviceExperience(w http.ResponseWriter, r *http.Request, id controlIdentity) {
	h := r.Header.Values(experiencePolicyHeader)
	media, _, _ := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if len(h) != 1 || h[0] != "v1" || id.version < scopedGeneralMin || !id.general ||
		!hasControlDeviceBindingHeaders(r, id) || r.Header.Get(knowledgeDecisionHeader) != "" || media != "application/json" {
		controlError(w, http.StatusBadRequest, "EXPERIENCE_POLICY_INVALID")
		return
	}
	var enabled *bool
	d := json.NewDecoder(http.MaxBytesReader(w, r.Body, 128))
	err := readRunObject(d, func(k string) error {
		if k != "enabled" || enabled != nil || d.Decode(&enabled) != nil || enabled == nil {
			return errPlanCapability
		}
		return nil
	})
	if _, end := d.Token(); err != nil || end != io.EOF || enabled == nil {
		controlError(w, http.StatusBadRequest, "EXPERIENCE_POLICY_INVALID")
		return
	}
	ctx := r.Context()
	tx, err := c.store.db.BeginTx(ctx, nil)
	if err != nil {
		controlStorageError(w)
		return
	}
	defer tx.Rollback()
	if bound, e := liveControlDeviceBinding(ctx, tx, r, id); e != nil || !bound {
		controlError(w, http.StatusUnauthorized, "AUTHENTICATION_REQUIRED")
		return
	}
	on, epoch, err := experiencePreference(ctx, tx, id.tenant, id.id)
	if err != nil || !c.store.knowledgeCurrentTx(ctx, tx) {
		controlError(w, http.StatusConflict, "EXPERIENCE_POLICY_UNAVAILABLE")
		return
	}
	if *enabled != on {
		if _, err = tx.ExecContext(ctx, `INSERT INTO control_device_experience(device_id,tenant_id,enabled,epoch)
 VALUES(?,?,?,?) ON CONFLICT(device_id,tenant_id) DO UPDATE SET enabled=excluded.enabled,epoch=excluded.epoch`,
			id.id, id.tenant, *enabled, epoch+1); err != nil {
			controlStorageError(w)
			return
		}
		// Same witnessed monotonic head as revocation. A stale snapshot cannot
		// restore an earlier preference, even when the default was implicit.
		if _, err = tx.ExecContext(ctx, `UPDATE control_knowledge_head SET generation=generation+1,
 marker=lower(hex(randomblob(32))) WHERE singleton=1 AND frozen=0`); err != nil || !c.store.knowledgeCurrentTx(ctx, tx) {
			controlError(w, http.StatusConflict, "EXPERIENCE_POLICY_UNAVAILABLE")
			return
		}
	}
	if tx.Commit() != nil {
		controlStorageError(w)
		return
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusOK, map[string]bool{"experience_enabled": *enabled})
}

func (c *controlPlane) startExperience(ctx context.Context, tx *sql.Tx, r *http.Request, t *planV2Trace) {
	on, present := experienceMode(r)
	t.ExperienceV1 = present
	if !on {
		return
	}
	enabled, epoch, err := experiencePreference(ctx, tx, t.TenantID, t.DeviceID)
	if err == nil && enabled && c.store.knowledgeCurrentTx(ctx, tx) {
		t.ExperienceOn, t.ExperienceEpoch = true, epoch
	}
}

// Sticky within a task. An off frame or a policy epoch change invalidates
// existing hints/bursts; a later on frame cannot revive them.
func (c *controlPlane) refreshExperience(ctx context.Context, tx *sql.Tx, r *http.Request, t *planV2Trace) {
	if !t.ExperienceV1 || !t.ExperienceOn {
		return
	}
	on, _ := experienceMode(r)
	enabled, epoch, err := experiencePreference(ctx, tx, t.TenantID, t.DeviceID)
	if !on || err != nil || !enabled || epoch != t.ExperienceEpoch || !c.store.knowledgeCurrentTx(ctx, tx) {
		t.disableAnonymousExperience()
	}
}

func (t *planV2Trace) disableAnonymousExperience() {
	if t.ExperienceV1 {
		t.ExperienceOn = false
		t.TrainerHits, t.TrainerContext, t.BurstSample = nil, nil, nil
		// Do not erase an issued BurstRoute here: its preflight must reject
		// the old advice rather than treat it as an ordinary proposal.
	}
}

// Requires aliases r (trainer run) and p (its task trace). Epoch fencing
// permanently excludes closed generations even after opting back in.
const trainerAnonymousSource = `
 COALESCE(json_extract(p.trace_json,'$.ExperienceV1'),0)=1
 AND COALESCE(json_extract(p.trace_json,'$.ExperienceOn'),0)=1
 AND p.invalidated=0 AND p.state=r.outcome
 AND json_extract(p.trace_json,'$.TaskID')=r.task_id
 AND json_extract(p.trace_json,'$.TenantID')=r.tenant_id AND json_extract(p.trace_json,'$.DeviceID')=r.device_id
 AND json_extract(p.trace_json,'$.EntryPackage')=r.package_name AND json_extract(p.trace_json,'$.EntryVersion')=r.app_version
 AND json_extract(p.trace_json,'$.EntrySigningDigest')=r.signing_digest
 AND json_extract(p.trace_json,'$.TrainerContext.ROM')=r.rom_family
 AND json_extract(p.trace_json,'$.TrainerContext.AndroidAPI')=r.android_api
 AND COALESCE(json_extract(p.trace_json,'$.Guarded'),0)=0 AND COALESCE(json_extract(p.trace_json,'$.HadHold'),0)=0
 AND COALESCE(json_extract(p.trace_json,'$.Unresolved'),0)=0
 AND EXISTS(SELECT 1 FROM control_devices d WHERE d.id=r.device_id AND d.tenant_id=r.tenant_id AND d.revoked=0)
 AND COALESCE((SELECT CASE WHEN x.enabled=1 THEN x.epoch ELSE -1 END
 FROM control_device_experience x WHERE x.device_id=r.device_id AND x.tenant_id=r.tenant_id),0)
 =COALESCE(json_extract(p.trace_json,'$.ExperienceEpoch'),0)
 AND ` + knowledgeHeadOK

const trainerPreferenceOn = `NOT EXISTS(SELECT 1 FROM control_device_experience x
 WHERE x.device_id=r.device_id AND x.tenant_id=r.tenant_id AND x.enabled=0)`

const trainerLegacyUntouched = `NOT EXISTS(SELECT 1 FROM control_device_experience x
 WHERE x.device_id=r.device_id AND x.tenant_id=r.tenant_id)`
