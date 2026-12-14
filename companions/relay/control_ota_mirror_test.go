package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestOTAMirrorSharesCommittedManifest(t *testing.T) {
	const host = "relay.example.test"
	const owner = "test-owner-mirror-secret-with-enough-entropy"
	dir := t.TempDir()
	store, err := openControlStore(context.Background(), filepath.Join(dir, "control.db"), owner)
	if err != nil {
		t.Fatal(err)
	}
	defer store.db.Close()
	g := newGateway("https://"+host, owner, nil)
	g.control = newControlPlane(store, owner, g.base, dir, nil)

	fetch := func(method, path string) *httptest.ResponseRecorder {
		w := httptest.NewRecorder()
		g.ServeHTTP(w, httptest.NewRequest(method, "https://"+host+path, nil))
		return w
	}
	publish := func(vc int, name, notes string) {
		t.Helper()
		apk := []byte("fixture: " + name)
		hash := sha256.Sum256(apk)
		if err := os.WriteFile(filepath.Join(dir, name), apk, 0600); err != nil {
			t.Fatal(err)
		}
		data, err := json.Marshal(apkMetadata{
			Version: vc, VersionName: "0.6.4", MinVersion: 80,
			Filename: name, Size: int64(len(apk)), SHA256: hex.EncodeToString(hash[:]), Notes: notes,
		})
		if err != nil {
			t.Fatal(err)
		}
		stage := filepath.Join(dir, ".latest.staged")
		if err = os.WriteFile(stage, data, 0600); err != nil {
			t.Fatal(err)
		}
		if err = os.Rename(stage, filepath.Join(dir, "latest.json")); err != nil {
			t.Fatal(err)
		}
	}
	for _, x := range []struct {
		vc   int
		name string
	}{{88, "fixture-v88.apk"}, {89, "fixture-v89.apk"}} {
		publish(x.vc, x.name, "staged")
		a, b := fetch(http.MethodGet, "/api/v1/app/latest"), fetch(http.MethodGet, otaMirrorPath)
		if a.Code != 200 || b.Code != 200 || a.Body.String() != b.Body.String() {
			t.Fatalf("channel mismatch: primary=%d mirror=%d", a.Code, b.Code)
		}
		var meta apkMetadata
		if err = json.Unmarshal(b.Body.Bytes(), &meta); err != nil || meta.Version != x.vc ||
			meta.URL != "https://"+host+apkPrefix+x.name || meta.Filename != "" {
			t.Fatalf("unexpected metadata: %#v, %v", meta, err)
		}
	}
	w := fetch(http.MethodPost, otaMirrorPath)
	if w.Code != http.StatusMethodNotAllowed || w.Header().Get("Allow") != http.MethodGet {
		t.Fatalf("method restriction missing: %d", w.Code)
	}
	w = fetch(http.MethodGet, "/mika-relay/ota/control.db")
	if w.Code != http.StatusNotFound || strings.Contains(w.Body.String(), "OTA fixture") {
		t.Fatalf("unexpected access to sibling path: %d", w.Code)
	}
}
