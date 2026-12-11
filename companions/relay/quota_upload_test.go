package main

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
)

func TestClosedRegistrationInviteTopupAndRunUpload(t *testing.T) {
	const owner = "test-owner-secret-long-enough-for-a-fixture"
	const host = "relay.example.test"
	const fp = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"
	dir := t.TempDir()
	db, err := openControlStore(context.Background(), filepath.Join(dir, "control.db"), owner)
	if err != nil {
		t.Fatal(err)
	}
	defer db.db.Close()
	g := newGateway("https://"+host, owner, nil)
	g.control = newControlPlane(db, owner, g.base, dir, nil)
	call := func(method, path, bearer, proof string, body any, want int) map[string]any {
		t.Helper()
		var wire []byte
		if body != nil {
			wire, _ = json.Marshal(body)
		}
		r := httptest.NewRequest(method, "https://"+host+path, bytes.NewReader(wire))
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set("X-Mika-Version-Code", "80")
		if bearer != "" {
			r.Header.Set("Authorization", "Bearer "+bearer)
		}
		if proof != "" {
			r.Header.Set("X-Mika-Device-Fingerprint", proof)
		}
		rec := httptest.NewRecorder()
		g.ServeHTTP(rec, r)
		if rec.Code != want {
			t.Fatalf("%s %s: want %d, got %d: %s", method, path, want, rec.Code, rec.Body.String())
		}
		out := map[string]any{}
		_ = json.Unmarshal(rec.Body.Bytes(), &out)
		return out
	}
	post := http.MethodPost
	reg := map[string]any{"device_fingerprint": fp, "client_version_code": 80}
	closed := call(post, "/api/v1/auth/register", "", "", reg, 403)
	if closed["error"].(map[string]any)["code"] != "REGISTRATION_CLOSED" {
		t.Fatalf("registration was not closed: %v", closed)
	}
	var devices int
	if err := db.db.QueryRow("SELECT COUNT(*) FROM control_devices").Scan(&devices); err != nil || devices != 0 {
		t.Fatalf("closed registration wrote %d devices: %v", devices, err)
	}
	enrollment := call(post, "/api/v1/admin/invites", owner, "", map[string]int{"daily_quota": 10}, 201)["invite_code"]
	reg["invite_code"] = enrollment
	first := call(post, "/api/v1/auth/redeem", "", "", reg, 200)
	token := first["device_token"].(string)
	if first["daily_quota"] != float64(10) {
		t.Fatalf("enrollment quota: %v", first["daily_quota"])
	}
	call(http.MethodGet, "/api/v1/auth/device", token, fp, nil, 200)
	invite := call(post, "/api/v1/admin/invites", owner, "", map[string]int{"daily_quota": 5}, 201)["invite_code"]
	top := call(post, "/api/v1/auth/topup", token, fp, map[string]any{"invite_code": invite}, 200)
	if top["daily_quota"] != float64(15) {
		t.Fatalf("topup quota: %v", top["daily_quota"])
	}
	call(post, "/api/v1/auth/topup", token, fp, map[string]any{"invite_code": invite}, 409)
	call(http.MethodGet, "/api/v1/auth/device", token, fp, nil, 200)

	events := strings.Join([]string{
		`{"type":"observed","place":{"kind":"app","name":"com.hpbr.bosszhipin"},"text":"联系 13812345678 或 a.b@example.com"}`,
		`{"type":"observed","place":{"kind":"app","name":"com.hpbr.bosszhipin"}}`,
		`{"type":"task_ended","outcome":"failed"}`,
	}, "\n")
	upload := map[string]any{"run_id": "20261211-122034-ptmn5j", "run": map[string]any{"id": "20261211-122034-ptmn5j", "outcome": "failed", "steps": 49}, "events": events}
	call(post, "/api/v1/telemetry/runs", token, fp, upload, 200)
	call(post, "/api/v1/telemetry/runs", token, fp, upload, 200)
	var n int
	var pkg, stored string
	if err := db.db.QueryRow("SELECT COUNT(*) FROM control_run_uploads").Scan(&n); err != nil || n != 1 {
		t.Fatalf("upload rows %d: %v", n, err)
	}
	if err := db.db.QueryRow("SELECT package_name,events FROM control_run_uploads").Scan(&pkg, &stored); err != nil {
		t.Fatal(err)
	}
	if pkg != "com.hpbr.bosszhipin" {
		t.Fatalf("package %q", pkg)
	}
	if strings.Contains(stored, "13812345678") || strings.Contains(stored, "a.b@example.com") {
		t.Fatalf("personal data not scrubbed: %s", stored)
	}
	if _, err := g.control.distillUpload(context.Background()); err != nil {
		t.Fatal(err)
	}
	var status string
	_ = db.db.QueryRow("SELECT worker_status FROM control_run_uploads").Scan(&status)
	if status != "ineligible" {
		t.Fatalf("without workflow want ineligible, got %s", status)
	}
}
