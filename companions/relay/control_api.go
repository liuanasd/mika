package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"
)

type controlPlane struct {
	trainerSelectorBudget time.Duration // process-local; never read from a request or environment

	trainerTokenFile string
	trainerLane      chan struct{}
	trainerWake      chan struct{}
	store            *controlStore
	stopOrigin       time.Time
	stopSecret       []byte // per-process STOP evidence, never an execution credential
	ownerHash        string
	redeemKey        []byte
	otaDir           string
	publicURL        string
	now              func() time.Time
	upstream         *stepUpstream
	limitsMu         sync.Mutex
	limits           map[string]limitEntry
	stopLimits       map[string]limitEntry // independent capacity for authenticated cancellation
	visionMu         sync.Mutex
	vision           *planV2VisionCache
	stepIngress      chan struct{}
	runIngress       telemetryLane
	feedbackIngress  telemetryLane
}

type controlIdentity struct {
	cutoverOnly bool // existing claim: STOP/status only, never execution
	general     bool
	scoped      bool
	id          string
	version     int
	owner       bool
	tenant      string
}

func newControlPlane(store *controlStore, owner, publicURL, otaDir string, upstream *stepUpstream) *controlPlane {
	return &controlPlane{
		trainerSelectorBudget: trainerSelectionDeadline,
		store:                 store, ownerHash: digest(owner), redeemKey: []byte(owner), otaDir: otaDir, publicURL: publicURL,
		stopOrigin: time.Now(), stopSecret: []byte(secret()),
		now: time.Now, upstream: upstream, limits: make(map[string]limitEntry),
		stepIngress: make(chan struct{}, 1), trainerLane: make(chan struct{}, 1), trainerWake: make(chan struct{}, 1),
		runIngress: newTelemetryLane(runActiveSlots, runWaitingSlots), feedbackIngress: newTelemetryLane(feedbackActiveSlots, feedbackWaitingSlots),
	}
}

func controlError(w http.ResponseWriter, status int, code string) {
	writeJSON(w, status, map[string]any{"error": map[string]string{"code": code, "message": code}})
}

func decodeControl(w http.ResponseWriter, r *http.Request, size int64, dst any) bool {
	if content, _, _ := strings.Cut(r.Header.Get("Content-Type"), ";"); content != "application/json" {
		controlError(w, http.StatusUnsupportedMediaType, "JSON_REQUIRED")
		return false
	}
	decoder := json.NewDecoder(http.MaxBytesReader(w, r.Body, size))
	decoder.DisallowUnknownFields()
	err := decoder.Decode(dst)
	if err == nil {
		// Reject trailing data without allocating a second arbitrary JSON object.
		_, err = decoder.Token()
		if err == io.EOF {
			return true
		}
	}
	if r.URL.Path == "/api/v1/telemetry/feedback" {
		telemetryJSONError(w, err)
		return false
	}
	controlError(w, http.StatusBadRequest, "INVALID_REQUEST")
	return false
}

func controlRoute(path string) bool {
	switch path {
	case "/api/v1/workflows", otaMirrorPath:
		return true
	}
	for _, prefix := range []string{"/api/v1/auth/", "/api/v1/admin/", "/api/v1/agent/", "/api/v1/app/", "/api/v1/apps/", "/api/v1/telemetry/", "/api/v1/memory/"} {
		if strings.HasPrefix(path, prefix) {
			return true
		}
	}
	switch path {
	case "/api/v1/tasks/dispatch", "/api/v1/tasks/claim", "/api/v1/tasks/state", "/api/v1/tasks/status":
		return true
	}
	return false
}

