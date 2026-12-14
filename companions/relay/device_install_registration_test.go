package main

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
)

const installHost = "relay.example.test"

func installGateway(t *testing.T) *gateway {
	t.Helper()
	const owner = "test-owner-secret-long-enough-for-a-fixture"
	dir := t.TempDir()
	db, err := openControlStore(context.Background(), filepath.Join(dir, "control.db"), owner)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.db.Close() })
	g := newGateway("https://"+installHost, owner, nil)
	g.control = newControlPlane(db, owner, g.base, dir, nil)
	return g
}

type testInstallation struct {
	key        *ecdsa.PrivateKey
	public, fp string
}

func newTestInstallation(t *testing.T) testInstallation {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	der, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
	if err != nil {
		t.Fatal(err)
	}
	return testInstallation{key, base64.StdEncoding.EncodeToString(der), installFingerprint(der)}
}

func (install testInstallation) register(t *testing.T, g *gateway, fp string, want int) (string, string) {
	t.Helper()
	body := map[string]any{"public_key": install.public, "fingerprint": fp}
	response := devicePost(t, g, installHost, "/api/v1/auth/challenge", fp, body, 200)
	nonce, err := base64.RawURLEncoding.DecodeString(response["challenge"].(string))
	if err != nil || len(nonce) != 32 {
		t.Fatal("invalid challenge")
	}
	sum := sha256.Sum256(nonce)
	sig, err := ecdsa.SignASN1(rand.Reader, install.key, sum[:])
	if err != nil {
		t.Fatal(err)
	}
	body["challenge"] = response["challenge"]
	body["signature"] = base64.StdEncoding.EncodeToString(sig)
	result := devicePost(t, g, installHost, "/api/v1/auth/register", fp, body, want)
	token, _ := result["deviceToken"].(string)
	id, _ := result["deviceId"].(string)
	if want == 200 && (len(token) != 43 || id == "") || want != 200 && (token != "" || id != "") {
		t.Fatal("unexpected registration credential state")
	}
	return token, id
}

func checkInstallAccess(t *testing.T, g *gateway, token, fp string, want int) {
	t.Helper()
	r := httptest.NewRequest(http.MethodGet, "https://"+installHost+"/api/v1/auth/device", nil)
	r.Header.Set("X-Mika-Version-Code", "89")
	r.Header.Set("Authorization", "Bearer "+token)
	r.Header.Set("X-Mika-Device-Fingerprint", fp)
	rec := httptest.NewRecorder()
	g.ServeHTTP(rec, r)
	if rec.Code != want {
		t.Fatalf("device auth status %d; want %d", rec.Code, want)
	}
}

func TestInstallRegistrationWipeAndReinstall(t *testing.T) {
	g := installGateway(t)
	first := newTestInstallation(t)
	oldToken, oldID := first.register(t, g, first.fp, 200)
	checkInstallAccess(t, g, oldToken, first.fp, 200)
	// Clearing app data replaces AndroidKeyStore, while ANDROID_ID is unchanged.
	fresh := newTestInstallation(t)
	fresh.register(t, g, first.fp, 409)
	token, id := fresh.register(t, g, fresh.fp, 200)
	if token == oldToken || id == oldID {
		t.Fatal("reinstall acquired old account")
	}
	checkInstallAccess(t, g, token, fresh.fp, 200)
	checkInstallAccess(t, g, token, first.fp, 401)
	checkInstallAccess(t, g, oldToken, first.fp, 200)
	var users int
	if err := g.control.store.db.QueryRow("SELECT COUNT(DISTINCT user_id) FROM control_devices").Scan(&users); err != nil || users != 2 {
		t.Fatalf("expected two independent users: %d %v", users, err)
	}
	// Retry after interrupted local storage: only this key's token rotates.
	next, nextID := fresh.register(t, g, fresh.fp, 200)
	if id != nextID || next == token {
		t.Fatal("same-key retry failed to rotate its own token")
	}
	checkInstallAccess(t, g, token, fresh.fp, 401)
	checkInstallAccess(t, g, next, fresh.fp, 200)
	checkInstallAccess(t, g, oldToken, first.fp, 200)
}

func TestInstallRegistrationLegacyUpgradeAndRevocation(t *testing.T) {
	g := installGateway(t)
	legacyFP := digest("mika-beta-device:same-hardware")
	legacy := newTestInstallation(t)
	token, id := legacy.register(t, g, legacyFP, 200)
	// Valid VC88 credentials continue authenticating without an enrollment.
	checkInstallAccess(t, g, token, legacyFP, 200)
	legacy.register(t, g, digest("arbitrary replacement"), 409)
	checkInstallAccess(t, g, token, legacyFP, 200)
	// Loss of the cached token but not its key permits exactly one target.
	next, nextID := legacy.register(t, g, legacy.fp, 200)
	if id != nextID {
		t.Fatal("upgrade orphaned the old identity")
	}
	checkInstallAccess(t, g, next, legacy.fp, 200)
	checkInstallAccess(t, g, token, legacyFP, 401)
	if _, err := g.control.store.db.Exec("UPDATE control_devices SET revoked=1 WHERE id=?", id); err != nil {
		t.Fatal(err)
	}
	legacy.register(t, g, legacy.fp, 409)
	legacy.register(t, g, legacyFP, 409)
	checkInstallAccess(t, g, next, legacy.fp, 401)
}

func TestInstallRegistrationProxyLanes(t *testing.T) {
	for _, tc := range []struct {
		name, peer, first, second string
		trusted, separate         bool
	}{
		{"proxy", "127.0.0.1:8301", "192.0.2.1", "192.0.2.2", true, true},
		{"proxy_disabled", "127.0.0.1:8301", "192.0.2.1", "192.0.2.2", false, false},
		{"public_peer", "198.51.100.2:8301", "192.0.2.1", "192.0.2.2", true, false},
		{"proxy_ipv6_group", "[::1]:8301", "2001:db8::1", "2001:db8::2", true, false},
		{"malformed_peer", "not-an-ip", "192.0.2.1", "192.0.2.2", true, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			g := installGateway(t)
			g.trustProxy = tc.trusted
			for endpoint, limit := range map[string]int{"challenge": 40, "register": 8} {
				// Syntactically valid JSON reaches the actual limiter before key parsing.
				for n := 0; n < limit+2; n++ {
					ip, want := tc.first, 400
					if n >= limit {
						want = 429
					}
					if n == limit+1 {
						ip = tc.second
						if tc.separate {
							want = 400
						}
					}
					r := httptest.NewRequest(http.MethodPost, "https://"+installHost+"/api/v1/auth/"+endpoint, strings.NewReader("{}"))
					r.RemoteAddr = tc.peer
					r.Header.Set("Content-Type", "application/json")
					// Spoofed prefixes must never produce extra rate-limit lanes.
					prefix := "203.0.113.11"
					if n%2 == 1 {
						prefix = "203.0.113.12"
					}
					r.Header.Set("X-Forwarded-For", prefix+", "+ip)
					rec := httptest.NewRecorder()
					g.ServeHTTP(rec, r)
					if rec.Code != want {
						t.Fatalf("%s request %d: got %d; want %d", endpoint, n+1, rec.Code, want)
					}
				}
			}
		})
	}
}
