//go:build linux

package main

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// Shared with the Android validator exercise. Produced with the public RFC
// 8032 section 7.1 test vector; nothing here is an APK or production pin.
func bannerFixture(t *testing.T) (path, sample string) {
	t.Helper()
	home, err := os.UserHomeDir()
	if err != nil {
		t.Fatal(err)
	}
	dir, err := os.MkdirTemp(home, ".mika-banner-")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(dir) })
	const sampleJSON = `{"manifest_b64":"eyJ2ZXJzaW9uIjoyLCJyZXNvdXJjZSI6InN0YXR1cy1iYW5uZXIiLCJwYWNrYWdlX25hbWUiOiJjb20` +
		`ud2FuZ3phbjEwMS5taWthLmRldiIsImNoYW5uZWwiOiJkZXYiLCJtaW5fdmVyc2lvbl9jb2RlIjo4OSwibWF4X3ZlcnNpb25` +
		`fY29kZSI6OTQsImtleV9pZCI6IjA2ZTNmZDhmZGEyOWJiNjBhYjU5NTU3ZGU2MWVkYjBhZWNkYjIzMTEzNGJlMzBlNzViNDU` +
		`1ZjhlMWI3OTJmYTkiLCJyZWxlYXNlX2lkIjoiZml4dHVyZS1vbmx5LTEiLCJzZXF1ZW5jZSI6NDEsImlzc3VlZF9hdCI6MTc` +
		`5NzIwMDAwMCwiZXhwaXJlc19hdCI6MTc5NzIwMzYwMCwicGF5bG9hZF9zaXplIjozMywicGF5bG9hZF9zaGEyNTYiOiI3NzI` +
		`zYzgwN2FmNzUyMmYyY2Y5ZThhMGUyZDk1ZTZmMTg0NTkzZGViMDI1OGQ4NDkxZTE5NWU2MmU5ODJjZmY0In0=","signatur` +
		`e_b64":"6Ou5MxJtklLgQUB73Qdzzu5H7PrONuj2a4Sn3S19AL93LFV8F2HInI3iM31OWAse8Zntthmuv/Kkx29eJV6nDQ==` +
		`","payload_b64":"eyJiYW5uZXJUZXh0IjoiVEVTVCBPTkxZIOivtOaYjiJ9"}`
	if fmt.Sprintf("%x", sha256.Sum256([]byte(sampleJSON))) != "fb6c767810f61200a683b7bc6a168c80858a167ac2a105181d0f33c7a49fbb25" {
		t.Fatal("bad shared public test vector")
	}
	return filepath.Join(dir, statusBannerName), sampleJSON
}

func publishBanner(t *testing.T, path, body string) {
	t.Helper()
	if err := os.WriteFile(path+".next", []byte(body), 0400); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(path+".next", path); err != nil {
		t.Fatal(err)
	}
}

func bannerServer(t *testing.T, path, ota string) (*gateway, func(method, endpoint string, status int) string) {
	t.Helper()
	g := newGateway("https://relay.example.test", "test", nil)
	g.legacyBase = "https://old.example.test"
	g.bannerFile = statusBannerConfig(path, ota)
	if ota != "" {
		g.control = newControlPlane(nil, "test", g.base, ota, nil)
	}
	s := httptest.NewServer(g)
	t.Cleanup(s.Close)
	client := s.Client()
	client.Timeout = 3 * time.Second
	client.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	return g, func(method, endpoint string, status int) string {
		t.Helper()
		req, err := http.NewRequest(method, s.URL+endpoint, nil)
		if err != nil {
			t.Fatal(err)
		}
		req.Host = "relay.example.test"
		resp, err := client.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		body, err := io.ReadAll(io.LimitReader(resp.Body, statusBannerMax+1))
		if err != nil || resp.StatusCode != status || len(body) > statusBannerMax || resp.Header.Get("Set-Cookie") != "" || resp.Header.Get("Location") != "" {
			t.Fatalf("%s %s: status=%d want=%d n=%d error=%v", method, endpoint, resp.StatusCode, status, len(body), err)
		}
		if status == 405 && resp.Header.Get("Allow") != "GET" {
			t.Fatal("method not closed")
		}
		if status == 200 && endpoint == statusBannerPath && (resp.Header.Get("Content-Type") != "application/json" || resp.ContentLength != int64(len(body)) || resp.Header.Get("Cache-Control") != "no-store") {
			t.Fatal("unbounded or cached response")
		}
		if status >= 400 && (strings.Contains(string(body), "manifest_b64") || path != "" && strings.Contains(string(body), path)) {
			t.Fatal("error body leaked data")
		}
		return string(body)
	}
}

