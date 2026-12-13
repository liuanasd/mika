//go:build linux

package main

import (
	"context"
	"encoding/json"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// In-process HTTP + SQLite. This never connects to a public or private server.
func TestV36PrivateReviewQueue(t *testing.T) {
	f := newPortableFixture(t)
	home, err := os.UserHomeDir()
	if err != nil {
		t.Skip("need a private parent for Linux config checks")
	}
	dir, err := os.MkdirTemp(home, ".trainer-test-")
	if err != nil {
		t.Skip("need a writable private parent")
	}
	t.Cleanup(func() { os.Remove(dir) })
	key := []byte("mktr_" + strings.Repeat("1", 64))
	path := filepath.Join(dir, "trainer.token")
	if err = os.WriteFile(path, key, 0600); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.Remove(path) })
	if _, err = readPlanV2Gateway(path); err != nil {
		t.Skip("untrusted parent permissions")
	}
	f.c.trainerLane = make(chan struct{}, 1)
	f.c.trainerTokenFile = path
	g := &gateway{base: "https://relay.example", control: f.c}
	operator := string(key)
	draft := string(trainerScopedKey(key, "mkdr_"))
	review := string(trainerScopedKey(key, "mkrv_"))
	request := func(peer, token, path, body string, want int) string {
		t.Helper()
		method := "POST"
		if body == "" {
			method = "GET"
		}
		r := httptest.NewRequest(method, g.base+"/api/v1/trainer/"+path, strings.NewReader(body))
		r.RemoteAddr = "127.0.0.1:12222"
		if peer == "public" {
			r.RemoteAddr = "203.0.113.2:2333"
		}
		if peer == "proxy" {
			r.Header.Set("X-Forwarded-For", "203.0.113.2")
		}
		if token != "" {
			r.Header.Set("Authorization", "Bearer "+token)
		}
		r.Header.Set("Content-Type", "application/json")
		w := httptest.NewRecorder()
		g.ServeHTTP(w, r)
		if w.Code != want {
			t.Fatalf("%s: %d want %d, %s", path, w.Code, want, w.Body.String())
		}
		return w.Body.String()
	}
	const queue = "metrics?status=pending_review"
	const v1 = `{"asset_id":"qa_daily","version":1,"package_name":"org.example.reader","rom_family":"OriginOS","android_api":36,"app_version":"123","scope":"third_party","intent":"search","hint":"row_title","status":"pending_review"}`
	const decision = `{"asset_id":"qa_daily","version":1,"operation":"approve"}`
	for _, peer := range []string{"public", "proxy"} {
		request(peer, operator, queue, "", 404)
	}
	request("", "", "knowledge", v1, 401)
	request("", "mktr_"+strings.Repeat("2", 64), queue, "", 401)
	request("", draft, "knowledge", strings.Replace(v1, `,"status":"pending_review"`, "", 1), 403)
	request("", review, "knowledge", v1, 403)
	request("", operator, "knowledge", strings.Replace(v1, "pending_review", "active", 1), 400)
	request("", operator, "knowledge", strings.Replace(v1, "pending_review", "", 1), 400)
	request("", draft, "knowledge", strings.Replace(v1, `"version":1`, `"version":1,"version":1`, 1), 400)
	request("", draft, "knowledge", v1, 201)
	request("", draft, "knowledge", v1, 200)
	request("", draft, "evaluations", decision, 403)
	request("", review, "trajectories", "", 403)
	request("", operator, "evaluations", strings.Replace(decision, "approve", "stale", 1), 409)
	request("", review, "evaluations", strings.Replace(decision, `"approve"`, `"approve","delta":0`, 1), 400)
	v2 := strings.NewReplacer(`"version":1`, `"version":2`, "row_title", "verify_detail").Replace(v1)
	request("", operator, "knowledge", v2, 409)
	s := strings.NewReplacer("qa_daily", "qa_strategy", `"status"`, `"route":"adaptive","status"`).Replace(v1)
	request("", draft, "strategies", s, 201)
	request("", review, queue+"&limit=25", "", 400)
	request("", review, queue+"&asset_id=qa_daily", "", 400)
	page := request("", review, queue+"&limit=1", "", 200)
	var rows struct {
		Entries []trainerDraft `json:"pending_review"`
		Next    string         `json:"next_cursor"`
	}
	if json.Unmarshal([]byte(page), &rows) != nil || len(rows.Entries) != 1 || rows.Entries[0].ID != "qa_strategy" || rows.Next == "" {
		t.Fatal(page)
	}
	second := request("", review, queue+"&cursor="+rows.Next, "", 200)
	if !strings.Contains(second, `"asset_id":"qa_daily"`) || strings.Contains(second, "qa_strategy") {
		t.Fatal(second)
	}
	for _, p := range []string{"private_reuse", "distill"} {
		f.grant("local", p, "123")
	}
	if _, _, hint := f.recall("OriginOS", 36, "123", false); hint != "" {
		t.Fatal("draft entered runtime recall")
	}
	reject := strings.NewReplacer("qa_daily", "qa_strategy", "approve", "reject").Replace(decision)
	if got := request("", review, "evaluations", reject, 200); !strings.Contains(got, `"status":"rejected"`) {
		t.Fatal(got)
	}
	request("", operator, "evaluations", strings.Replace(reject, "reject", "approve", 1), 409)
	if got := request("", review, "evaluations", decision, 200); !strings.Contains(got, `"status":"canary"`) {
		t.Fatal(got)
	}
	request("", operator, "evaluations", decision, 409)
	if got := request("", operator, queue, "", 200); !strings.Contains(got, `"pending_review":[]`) {
		t.Fatal(got)
	}
	request("", draft, "knowledge", v2, 201)
	if _, run, hint := f.recall("OriginOS", 36, "123", false); hint == "" || len(run.Trace.TrainerHits) != 1 || run.Trace.TrainerHits[0].Version != 1 || run.Trace.TrainerHits[0].Status != "canary" {
		t.Fatal("draft displaced live canary")
	}
	request("", operator, "evaluations", strings.Replace(decision, `"version":1`, `"version":2`, 1), 200)
	var count int
	if err = f.c.store.db.QueryRowContext(context.Background(), `SELECT count(*) FROM control_trainer_events WHERE prior_status='pending_review' AND new_status='canary' AND operation='approve'`).Scan(&count); err != nil || count != 2 {
		t.Fatalf("event missing: %v, %d", err, count)
	}
	if _, run, _ := f.recall("OriginOS", 36, "123", false); len(run.Trace.TrainerHits) != 1 || run.Trace.TrainerHits[0].Version != 2 || run.Trace.TrainerHits[0].Status != "canary" {
		t.Fatal("approved version not in trial")
	}
	if err = os.Remove(path); err != nil {
		t.Fatal(err)
	}
	request("", draft, "knowledge", v1, 401)
	request("", review, queue, "", 401)
}