func (c *controlPlane) serve(w http.ResponseWriter, r *http.Request, client string) {
	path := r.URL.Path
	method := http.MethodPost
	switch path {
	case "/api/v1/auth/device", "/api/v1/workflows", "/api/v1/tasks/status", "/api/v1/app/latest", otaMirrorPath, "/api/v1/admin/candidates":
		method = http.MethodGet
	case "/api/v1/auth/challenge", "/api/v1/auth/register", "/api/v1/telemetry/runs", "/api/v1/tasks/dispatch", "/api/v1/tasks/claim", "/api/v1/tasks/state", "/api/v1/agent/step",
		"/api/v1/apps/resolve", "/api/v1/telemetry/feedback", "/api/v1/admin/devices", "/api/v1/admin/workflows", "/api/v1/admin/promote",
		"/api/v1/admin/parents", "/api/v1/admin/dispatch-pause":
	case "/api/v1/memory/l3":
		// Dual method: GET read / POST write. Auth still required below.
		if r.Method != http.MethodGet && r.Method != http.MethodPost {
			w.Header().Set("Allow", "GET, POST")
			controlError(w, http.StatusMethodNotAllowed, "METHOD_NOT_ALLOWED")
			return
		}
		method = r.Method
	default:
		if strings.HasPrefix(path, "/api/v1/app/apk/") && (r.Method == http.MethodGet || r.Method == http.MethodHead) {
			c.serveAPK(w, r)
			return
		}
		controlError(w, http.StatusNotFound, "NOT_FOUND")
		return
	}
	if r.Method != method {
		w.Header().Set("Allow", method)
		controlError(w, http.StatusMethodNotAllowed, "METHOD_NOT_ALLOWED")
		return
	}
	if r.URL.RawQuery != "" && path != "/api/v1/workflows" && path != "/api/v1/tasks/status" && path != "/api/v1/memory/l3" {
		controlError(w, http.StatusBadRequest, "INVALID_REQUEST")
		return
	}
	switch path {
	case "/api/v1/app/latest", otaMirrorPath:
		c.latestAPK(w)
		return
	case "/api/v1/auth/challenge":
		c.issueDeviceChallenge(w, r, client)
		return
	case "/api/v1/auth/register":
		// v4.4 C02-2: invite codes are gone; only a verified key challenge registers.
		c.registerDevice(w, r, client)
		return
	}
	identity, status := c.authenticate(r)
	if status != http.StatusOK {
		code := "AUTHENTICATION_REQUIRED"
		if status == http.StatusUpgradeRequired {
			code = "CLIENT_UPDATE_REQUIRED"
		}
		if status == http.StatusServiceUnavailable {
			code = "CONTROL_STORAGE_UNAVAILABLE"
		}
		controlError(w, status, code)
		return
	}
	admin := strings.HasPrefix(path, "/api/v1/admin/")
	if admin && !identity.owner {
		controlError(w, http.StatusForbidden, "OWNER_REQUIRED")
		return
	}
	if identity.owner && !admin && path != "/api/v1/workflows" && path != "/api/v1/tasks/dispatch" && path != "/api/v1/tasks/status" {
		controlError(w, http.StatusForbidden, "DEVICE_REQUIRED")
		return
	}
	// A phone producing v2 observations never falls back to a remotely
	// dispatched v1 contract. A proposal is not an execution credential.
	v2 := r.Header.Values("X-Mika-Plan")
	if len(v2) != 0 {
		if len(v2) != 1 || v2[0] != "v2" || identity.version < scopedGeneralMin ||
			!hasControlDeviceBindingHeaders(r, identity) ||
			(path != "/api/v1/agent/step" && path != "/api/v1/tasks/state") {
			controlError(w, http.StatusBadRequest, "UNSUPPORTED_PLAN_PROTOCOL")
			return
		}
		w.Header().Set("Cache-Control", "no-store")
		if path == "/api/v1/tasks/state" {
			c.planV2State(w, r, identity)
			return
		}
	}
	// Classify a bounded state body once, after auth, before charging its
	// bucket. A missing optional proof header is not itself a STOP request.
	if path == "/api/v1/tasks/state" {
		c.changeTaskState(w, r, identity)
		return
	}
	if !identity.owner && c.limit(identity.id+":"+path, 4, time.Second) {
		w.Header().Set("Retry-After", "1")
		controlError(w, http.StatusTooManyRequests, "RATE_LIMITED")
		return
	}
	switch path {
	case "/api/v1/auth/device":
		c.deviceStatus(w, r, identity)
	case "/api/v1/workflows":
		c.workflows(w, r, identity)
	case "/api/v1/tasks/dispatch":
		c.dispatchTask(w, r, identity)
	case "/api/v1/tasks/claim":
		c.claimTask(w, r, identity)
	case "/api/v1/tasks/status":
		c.taskStatus(w, r, identity)
	case "/api/v1/agent/step":
		// Limit decoded model bodies and live inference separately from both
		// telemetry lanes. STOP, status and feedback never wait on this slot.
		select {
		case c.stepIngress <- struct{}{}:
			defer func() { <-c.stepIngress }()
			if len(v2) != 0 {
				c.planV2Step(w, r, identity)
			} else {
				c.agentStep(w, r, identity)
			}
		default:
			w.Header().Set("Retry-After", "1")
			controlError(w, http.StatusServiceUnavailable, "MODEL_STEP_BUSY")
		}
	case "/api/v1/telemetry/feedback":
		if len(r.Header.Values(experiencePolicyHeader)) != 0 {
			c.setDeviceExperience(w, r, identity)
			return
		}
		c.feedbackIngress.serve(w, r, feedbackBodyMax, func() { c.feedback(w, r, identity) })
	case "/api/v1/telemetry/runs":
		c.runIngress.serve(w, r, runUploadBodyMax, func() { c.uploadRun(w, r, identity) })
	case "/api/v1/admin/devices":
		c.revokeDevice(w, r)
	case "/api/v1/admin/workflows":
		c.publishWorkflow(w, r)
	case "/api/v1/admin/candidates":
		c.listCandidates(w, r)
	case "/api/v1/admin/promote":
		c.promoteCandidate(w, r)
	case "/api/v1/admin/parents":
		c.createParentTaskHTTP(w, r)
	case "/api/v1/admin/dispatch-pause":
		c.setDispatchPauseHTTP(w, r)
	case "/api/v1/apps/resolve":
		c.serveResolveApp(w, r, identity)
	case "/api/v1/memory/l3":
		if r.Method == http.MethodGet {
			c.getL3MemoryHTTP(w, r, identity)
		} else {
			c.putL3MemoryHTTP(w, r, identity)
		}
	}
}

