package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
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

func TestOTAGenerationPointerStagesAndRollsBack(t *testing.T) {
	dir := t.TempDir()
	const filename = "fixed-channel.apk"
	const publicDownload = "https://public.example.test:8091/api/v1/app/apk/" + filename
	c := &controlPlane{otaDir: dir, publicURL: "https://direct.example.test"}

	stage := func(vc int) (string, string) {
		t.Helper()
		data := []byte(fmt.Sprintf("verified artifact v%d", vc))
		sum := sha256.Sum256(data)
		hash := hex.EncodeToString(sum[:])
		target := filepath.Join("releases", fmt.Sprintf("%d-%s", vc, hash))
		release := filepath.Join(dir, target)
		if err := os.MkdirAll(release, 0700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(release, filename), data, 0600); err != nil {
			t.Fatal(err)
		}
		body, err := json.Marshal(apkMetadata{Version: vc, VersionName: "0.6.4", MinVersion: 80,
			Filename: filename, URL: publicDownload, SHA256: hash, Size: int64(len(data))})
		if err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(release, "latest.json"), body, 0600); err != nil {
			t.Fatal(err)
		}
		return target, hash
	}
	activate := func(target string) {
		t.Helper()
		next := filepath.Join(dir, ".current.staged")
		if err := os.Symlink(target, next); err != nil {
			t.Fatal(err)
		}
		if err := os.Rename(next, filepath.Join(dir, "current")); err != nil {
			t.Fatal(err)
		}
	}
	verify := func(vc int, hash string) {
		t.Helper()
		m, err := c.apkMetadata()
		if err != nil || m.Version != vc || m.SHA256 != hash || m.URL != publicDownload {
			t.Fatalf("unexpected current generation: %#v (%v)", m, err)
		}
		out := httptest.NewRecorder()
		c.serveAPK(out, httptest.NewRequest(http.MethodGet, c.publicURL+apkPrefix+filename, nil))
		if out.Code != 200 || fmt.Sprintf("%x", sha256.Sum256(out.Body.Bytes())) != hash {
			t.Fatalf("APK did not match the generation: %d", out.Code)
		}
	}

	stable, stableHash := stage(88)
	activate(stable)
	next, nextHash := stage(89)
	verify(88, stableHash) // staging alone cannot change what either route reads
	activate(next)
	verify(89, nextHash)
	activate(stable)
	verify(88, stableHash)
	activate(filepath.Join(dir, stable)) // absolute targets, even internal, are not admissible
	if _, err := c.apkMetadata(); err == nil {
		t.Fatal("absolute generation path was accepted")
	}
}

func TestOTAExplicitDownloadURLIsConstrained(t *testing.T) {
	filename := "fixed-channel.apk"
	valid := "https://channel.example.test:8091" + apkPrefix + filename
	if !validOTADownloadURL(valid, filename) {
		t.Fatal("expected public HTTPS route to be admissible")
	}
	for _, value := range []string{
		"http://channel.example.test" + apkPrefix + filename,
		"https://user@channel.example.test" + apkPrefix + filename,
		"https://channel.example.test/other/" + filename,
		valid + "?bounce=1", valid + "#f", valid + "?",
		"https://channel.example.test" + apkPrefix + "%66ixed-channel.apk",
	} {
		if validOTADownloadURL(value, filename) {
			t.Errorf("unexpectedly admitted %q", value)
		}
	}
}
