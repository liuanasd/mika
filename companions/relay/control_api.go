package main

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"database/sql"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"
)

type controlPlane struct {
	store           *controlStore
	stopOrigin      time.Time
	stopSecret      []byte // per-process STOP evidence, never an execution credential
	ownerHash       string
	redeemKey       []byte
	otaDir          string
	publicURL       string
	now             func() time.Time
	upstream        *stepUpstream
	limitsMu        sync.Mutex
	limits          map[string]limitEntry
	stopLimits      map[string]limitEntry // independent capacity for authenticated cancellation
	stepIngress     chan struct{}
	runIngress      telemetryLane
	feedbackIngress telemetryLane
}

type controlIdentity struct {
	cutoverOnly bool // existing claim: STOP/status only, never execution
	general     bool
	scoped      bool
	id          string
	version     int
	quota       int
	owner       bool
	tenant      string
}

func newControlPlane(store *controlStore, owner, publicURL, otaDir string, upstream *stepUpstream) *controlPlane {
	return &controlPlane{
		store: store, ownerHash: digest(owner), redeemKey: []byte(owner), otaDir: otaDir, publicURL: publicURL,
		stopOrigin: time.Now(), stopSecret: []byte(secret()),
		now: time.Now, upstream: upstream, limits: make(map[string]limitEntry),
		stepIngress: make(chan struct{}, 1),
		runIngress:  newTelemetryLane(runActiveSlots, runWaitingSlots), feedbackIngress: newTelemetryLane(feedbackActiveSlots, feedbackWaitingSlots),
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
	case "/api/v1/workflows":
		return true
	}
	for _, prefix := range []string{"/api/v1/auth/", "/api/v1/admin/", "/api/v1/agent/", "/api/v1/app/", "/api/v1/telemetry/", "/api/v1/memory/"} {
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
	case "/api/v1/auth/device", "/api/v1/workflows", "/api/v1/tasks/status", "/api/v1/app/latest", "/api/v1/admin/candidates":
		method = http.MethodGet
	case "/api/v1/auth/redeem", "/api/v1/auth/register", "/api/v1/auth/topup", "/api/v1/telemetry/runs", "/api/v1/tasks/dispatch", "/api/v1/tasks/claim", "/api/v1/tasks/state", "/api/v1/agent/step",
		"/api/v1/telemetry/feedback", "/api/v1/admin/invites", "/api/v1/admin/workflows", "/api/v1/admin/devices", "/api/v1/admin/promote",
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
	case "/api/v1/app/latest":
		c.latestAPK(w)
		return
	case "/api/v1/auth/register":
		controlError(w, http.StatusForbidden, "REGISTRATION_CLOSED")
		return
	case "/api/v1/auth/redeem":
		if !c.limit("redeem:"+client, 8, time.Minute) {
			c.redeem(w, r)
		} else {
			controlError(w, http.StatusTooManyRequests, "RATE_LIMITED")
		}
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
		c.feedbackIngress.serve(w, r, feedbackBodyMax, func() { c.feedback(w, r, identity) })
	case "/api/v1/auth/topup":
		c.topup(w, r, identity)
	case "/api/v1/telemetry/runs":
		c.runIngress.serve(w, r, runUploadBodyMax, func() { c.uploadRun(w, r, identity) })
	case "/api/v1/admin/invites":
		c.createInvite(w, r)
	case "/api/v1/admin/workflows":
		c.publishWorkflow(w, r)
	case "/api/v1/admin/devices":
		c.manageDevice(w, r)
	case "/api/v1/admin/candidates":
		c.listCandidates(w, r)
	case "/api/v1/admin/promote":
		c.promoteCandidate(w, r)
	case "/api/v1/admin/parents":
		c.createParentTaskHTTP(w, r)
	case "/api/v1/admin/dispatch-pause":
		c.setDispatchPauseHTTP(w, r)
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
		SELECT d.id,u.daily_quota,d.tenant_id FROM control_devices d JOIN control_users u ON u.id=d.user_id AND u.tenant_id=d.tenant_id
		WHERE d.token_hash=? AND d.fingerprint_hash=? AND d.revoked=0`, digest(token), digest(fingerprint)).
		Scan(&identity.id, &identity.quota, &identity.tenant)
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

func (c *controlPlane) createInvite(w http.ResponseWriter, r *http.Request) {
	var input struct {
		DailyQuota int    `json:"daily_quota"`
		ValidHours int    `json:"valid_hours"`
		TenantID   string `json:"tenant_id"`
	}
	if !decodeControl(w, r, 1024, &input) {
		return
	}
	if input.DailyQuota == 0 {
		input.DailyQuota = defaultDailyQuota
	}
	if input.ValidHours == 0 {
		input.ValidHours = 24
	}
	if input.TenantID == "" {
		input.TenantID = "default"
	}
	if input.DailyQuota < 1 || input.DailyQuota > 300 || input.ValidHours < 1 || input.ValidHours > 720 || (!validTenantID(input.TenantID) && input.TenantID != "default") {
		controlError(w, http.StatusBadRequest, "INVALID_INVITE_OPTIONS")
		return
	}
	if _, err := c.store.db.ExecContext(r.Context(), `INSERT OR IGNORE INTO control_tenants(id,display_name) VALUES(?,?)`, input.TenantID, input.TenantID); err != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	code := secret()[:24]
	expires := c.now().Add(time.Duration(input.ValidHours) * time.Hour)
	if _, err := c.store.db.ExecContext(r.Context(), "INSERT INTO control_invites(code_hash,expires_at,daily_quota,tenant_id) VALUES(?,?,?,?)",
		digest(code), expires.Unix(), input.DailyQuota, input.TenantID); err != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	writeJSON(w, http.StatusCreated, map[string]any{"invite_code": code, "expires_at": expires.UTC(), "daily_quota": input.DailyQuota, "tenant_id": input.TenantID})
}

func (c *controlPlane) redeem(w http.ResponseWriter, r *http.Request) {
	var input struct {
		Code        string `json:"invite_code"`
		Fingerprint string `json:"device_fingerprint"`
		Version     int    `json:"client_version_code"`
	}
	if !decodeControl(w, r, 2048, &input) {
		return
	}
	if len(input.Code) != 24 || !workflowIDPattern.MatchString(input.Code) || !fingerprintPattern.MatchString(input.Fingerprint) || r.Header.Get("Origin") != "" {
		controlError(w, http.StatusBadRequest, "INVALID_ACTIVATION")
		return
	}
	if input.Version < c.minVersion() {
		controlError(w, http.StatusUpgradeRequired, "CLIENT_UPDATE_REQUIRED")
		return
	}
	codeHash := digest(input.Code)
	fingerprint := digest(input.Fingerprint)
	mac := hmac.New(sha256.New, c.redeemKey)
	_, _ = io.WriteString(mac, "mika-device-v1:"+codeHash+":"+fingerprint)
	token := base64.RawURLEncoding.EncodeToString(mac.Sum(nil))
	ctx := r.Context()
	tx, err := c.store.db.BeginTx(ctx, nil)
	if err != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	defer tx.Rollback()
	var redeemed sql.NullString
	var quota int
	err = tx.QueryRowContext(ctx, "SELECT redeemed_device,daily_quota FROM control_invites WHERE code_hash=? AND expires_at>?", codeHash, c.now().Unix()).Scan(&redeemed, &quota)
	if errors.Is(err, sql.ErrNoRows) {
		controlError(w, http.StatusForbidden, "INVITE_UNAVAILABLE")
		return
	}
	if err != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	deviceID := redeemed.String
	if redeemed.Valid {
		var expected string
		err = tx.QueryRowContext(ctx, `SELECT d.fingerprint_hash,u.daily_quota FROM control_devices d
			JOIN control_users u ON u.id=d.user_id WHERE d.id=? AND d.token_hash=? AND d.revoked=0`,
			deviceID, digest(token)).Scan(&expected, &quota)
		if errors.Is(err, sql.ErrNoRows) || err == nil && !hmac.Equal([]byte(expected), []byte(fingerprint)) {
			controlError(w, http.StatusForbidden, "INVITE_UNAVAILABLE")
			return
		}
	} else {
		var existing string
		err = tx.QueryRowContext(ctx, "SELECT id FROM control_devices WHERE fingerprint_hash=?", fingerprint).Scan(&existing)
		if err == nil {
			controlError(w, http.StatusConflict, "DEVICE_ALREADY_REGISTERED")
			return
		}
		if errors.Is(err, sql.ErrNoRows) {
			deviceID = "dev_" + secret()[:22]
			userID := "usr_" + secret()[:22]
			var inviteTenant string
			_ = tx.QueryRowContext(ctx, "SELECT COALESCE(tenant_id,'default') FROM control_invites WHERE code_hash=?", codeHash).Scan(&inviteTenant)
			if inviteTenant == "" {
				inviteTenant = "default"
			}
			_, err = tx.ExecContext(ctx, "INSERT INTO control_users(id,daily_quota,tenant_id) VALUES(?,?,?)", userID, quota, inviteTenant)
			if err == nil {
				_, err = tx.ExecContext(ctx, "INSERT INTO control_devices(id,user_id,fingerprint_hash,token_hash,tenant_id) VALUES(?,?,?,?,?)", deviceID, userID, fingerprint, digest(token), inviteTenant)
			}
			if err == nil {
				_, err = tx.ExecContext(ctx, "UPDATE control_invites SET redeemed_device=? WHERE code_hash=?", deviceID, codeHash)
			}
		}
	}
	if err != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	remaining, err := c.remaining(ctx, tx, deviceID, quota)
	if err != nil || tx.Commit() != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"device_id": deviceID, "device_token": token, "daily_quota": quota, "remaining_tasks": remaining})
}

type rowQuery interface {
	QueryRowContext(ctx context.Context, query string, args ...any) *sql.Row
}

func (c *controlPlane) remaining(ctx context.Context, q rowQuery, device string, quota int) (int, error) {
	var used int
	err := q.QueryRowContext(ctx, "SELECT COUNT(*) FROM control_tasks WHERE device_id=? AND quota_day=?", device, c.store.quotaDay(c.now())).Scan(&used)
	return max(0, quota-used), err
}

func (c *controlPlane) deviceStatus(w http.ResponseWriter, r *http.Request, identity controlIdentity) {
	remaining, err := c.remaining(r.Context(), c.store.db, identity.id, identity.quota)
	if err != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	projection := map[string]any{"device_id": identity.id, "daily_quota": identity.quota, "remaining_tasks": remaining}
	if c.knowledgeCapable(r, identity) {
		projection["knowledge_capability"] = true
	}
	if c.stopCapable(r, identity) {
		projection["stop_capability"] = true
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusOK, projection)
}

func (c *controlPlane) manageDevice(w http.ResponseWriter, r *http.Request) {
	var input struct {
		DeviceID string `json:"device_id"`
		Quota    int    `json:"daily_quota"`
	}
	if !decodeControl(w, r, 2048, &input) {
		return
	}
	if !workflowIDPattern.MatchString(input.DeviceID) || input.Quota < 1 || input.Quota > 300 {
		controlError(w, http.StatusBadRequest, "INVALID_DEVICE_OPTIONS")
		return
	}
	result, err := c.store.db.ExecContext(r.Context(), "UPDATE control_users SET daily_quota=? WHERE id=(SELECT user_id FROM control_devices WHERE id=?)",
		input.Quota, input.DeviceID)
	if err != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	if count, _ := result.RowsAffected(); count != 1 {
		controlError(w, http.StatusNotFound, "DEVICE_NOT_FOUND")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"device_id": input.DeviceID, "daily_quota": input.Quota})
}

func boundedText(value string, maxLength int) bool {
	return utf8.ValidString(value) && utf8.RuneCountInString(value) <= maxLength && !strings.ContainsRune(value, '\x00')
}