func TestStatusBannerDisabledAndExactGET(t *testing.T) {
	path, sample := bannerFixture(t)
	_, disabled := bannerServer(t, "", "")
	g, get := bannerServer(t, path, "")
	get("GET", statusBannerPath, 404)
	publishBanner(t, path, sample)
	disabled("GET", statusBannerPath, 404)
	if get("GET", statusBannerPath, 200) != sample {
		t.Fatal("response did not preserve signed bytes")
	}
	for _, method := range []string{"POST", "HEAD", "PUT", "DELETE", "OPTIONS", "PATCH"} {
		get(method, statusBannerPath, 405)
	}
	for _, endpoint := range []string{"/api/v1/resources", "/api/v1/resources/other", statusBannerPath + "/", statusBannerPath + "/../private", statusBannerPath + "?", statusBannerPath + "?file=other", "/api/v1/res%6furces/status-banner/v2", "/api/v1/resources/status-banner/%762", "/api/v1/resources/status-banner%2Fv2"} {
		get("GET", endpoint, 404)
	}
	legacy := httptest.NewRecorder()
	g.ServeHTTP(legacy, httptest.NewRequest("GET", g.legacyBase+statusBannerPath, nil))
	if legacy.Code != 404 {
		t.Fatal("served on legacy origin")
	}
	for _, r := range []*http.Request{httptest.NewRequest("GET", g.base+statusBannerPath, strings.NewReader("body")), httptest.NewRequest("GET", g.base+statusBannerPath, nil)} {
		if r.ContentLength == 0 {
			r.Header.Set("Range", "bytes=1-3")
		}
		w := httptest.NewRecorder()
		g.ServeHTTP(w, r)
		if w.Code != 400 {
			t.Fatal("body or range accepted")
		}
	}
	g.bannerRead.Lock()
	get("GET", statusBannerPath, 503)
	g.bannerRead.Unlock()
	if len(g.limits) != 0 {
		t.Fatal("resource requests touched client state")
	}
	get("GET", "/api/v1/resources-other", 503) // unrelated phone proxy remains reachable
}

func TestStatusBannerStrictBoundedEnvelope(t *testing.T) {
	path, _ := bannerFixture(t)
	_, get := bannerServer(t, path, "")
	b64 := func(n int) string { return base64.StdEncoding.EncodeToString(make([]byte, n)) }
	wire := func(m, s, p string) string {
		return fmt.Sprintf(`{"signature_b64":"%s","payload_b64":"%s","manifest_b64":"%s"}`, s, p, m)
	}
	a, b, c := b64(1), b64(64), b64(1)
	ok := wire(a, b, c)
	atCap := wire(b64(16<<10), b, b64(48<<10))
	atCap += strings.Repeat(" ", statusBannerMax-len(atCap))
	// Transport boundary fixture only: the APK must reject this as unsigned.
	publishBanner(t, path, atCap)
	if get("GET", statusBannerPath, 200) != atCap {
		t.Fatal("exact cap changed")
	}
	for _, bad := range []string{
		"", "{}", "[]", "\xef\xbb\xbf" + ok, ok + "{}", ok + "\u00a0", ok[:len(ok)-1], atCap + " ",
		wire("", b, c), wire(a, b, ""), wire(b64((16<<10)+1), b, c), wire(a, b64(63), c), wire(a, b64(65), c), wire(a, b, b64((48<<10)+1)),
		wire("AB==", b, c), wire("AA", b, c), wire("AA===", b, c), wire("_w==", b, c), wire(`A\nA==`, b, c), wire(`\u0041A==`, b, c),
		strings.Replace(ok, "manifest_b64", `\u006danifest_b64`, 1), strings.Replace(ok, "payload_b64", "PAYLOAD_B64", 1),
		strings.Replace(ok, `"AA=="`, "null", 1), strings.Replace(ok, `"AA=="`, "{}", 1),
		`{"manifest_b64":"AA==",` + ok[1:], `{"other":"AA==",` + ok[1:], `{"signature_b64":"` + b + `","manifest_b64":"AA=="}`,
	} {
		publishBanner(t, path, bad)
		get("GET", statusBannerPath, 404)
	}
}