func (c *controlPlane) limit(key string, max int, window time.Duration) bool {
	c.limitsMu.Lock()
	defer c.limitsMu.Unlock()
	return limitControlBucket(c.limits, key, max, window, c.now())
}

func (c *controlPlane) limitState(w http.ResponseWriter, id controlIdentity, lane string) bool {
	c.limitsMu.Lock()
	limits := c.limits
	if lane == stateCancelled {
		if c.stopLimits == nil {
			c.stopLimits = make(map[string]limitEntry)
		}
		limits = c.stopLimits
	}
	limited := limitControlBucket(limits, id.id+":/api/v1/tasks/state:"+lane, 4, time.Second, c.now())
	c.limitsMu.Unlock()
	if limited {
		w.Header().Set("Retry-After", "1")
		controlError(w, http.StatusTooManyRequests, "RATE_LIMITED")
	}
	return limited
}

func limitControlBucket(limits map[string]limitEntry, key string, max int, window time.Duration, now time.Time) bool {
	value := limits[key]
	if !now.Before(value.Until) {
		value = limitEntry{Until: now.Add(window)}
		if len(limits) >= 4096 {
			for key, entry := range limits {
				if !now.Before(entry.Until) {
					delete(limits, key)
				}
			}
			if len(limits) >= 4096 {
				return true
			}
		}
	}
	value.Count++
	limits[key] = value
	return value.Count > max
}

var fingerprintPattern = regexp.MustCompile(`^[a-f0-9]{64}$`)

func (c *controlPlane) minVersion() int {
	metadata, err := c.apkMetadata()
	if err != nil || metadata.MinVersion < controlAPIVersion {
		return controlAPIVersion
	}
	return metadata.MinVersion
}

func (c *controlPlane) authenticate(r *http.Request) (controlIdentity, int) {
	if len(r.Header.Values("Authorization")) != 1 || len(r.Header.Values("Origin")) != 0 {
		return controlIdentity{}, http.StatusUnauthorized
	}
	token := bearer(r)
	if token != "" && matches(token, c.ownerHash) {
		return controlIdentity{owner: true}, http.StatusOK
	}
	fingerprint := r.Header.Get("X-Mika-Device-Fingerprint")
	version, parseErr := strconv.Atoi(r.Header.Get("X-Mika-Version-Code"))
	if len(token) != 43 || !fingerprintPattern.MatchString(fingerprint) ||
		len(r.Header.Values("X-Mika-Device-Fingerprint")) != 1 || len(r.Header.Values("X-Mika-Version-Code")) != 1 ||
		parseErr != nil || strconv.Itoa(version) != r.Header.Get("X-Mika-Version-Code") {
		return controlIdentity{}, http.StatusUnauthorized
	}
	identity := controlIdentity{version: version, scoped: declaredCapability(r.Header.Values("X-Mika-Capabilities"), version, scopedGeneralMin, scopedGeneralCap), general: hasGeneralCapability(r.Header.Values("X-Mika-Capabilities"), version)}
	err := c.store.db.QueryRowContext(r.Context(), `
		SELECT d.id,d.tenant_id FROM control_devices d JOIN control_users u ON u.id=d.user_id AND u.tenant_id=d.tenant_id
		WHERE d.token_hash=? AND d.fingerprint_hash=? AND d.revoked=0`, digest(token), digest(fingerprint)).
		Scan(&identity.id, &identity.tenant)
	if errors.Is(err, sql.ErrNoRows) {
		return controlIdentity{}, http.StatusUnauthorized
	}
	if err != nil {
		return controlIdentity{}, http.StatusServiceUnavailable
	}
	if !validTenantID(identity.tenant) || strings.TrimSpace(identity.tenant) != identity.tenant {
		return controlIdentity{}, http.StatusUnauthorized
	}
	if version < c.minVersion() {
		// Only an existing, fully authenticated API v1 device can reach
		// either of these handlers. They must additionally prove the exact
		// original claim within the same task transaction.
		statusRead := r.Method == http.MethodGet && r.URL.Path == "/api/v1/tasks/status"
		stopOnly := r.Method == http.MethodPost && r.URL.Path == "/api/v1/tasks/state" && len(r.Header.Values(stopHeader)) == 0
		if version < controlAPIVersion || (!statusRead && !stopOnly) {
			return controlIdentity{}, http.StatusUpgradeRequired
		}
		identity.cutoverOnly = true
	}
	return identity, http.StatusOK
}

