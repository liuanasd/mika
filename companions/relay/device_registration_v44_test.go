package main

// v4.4 C02-2: a fresh install with no invite must be able to register by proving
// possession of a P-256 key; nothing weaker may mint a device token.

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"
)

func devicePost(t *testing.T, g *gateway, host, path, fingerprint string, body map[string]any, want int) map[string]any {
	t.Helper()
	wire, _ := json.Marshal(body)
	r := httptest.NewRequest(http.MethodPost, "https://"+host+path, bytes.NewReader(wire))
	r.Header.Set("Content-Type", "application/json")
	r.Header.Set("X-Mika-Version-Code", "89")
	r.Header.Set("X-Mika-Device-Fingerprint", fingerprint)
	rec := httptest.NewRecorder()
	g.ServeHTTP(rec, r)
	if rec.Code != want {
		t.Fatalf("%s: want %d got %d: %s", path, want, rec.Code, rec.Body.String())
	}
	out := map[string]any{}
	_ = json.Unmarshal(rec.Body.Bytes(), &out)
	return out
}

func TestZeroInviteDeviceRegistration(t *testing.T) {
	const owner = "test-owner-secret-long-enough-for-a-fixture"
	const host = "relay.example.test"
	dir := t.TempDir()
	db, err := openControlStore(context.Background(), filepath.Join(dir, "control.db"), owner)
	if err != nil {
		t.Fatal(err)
	}
	defer db.db.Close()
	g := newGateway("https://"+host, owner, nil)
	g.control = newControlPlane(db, owner, g.base, dir, nil)

	fp := "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	der, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
	if err != nil {
		t.Fatal(err)
	}
	pub := base64.StdEncoding.EncodeToString(der)

	// No challenge is issued for a body without a real key.
	devicePost(t, g, host, "/api/v1/auth/challenge", fp, map[string]any{"public_key": "bm90LWEta2V5", "fingerprint": fp}, 400)
	challenged := devicePost(t, g, host, "/api/v1/auth/challenge", fp, map[string]any{"public_key": pub, "fingerprint": fp}, 200)
	challenge, _ := challenged["challenge"].(string)
	if challenge == "" {
		t.Fatal("missing challenge")
	}
	// A bare registration without the challenge proof must not create a device.
	devicePost(t, g, host, "/api/v1/auth/register", fp, map[string]any{
		"public_key": pub, "fingerprint": fp, "challenge": challenge, "signature": "AAAA"}, 401)
	var devices int
	if err := db.db.QueryRow("SELECT COUNT(*) FROM control_devices").Scan(&devices); err != nil || devices != 0 {
		t.Fatalf("unauthenticated registration wrote %d devices: %v", devices, err)
	}

	nonce, _ := base64.RawURLEncoding.DecodeString(challenge)
	sum := sha256.Sum256(nonce)
	sig, err := ecdsa.SignASN1(rand.Reader, key, sum[:])
	if err != nil {
		t.Fatal(err)
	}
	registered := devicePost(t, g, host, "/api/v1/auth/register", fp, map[string]any{
		"public_key": pub, "fingerprint": fp, "challenge": challenge,
		"signature": base64.StdEncoding.EncodeToString(sig)}, 200)
	token, _ := registered["deviceToken"].(string)
	if len(token) != 43 {
		t.Fatalf("bad token %q", token)
	}

	// The minted token authenticates the regular API for this exact fingerprint.
	r := httptest.NewRequest(http.MethodGet, "https://"+host+"/api/v1/auth/device", nil)
	r.Header.Set("X-Mika-Version-Code", "89")
	r.Header.Set("Authorization", "Bearer "+token)
	r.Header.Set("X-Mika-Device-Fingerprint", fp)
	rec := httptest.NewRecorder()
	g.ServeHTTP(rec, r)
	if rec.Code != 200 {
		t.Fatalf("registered token rejected: %d %s", rec.Code, rec.Body.String())
	}

	// The same nonce cannot be replayed for a second device.
	devicePost(t, g, host, "/api/v1/auth/register", fp, map[string]any{
		"public_key": pub, "fingerprint": fp, "challenge": challenge,
		"signature": base64.StdEncoding.EncodeToString(sig)}, 401)

	// A different key claiming the same fingerprint is refused, never a takeover.
	other, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	otherDER, _ := x509.MarshalPKIXPublicKey(&other.PublicKey)
	otherPub := base64.StdEncoding.EncodeToString(otherDER)
	ch := devicePost(t, g, host, "/api/v1/auth/challenge", fp, map[string]any{"public_key": otherPub, "fingerprint": fp}, 200)
	n2, _ := base64.RawURLEncoding.DecodeString(ch["challenge"].(string))
	s2, _ := ecdsa.SignASN1(rand.Reader, other, func() []byte { h := sha256.Sum256(n2); return h[:] }())
	devicePost(t, g, host, "/api/v1/auth/register", fp, map[string]any{
		"public_key": otherPub, "fingerprint": fp, "challenge": ch["challenge"],
		"signature": base64.StdEncoding.EncodeToString(s2)}, 409)
}