func TestStatusBannerRejectsAliasesAndWritableFiles(t *testing.T) {
	path, sample := bannerFixture(t)
	dir := filepath.Dir(path)
	for _, bad := range []string{statusBannerName, dir + "/./" + statusBannerName, dir + "/latest.json", dir + "/fixture.apk"} {
		if statusBannerConfig(bad, "") != "" {
			t.Fatal("unsafe opt-in")
		}
	}
	_, get := bannerServer(t, path, "")
	publishBanner(t, path, sample)
	if err := os.Chmod(path, 0600); err != nil {
		t.Fatal(err)
	}
	get("GET", statusBannerPath, 404)
	publishBanner(t, path, sample)
	if err := os.Link(path, path+".alias"); err != nil {
		t.Fatal(err)
	}
	get("GET", statusBannerPath, 404)
	if err := os.Rename(path, path+".public"); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(path+".public", path); err != nil {
		t.Fatal(err)
	}
	get("GET", statusBannerPath, 404)
	publishBanner(t, path, sample)
	if err := os.Symlink(dir, dir+"/alias"); err != nil {
		t.Fatal(err)
	}
	_, alias := bannerServer(t, filepath.Join(dir, "alias", statusBannerName), "")
	alias("GET", statusBannerPath, 404)
	if err := os.Chmod(dir, 0770); err != nil {
		t.Fatal(err)
	}
	get("GET", statusBannerPath, 404)
}

func TestStatusBannerIndependentFromBothOTAChannels(t *testing.T) {
	path, sample := bannerFixture(t)
	ota := t.TempDir()
	const apk = "test.apk"
	if err := os.WriteFile(filepath.Join(ota, apk), []byte("apk"), 0600); err != nil {
		t.Fatal(err)
	}
	raw, err := json.Marshal(apkMetadata{Version: 88, VersionName: "test", MinVersion: 80, Filename: apk, Size: 3, SHA256: fmt.Sprintf("%x", sha256.Sum256([]byte("apk")))})
	if err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(filepath.Join(ota, "latest.json"), raw, 0600); err != nil {
		t.Fatal(err)
	}
	g, get := bannerServer(t, path, ota)
	first := get("GET", "/api/v1/app/latest", 200)
	get("GET", statusBannerPath, 404)
	publishBanner(t, path, sample)
	if get("GET", statusBannerPath, 200) != sample {
		t.Fatal("public sample changed")
	}
	if len(g.control.limits) != 0 || len(g.limits) != 0 {
		t.Fatal("callers tracked")
	}
	publishBanner(t, path, "not an envelope")
	get("GET", statusBannerPath, 404)
	if get("GET", "/api/v1/app/latest", 200) != first || get("GET", otaMirrorPath, 200) != first || get("GET", apkPrefix+apk, 200) != "apk" {
		t.Fatal("APK channel changed")
	}
	if statusBannerConfig(path, filepath.Dir(path)) != "" || statusBannerConfig(filepath.Join(ota, "releases", statusBannerName), ota) != "" {
		t.Fatal("APK tree accepted")
	}
	alias := filepath.Join(ota, "alias")
	if err := os.Symlink(filepath.Dir(path), alias); err != nil {
		t.Fatal(err)
	}
	if statusBannerConfig(path, alias) != "" {
		t.Fatal("APK symlink accepted")
	}
}

func TestStatusBannerAtomicPublication(t *testing.T) {
	path, sample := bannerFixture(t)
	publishBanner(t, path, sample)
	g, get := bannerServer(t, path, "")
	// Two wholly different envelopes. The second is only a framing fixture.
	other := fmt.Sprintf(`{"manifest_b64":"YQ==","signature_b64":"%s","payload_b64":"Yg=="}`,
		base64.StdEncoding.EncodeToString(make([]byte, 64)))
	done := make(chan error, 1)
	go func() {
		for n := 0; n < 64; n++ {
			body := sample
			if n%2 == 1 {
				body = other
			}
			if err := os.WriteFile(path+".next", []byte(body), 0400); err != nil {
				done <- err
				return
			}
			if err := os.Rename(path+".next", path); err != nil {
				done <- err
				return
			}
		}
		done <- nil
	}()
	for n := 0; n < 64; n++ {
		w := httptest.NewRecorder()
		g.ServeHTTP(w, httptest.NewRequest("GET", g.base+statusBannerPath, nil))
		// A rename between lstat and open may safely refuse this one request.
		if w.Code != 404 && (w.Code != 200 || w.Body.String() != sample && w.Body.String() != other) {
			t.Error("served a mixed generation")
			break
		}
	}
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	if get("GET", statusBannerPath, 200) != other {
		t.Fatal("new immutable generation not visible")
	}
}
