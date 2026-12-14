package main

// v4.4 C02-2: zero-invite-code first-install registration.
//
// The old activation flow is gone (invites are closed), so a fresh install has no
// way to obtain a device token and forever shows "尚未识别本机凭据". Registration
// here is a proof-of-possession handshake, not an open door:
//
//   POST /api/v1/auth/challenge  {public_key, fingerprint}  -> {challenge}
//   POST /api/v1/auth/register   {public_key, fingerprint, challenge, signature} -> {deviceToken, deviceId}
//
// The server never trusts the claimed fingerprint alone: the client must sign the
// single-use nonce with the private key whose SPKI it presented. Only a verified
// P-256 signature mints a device row and a 43-character bearer token.

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"database/sql"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strings"
	"time"
)

const (
	deviceChallengeTTL = 120 * time.Second
	deviceBodyLimit    = 8 << 10
)

func (c *controlPlane) ensureDeviceIdentitySchema(ctx context.Context) error {
	_, err := c.store.db.ExecContext(ctx, `
CREATE TABLE IF NOT EXISTS control_device_identities (
	device_id TEXT PRIMARY KEY,
	key_hash TEXT NOT NULL UNIQUE,
	public_key BLOB NOT NULL,
	created_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS control_device_challenges (
	key_hash TEXT PRIMARY KEY,
	nonce BLOB NOT NULL,
	expires_at INTEGER NOT NULL
);`)
	return err
}

type deviceRegistration struct {
	PublicKey   string `json:"public_key"`
	Fingerprint string `json:"fingerprint"`
	Challenge   string `json:"challenge"`
	Signature   string `json:"signature"`
	Name        string `json:"name"`
}

func decodeDeviceBody(w http.ResponseWriter, r *http.Request, into any) bool {
	if len(r.Header.Values("Content-Type")) != 1 || !strings.HasPrefix(r.Header.Get("Content-Type"), "application/json") {
		controlError(w, http.StatusUnsupportedMediaType, "INVALID_REQUEST")
		return false
	}
	raw, err := io.ReadAll(io.LimitReader(r.Body, deviceBodyLimit+1))
	if err != nil || len(raw) > deviceBodyLimit {
		controlError(w, http.StatusBadRequest, "INVALID_REQUEST")
		return false
	}
	if err := json.Unmarshal(raw, into); err != nil {
		controlError(w, http.StatusBadRequest, "INVALID_REQUEST")
		return false
	}
	return true
}

// parseDeviceKey accepts only an EC P-256 SPKI: the same primitive the handset's
// AndroidKeyStore identity uses, and cheap to verify.
func parseDeviceKey(encoded string) (*ecdsa.PublicKey, []byte, string, bool) {
	der, err := base64.StdEncoding.DecodeString(encoded)
	if err != nil || len(der) == 0 || len(der) > 512 {
		return nil, nil, "", false
	}
	parsed, err := x509.ParsePKIXPublicKey(der)
	if err != nil {
		return nil, nil, "", false
	}
	key, ok := parsed.(*ecdsa.PublicKey)
	if !ok || key.Curve != elliptic.P256() {
		return nil, nil, "", false
	}
	// key_hash binds the exact SPKI bytes, not a re-encoding of the point.
	sum := sha256.Sum256(der)
	return key, der, digest(base64.RawURLEncoding.EncodeToString(sum[:])), true
}

// VC89+ derives this value from the install key, not the hardware. Wiping
// AndroidKeyStore produces an independent device, never access to the old account.
func installFingerprint(der []byte) string {
	sum := sha256.Sum256(append([]byte("mika-install-spki-v1:"), der...))
	return hex.EncodeToString(sum[:])
}

func (c *controlPlane) deviceRegistrationLimited(w http.ResponseWriter, client, lane string, max int) bool {
	// gateway.client already verified the proxy hop and grouped IPv6 by /64.
	// Never reparse client-controlled headers or create an unmetered lane.
	if client == "" {
		client = "unknown"
	}
	if c.limit("reg:"+lane+":"+client, max, time.Hour) {
		controlError(w, http.StatusTooManyRequests, "RATE_LIMITED")
		return true
	}
	return false
}

func (c *controlPlane) issueDeviceChallenge(w http.ResponseWriter, r *http.Request, client string) {
	var body deviceRegistration
	if !decodeDeviceBody(w, r, &body) {
		return
	}
	if c.deviceRegistrationLimited(w, client, "challenge", 40) {
		return
	}
	_, _, keyHash, ok := parseDeviceKey(body.PublicKey)
	if !ok || !fingerprintPattern.MatchString(body.Fingerprint) {
		controlError(w, http.StatusBadRequest, "INVALID_DEVICE_KEY")
		return
	}
	nonce := make([]byte, 32)
	if _, err := rand.Read(nonce); err != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	now := c.now().Unix()
	if _, err := c.store.db.ExecContext(r.Context(), `
		INSERT INTO control_device_challenges (key_hash,nonce,expires_at) VALUES (?,?,?)
		ON CONFLICT(key_hash) DO UPDATE SET nonce=excluded.nonce,expires_at=excluded.expires_at`,
		keyHash, nonce, now+int64(deviceChallengeTTL/time.Second)); err != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	writeJSON(w, http.StatusOK, map[string]string{
		"challenge": base64.RawURLEncoding.EncodeToString(nonce),
	})
}

