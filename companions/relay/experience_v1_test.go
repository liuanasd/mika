package main

import (
	"context"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"
)

// Isolated SQLite/HTTP policy test; never real account or device evidence.
func TestExperienceDefaultOffAndGenerationFence(t *testing.T) {
	if runtime.GOOS != "linux" {
		t.Skip("operator witness only runs on Linux")
	}
	ctx := context.Background()
	dir := t.TempDir()
	store, e := openControlStore(ctx, filepath.Join(dir, "control.db"), strings.Repeat("k", 64))
	if e != nil {
		t.Fatal(e)
	}
	defer store.db.Close()
	old := knowledgeHeadPath
	t.Cleanup(func() { knowledgeHeadPath = old })
	headDir := filepath.Join(dir, "test-witness")
	if e = os.Mkdir(headDir, 0700); e != nil {
		t.Fatal(e)
	}
	knowledgeHeadPath = filepath.Join(headDir, "knowledge.head")
	var g int64
	var m string
	if e = store.db.QueryRow("SELECT generation,marker FROM control_knowledge_head").Scan(&g, &m); e != nil {
		t.Fatal(e)
	}
	if e = os.WriteFile(knowledgeHeadPath, []byte(knowledgeHeadLine(g, m)), 0600); e != nil {
		t.Fatal(e)
	}
	const tenant, device, user, fingerprint = "tenant_test", "device_test", "user_test", "fixture-fingerprint"
	token := strings.Repeat("t", 43)
	if _, e = store.db.Exec("INSERT INTO control_users(id,tenant_id) VALUES(?,?)", user, tenant); e != nil {
		t.Fatal(e)
	}
	if _, e = store.db.Exec("INSERT INTO control_devices(id,user_id,tenant_id,token_hash,fingerprint_hash) VALUES(?,?,?,?,?)",
		device, user, tenant, digest(token), digest(fingerprint)); e != nil {
		t.Fatal(e)
	}
	c := &controlPlane{store: store, now: time.Now}
	id := controlIdentity{id: device, tenant: tenant, version: 83, general: true}
	mode := httptest.NewRequest(http.MethodPost, "/api/v1/agent/step", nil)
	mode.Header.Set(experienceModeHeader, "v1-on")
	var oldTask planV2Trace
	start := func(trace *planV2Trace) {
		t.Helper()
		tx, e := store.db.BeginTx(ctx, nil)
		if e != nil {
			t.Fatal(e)
		}
		defer tx.Rollback()
		trace.TenantID, trace.DeviceID, trace.Revision = tenant, device, 1
		c.startExperience(ctx, tx, mode, trace)
	}
	set := func(value string, status int) {
		t.Helper()
		r := httptest.NewRequest(http.MethodPost, "/api/v1/telemetry/feedback", strings.NewReader(value))
		r.Header.Set(experiencePolicyHeader, "v1")
		r.Header.Set("Authorization", "Bearer "+token)
		r.Header.Set("X-Mika-Device-Fingerprint", fingerprint)
		r.Header.Set("Content-Type", "application/json")
		w := httptest.NewRecorder()
		c.setDeviceExperience(w, r, id)
		if w.Code != status {
			t.Fatalf("got policy status %d want %d", w.Code, status)
		}
	}
	start(&oldTask)
	if !oldTask.ExperienceV1 || !oldTask.ExperienceOn || oldTask.ExperienceEpoch != 0 || oldTask.LearningAllowed || oldTask.ReuseAllowed {
		t.Fatal("default on must not create a signed learning grant")
	}
	set(`{"enabled":null}`, http.StatusBadRequest)
	set(`{"enabled":false,"other":true}`, http.StatusBadRequest)
	set(`{"enabled":true,"enabled":false}`, http.StatusBadRequest)
	set(`{"enabled":false}`, http.StatusOK)
	set(`{"enabled":false}`, http.StatusOK)
	var offTask planV2Trace
	start(&offTask)
	if offTask.ExperienceOn {
		t.Fatal("cloud opt-out must override a stale on frame")
	}
	set(`{"enabled":true}`, http.StatusOK)
	var newTask planV2Trace
	start(&newTask)
	if !newTask.ExperienceOn || newTask.ExperienceEpoch != 2 {
		t.Fatal("fresh tasks should use the next epoch")
	}
	tx, e := store.db.BeginTx(ctx, nil)
	if e != nil {
		t.Fatal(e)
	}
	if c.trainerConsent(ctx, tx, &oldTask, "distill") || !c.trainerConsent(ctx, tx, &newTask, "distill") {
		tx.Rollback()
		t.Fatal("opt-out/opt-in must not revive prior training eligibility")
	}
	mode.Header.Set(experienceModeHeader, "v1-off")
	c.refreshExperience(ctx, tx, mode, &newTask)
	mode.Header.Set(experienceModeHeader, "v1-on")
	c.refreshExperience(ctx, tx, mode, &newTask)
	if newTask.ExperienceOn {
		tx.Rollback()
		t.Fatal("a later on frame must not revive an in-flight opt-out")
	}
	tx.Rollback()
	for _, kind := range []string{"metrics", "trajectories"} {
		if _, e = c.trainerRead(ctx, kind, url.Values{}); e != nil {
			t.Fatalf("Trainer %s read SQL: %v", kind, e)
		}
	}
}