func (c *controlPlane) deviceStatus(w http.ResponseWriter, r *http.Request, identity controlIdentity) {
	projection := map[string]any{"device_id": identity.id, "unlimited": true}
	if identity.version >= scopedGeneralMin && identity.general {
		if c.upstream != nil && len(c.upstream.gateway.snapshot().visionProfiles()) > 0 {
			projection["vision_available"] = true
		}
		if enabled, _, err := experiencePreference(r.Context(), c.store.db, identity.tenant, identity.id); err == nil {
			projection["experience_enabled"] = enabled
		}
		// Lightweight client tuning, delivered per device so P0-2 navigation rules can be
		// adjusted from the Relay environment without rebuilding the app. Defaults match
		// the shipped client; bounds keep a misconfiguration from disabling safety limits.
		projection["privacy_back_limit"] = tuningInt("MIKA_PRIVACY_BACK_LIMIT", 3, 0, 10)
		projection["rebind_enabled"] = tuningBool("MIKA_REBIND_ENABLED", true)
		projection["rebind_limit"] = tuningInt("MIKA_REBIND_LIMIT", 1, 1, 4)
		projection["runtime_config"] = currentPlanV2RuntimeConfig()
	}
	if c.knowledgeCapable(r, identity) {
		projection["knowledge_capability"] = true
	}
	if c.stopCapable(r, identity) {
		projection["stop_capability"] = true
	}
	// An app that was killed has lost its task ID. Name only this device's own
	// lock holder, so the phone can end it; never another device's task or a list.
	// X-Mika-Lock: v1 (C03-1) projects FREE/BUSY/UNKNOWN with the lock generation;
	// a real DB failure must never be reported as "free" (503 instead).
	lockV1 := r.Header.Get("X-Mika-Lock") == "v1"
	if lockV1 {
		w.Header().Set("X-Mika-Lock", "v1")
	}
	task, status, lockGen, sideEffect, err := deviceLockSnapshot(r.Context(), c.store.db, identity)
	switch {
	case err == nil && task != "":
		if lockV1 {
			projection["lock_state"] = "BUSY"
			projection["lock_epoch"] = lockGen
			projection["active_task"] = map[string]any{
				"task_id": task, "status": status, "side_effect_state": sideEffect,
			}
		} else {
			projection["active_task"] = map[string]string{"task_id": task, "status": status}
		}
	case err == nil:
		if lockV1 {
			projection["lock_state"] = "FREE"
			projection["lock_epoch"] = lockGen
			projection["active_task"] = nil
		}
	default:
		if lockV1 {
			projection["lock_state"] = "UNKNOWN"
		}
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusOK, projection)
}

// rowQuerier lets the lock projection run on either a pool or an open transaction.
type rowQuerier interface {
	QueryRowContext(ctx context.Context, query string, args ...any) *sql.Row
}