func (c *controlPlane) registerDevice(w http.ResponseWriter, r *http.Request, client string) {
	var body deviceRegistration
	if !decodeDeviceBody(w, r, &body) {
		return
	}
	if c.deviceRegistrationLimited(w, client, "register", 8) {
		return
	}
	key, der, keyHash, ok := parseDeviceKey(body.PublicKey)
	if !ok || !fingerprintPattern.MatchString(body.Fingerprint) {
		controlError(w, http.StatusBadRequest, "INVALID_DEVICE_KEY")
		return
	}
	nonce, err := base64.RawURLEncoding.DecodeString(body.Challenge)
	signature, sigErr := base64.StdEncoding.DecodeString(body.Signature)
	if err != nil || sigErr != nil || len(nonce) != 32 || len(signature) == 0 || len(signature) > 256 {
		controlError(w, http.StatusBadRequest, "INVALID_CHALLENGE")
		return
	}
	now := c.now().Unix()
	var stored []byte
	var expires int64
	err = c.store.db.QueryRowContext(r.Context(),
		`SELECT nonce,expires_at FROM control_device_challenges WHERE key_hash=?`, keyHash).Scan(&stored, &expires)
	if errors.Is(err, sql.ErrNoRows) || (err == nil && (expires <= now || !equalBytes(stored, nonce))) {
		controlError(w, http.StatusUnauthorized, "CHALLENGE_EXPIRED")
		return
	}
	if err != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	hashed := sha256.Sum256(nonce)
	if !ecdsa.VerifyASN1(key, hashed[:], signature) {
		// A bad signature burns nothing: the client may retry its own challenge,
		// while the per-IP limit still stops brute force.
		controlError(w, http.StatusUnauthorized, "SIGNATURE_INVALID")
		return
	}
	// Single use: consume only after a valid proof; a second attempt gets
	// CHALLENGE_CONSUMED because the row is already gone.
	res, err := c.store.db.ExecContext(r.Context(),
		`DELETE FROM control_device_challenges WHERE key_hash=? AND nonce=?`, keyHash, stored)
	if err != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	if n, _ := res.RowsAffected(); n != 1 {
		controlError(w, http.StatusUnauthorized, "CHALLENGE_CONSUMED")
		return
	}
	token := secret()
	fingerprintHash := digest(body.Fingerprint)

	tx, err := c.store.db.BeginTx(r.Context(), nil)
	if err != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	defer tx.Rollback()

	// Never grant a new key the previous user's account, including legacy
	// devices with no signing key. A revoked identity remains revoked.
	var deviceID, boundKey string
	var revoked int
	err = tx.QueryRowContext(r.Context(), `
		SELECT d.id, d.revoked, COALESCE(i.key_hash, '') FROM control_devices d
		LEFT JOIN control_device_identities i ON i.device_id=d.id
		WHERE d.fingerprint_hash=?`, fingerprintHash).Scan(&deviceID, &revoked, &boundKey)
	if err == nil && (revoked != 0 || boundKey != keyHash) {
		controlError(w, http.StatusConflict, "DEVICE_FINGERPRINT_BOUND")
		return
	}
	if errors.Is(err, sql.ErrNoRows) {
		// Token lost during an upgrade, but the original signing key survived:
		// only the proven key's deterministic VC89 fingerprint can replace its
		// legacy fingerprint. An arbitrary replacement is never accepted.
		err = tx.QueryRowContext(r.Context(), `
			SELECT i.device_id, COALESCE(d.revoked, 1) FROM control_device_identities i
			LEFT JOIN control_devices d ON d.id=i.device_id
			WHERE i.key_hash=?`, keyHash).Scan(&deviceID, &revoked)
		if err == nil && (revoked != 0 || body.Fingerprint != installFingerprint(der)) {
			controlError(w, http.StatusConflict, "DEVICE_KEY_BOUND")
			return
		}
	}
	switch {
	case errors.Is(err, sql.ErrNoRows):
		// Identifiers appear in receipts; never build either from bearer bytes.
		userID := "usr_" + secret()[:24]
		if _, err = tx.ExecContext(r.Context(), `
			INSERT INTO control_users (id,tier,daily_quota,tenant_id) VALUES (?,?,?,?)`, userID, "free", 10, "default"); err != nil {
			controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
			return
		}
		deviceID = "dev_" + secret()[:19]
		if _, err = tx.ExecContext(r.Context(), `
			INSERT INTO control_devices (id,user_id,fingerprint_hash,token_hash,revoked,tenant_id)
			VALUES (?,?,?,?,0,?)`, deviceID, userID, fingerprintHash, digest(token), "default"); err != nil {
			controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
			return
		}
		if _, err = tx.ExecContext(r.Context(), `
			INSERT INTO control_device_identities (device_id,key_hash,public_key,created_at) VALUES (?,?,?,?)`,
			deviceID, keyHash, der, now); err != nil {
			controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
			return
		}
	case err != nil:
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	default:
		if _, err = tx.ExecContext(r.Context(),
			`UPDATE control_devices SET token_hash=?,fingerprint_hash=? WHERE id=? AND revoked=0`,
			digest(token), fingerprintHash, deviceID); err != nil {
			controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
			return
		}
	}
	if err := tx.Commit(); err != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	writeJSON(w, http.StatusOK, map[string]string{"deviceToken": token, "deviceId": deviceID})
}

func equalBytes(a, b []byte) bool {
	if len(a) != len(b) {
		return false
	}
	var diff byte
	for i := range a {
		diff |= a[i] ^ b[i]
	}
	return diff == 0
}