// Read holder and free generation in one statement. A second standalone read
// would let a new holder appear between the absence check and the FREE reply.
func deviceLockSnapshot(ctx context.Context, db rowQuerier, id controlIdentity) (task, status string, epoch int64, sideEffect string, err error) {
	if db == nil || id.id == "" {
		return "", "", 0, "", sql.ErrNoRows
	}
	err = db.QueryRowContext(ctx, `WITH active AS (
 SELECT id, status, lock_epoch, side_effect_state FROM control_tasks
 WHERE device_id=?1 AND tenant_id=?2 AND status IN ('QUEUED','RUNNING','PAUSED_FOR_HUMAN')
)
SELECT COALESCE(a.id,''), COALESCE(a.status,''),
 CASE WHEN a.id IS NOT NULL THEN a.lock_epoch ELSE COALESCE((
  SELECT MAX(t.lock_epoch) FROM control_tasks t WHERE t.device_id=?1 AND t.tenant_id=?2
 ),1) END,
 CASE WHEN a.id IS NULL THEN ''
      WHEN a.side_effect_state != 'NOT_ISSUED' THEN a.side_effect_state
      WHEN EXISTS(SELECT 1 FROM control_plan_v2 p WHERE p.task_id=a.id
       AND (json_array_length(p.trace_json,'$.FolderV1.Objects')>0
         OR (json_extract(p.pending_json,'$.Checked')=1
          AND json_extract(p.pending_json,'$.Action') IN ('open_app','tap','double_tap','input_text','scroll','back','home','long_press','swipe','drag','multi_touch','saf_mkdir_v1'))))
      THEN 'UNKNOWN' ELSE 'NOT_ISSUED' END
FROM (SELECT 1) singleton LEFT JOIN active a ON 1=1`, id.id, id.tenant).
		Scan(&task, &status, &epoch, &sideEffect)
	// A one-shot preflight means Android may already have acted; neither the
	// projection nor revocation can prove that it did, or that it did not.
	return
}

// deviceLockEpoch reports the device's latest lock generation even while free, so a
// cancel idempotency check can never confuse a new task with an older generation.
func deviceLockEpoch(ctx context.Context, db rowQuerier, id controlIdentity) (int64, error) {
	if db == nil || id.id == "" {
		return 1, nil
	}
	var epoch int64
	err := db.QueryRowContext(ctx, `SELECT COALESCE(MAX(lock_epoch),1) FROM control_tasks
 WHERE device_id=? AND tenant_id=?`, id.id, id.tenant).Scan(&epoch)
	return epoch, err
}

// tuningInt reads a bounded integer from the Relay environment; an unset or invalid
// value falls back to the shipped default so a typo never removes a safety limit.
func tuningInt(key string, def, lo, hi int) int {
	v, err := strconv.Atoi(strings.TrimSpace(os.Getenv(key)))
	if err != nil || v < lo || v > hi {
		return def
	}
	return v
}

func tuningBool(key string, def bool) bool {
	switch strings.ToLower(strings.TrimSpace(os.Getenv(key))) {
	case "1", "true", "yes", "on":
		return true
	case "0", "false", "no", "off":
		return false
	default:
		return def
	}
}

// Device management is strictly owner-only (see serve). Old daily_quota
// payloads cannot alter authentication and revocation cannot be undone here.
// The existing device-rotation triggers invalidate outstanding action tickets.
func (c *controlPlane) revokeDevice(w http.ResponseWriter, r *http.Request) {
	if content, _, _ := strings.Cut(r.Header.Get("Content-Type"), ";"); content != "application/json" {
		controlError(w, http.StatusUnsupportedMediaType, "JSON_REQUIRED")
		return
	}
	var device, tenant, action string
	d := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1024))
	err := readRunObject(d, func(key string) error {
		switch key {
		case "device_id":
			return d.Decode(&device)
		case "tenant_id":
			return d.Decode(&tenant)
		case "action":
			return d.Decode(&action)
		default:
			return errInvalidRunJSON
		}
	})
	_, end := d.Token()
	if err != nil || end != io.EOF || action != "revoke" || !workflowIDPattern.MatchString(device) ||
		!validTenantID(tenant) || strings.TrimSpace(tenant) != tenant {
		controlError(w, http.StatusBadRequest, "INVALID_DEVICE_REVOCATION")
		return
	}
	res, err := c.store.db.ExecContext(r.Context(), "UPDATE control_devices SET revoked=1 WHERE id=? AND tenant_id=?", device, tenant)
	if err != nil {
		controlStorageError(w)
		return
	}
	count, err := res.RowsAffected()
	if err != nil {
		controlStorageError(w)
		return
	}
	if count != 1 {
		controlError(w, http.StatusNotFound, "DEVICE_NOT_FOUND")
		return
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusOK, map[string]any{"device_id": device, "revoked": true})
}

func boundedText(value string, maxLength int) bool {
	return utf8.ValidString(value) && utf8.RuneCountInString(value) <= maxLength && !strings.ContainsRune(value, '\x00')
}
