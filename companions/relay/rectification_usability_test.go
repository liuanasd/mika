package main

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/base64"
	"image"
	"image/jpeg"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func makeTinyTestJPEG(t *testing.T) string {
	t.Helper()
	var buf bytes.Buffer
	if err := jpeg.Encode(&buf, image.NewGray(image.Rect(0, 0, 16, 16)), nil); err != nil {
		t.Fatal(err)
	}
	return base64.StdEncoding.EncodeToString(buf.Bytes())
}

func TestValidateObservationAllowsOrdinaryAnchorsOnL1AndL2WhileProtectingS1S2(t *testing.T) {
	// L1 native frame: controls with account/address/contact/privacy resource IDs
	// must stay visible to live planning while persistence redaction still strips them.
	l1 := planV2Input{
		Package: "com.example.jobs",
		Controls: []planV2Node{
			{Ref: "e1", Role: "TextView", Text: "工作地址：合肥高新区", Resource: "com.example.jobs:id/job_address", Clickable: true},
			{Ref: "e2", Role: "Button", Text: "立即沟通", Resource: "com.example.jobs:id/contact_hr", Clickable: true},
			{Ref: "e3", Role: "TextView", Text: "账号与隐私", Resource: "com.example.jobs:id/account_privacy", Clickable: true},
		},
	}
	if code := l1.validateObservation(); code != "" {
		t.Fatalf("expected ordinary L1 screen to pass, got %q", code)
	}
	if len(l1.Controls) != 3 {
		t.Fatalf("expected all 3 ordinary controls retained in live L1 frame, got %d", len(l1.Controls))
	}
	// Persistence helper must still redact privateObservationAnchor resource IDs.
	for _, n := range l1.Controls {
		if got := planV2Resource(l1.Package, n.Resource); got != "" {
			t.Fatalf("expected persistence anchor to redact %q, got %q", n.Resource, got)
		}
	}

	// L2 visual frame: ordinary app text ("工作地址", "联系", "账号与隐私") must NOT trigger PROTECTED_SCREEN.
	img := makeTinyTestJPEG(t)
	l2 := planV2Input{
		Package:      "com.example.jobs",
		Capabilities: []string{"tap", "long_press", "swipe"},
		Controls: []planV2Node{
			{Ref: "e1", Role: "OcrText", Text: "工作地址：合肥高新区", Bounds: []int{10, 10, 400, 100}, Clickable: true, Scrollable: true},
			{Ref: "e2", Role: "OcrText", Text: "账号与隐私政策", Bounds: []int{10, 120, 400, 200}, Clickable: true, Scrollable: true},
		},
	}
	l2.Level = "L2"
	l2.Image = transientJPEG(img)
	if code := l2.validateObservation(); code != "" {
		t.Fatalf("expected ordinary L2 screen to pass, got %q", code)
	}

	// Real S1/S2 screen must still be rejected as PROTECTED_SCREEN on L2.
	sensitive := planV2Input{
		Package:      "com.example.jobs",
		Capabilities: []string{"tap", "long_press", "swipe"},
		Controls: []planV2Node{
			{Ref: "e1", Role: "OcrText", Text: "请输入短信验证码", Bounds: []int{10, 10, 400, 100}, Clickable: true, Scrollable: true},
		},
	}
	sensitive.Level = "L2"
	sensitive.Image = transientJPEG(img)
	if code := sensitive.validateObservation(); code != "PROTECTED_SCREEN" {
		t.Fatalf("expected PROTECTED_SCREEN for real S1 OTP screen, got %q", code)
	}
}

func TestEightHourEnduranceReplansBudgetAndRolloverReset(t *testing.T) {
	if planV2MaxReplans < 60 {
		t.Fatalf("planV2MaxReplans too low for 8h endurance: %d", planV2MaxReplans)
	}
	if planV2InferenceBudget < 45*time.Second {
		t.Fatalf("planV2InferenceBudget too tight: %v", planV2InferenceBudget)
	}
	ctx := context.Background()
	store, err := openControlStore(ctx, filepath.Join(t.TempDir(), "control.db"), "test-key")
	if err != nil {
		t.Fatal(err)
	}
	defer store.db.Close()

	now := time.Unix(1_760_000_000, 0)
	cp := &controlPlane{store: store, redeemKey: []byte("0123456789abcdef0123456789abcdef")}
	_, err = store.db.ExecContext(ctx, `
		INSERT INTO control_users(id) VALUES('user-1');
		INSERT INTO control_devices(id, user_id, fingerprint_hash, token_hash) VALUES('dev-1', 'user-1', 'fp-1', 'hash-1');
		INSERT INTO control_workflows(id, version, active, contract) VALUES('plan_v2', 1, 1, X'00');
		INSERT INTO control_tasks(id, device_id, request_id, request_hash, workflow_id, workflow_version, input, status, created_at, quota_day, tenant_id)
		VALUES('task_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', 'dev-1', 'req-1', 'h-1', 'plan_v2', 1, '{}', 'RUNNING', ?, '2026-12-14', 'default');
	`, now.Unix())
	if err != nil {
		t.Fatal(err)
	}
	tx, err := store.db.BeginTx(ctx, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()

	run := &planV2Run{
		Step:    planV2SessionSteps,
		Created: now.Unix(),
		Trace: planV2Trace{
			TaskID:    "task_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
			DeviceID:  "dev-1",
			TenantID:  "default",
			State:     stateRunning,
			Durable:   true,
			StepLimit: planV2SessionSteps,
			Revision:  1,
		},
		Session: &planV2Session{
			ID:        "cp_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
			ExpiresAt: now.Unix() + 60,
			Replans:   19,
		},
	}
	in := &planV2Input{TaskID: run.Trace.TaskID, Step: planV2SessionSteps + 1}
	if err := cp.rolloverExhaustedSession(ctx, tx, run, in, now); err != nil {
		t.Fatalf("rollover failed: %v", err)
	}
	if run.Session.Replans != 0 {
		t.Fatalf("expected Replans reset to 0 on rollover, got %d", run.Session.Replans)
	}
	if run.Trace.SessionEpoch != 2 {
		t.Fatalf("expected SessionEpoch=2, got %d", run.Trace.SessionEpoch)
	}
}

func TestSubgoalReceiptV1DeduplicationAndVerdict(t *testing.T) {
	var tr planV2Trace
	if _, ok := tr.subgoalVerdict(); ok {
		t.Fatal("empty trace should not report subgoals")
	}
	r1 := &subgoalReceiptV1{SubgoalID: "deliver_cpp", EntityKey: "job_101", Status: subgoalReceiptVerified, RequiredCount: 2}
	if !r1.valid() || !tr.recordSubgoalReceipt(r1) {
		t.Fatal("expected first receipt accepted")
	}
	// Duplicate entity key must not increment verified count.
	if tr.recordSubgoalReceipt(r1) {
		t.Fatal("duplicate entity key must not be double-counted")
	}
	if v, ok := tr.subgoalVerdict(); !ok || v != stateFalse {
		t.Fatalf("expected FALSE_DONE at 1/2, got %q ok=%v", v, ok)
	}
	r2 := &subgoalReceiptV1{SubgoalID: "deliver_cpp", EntityKey: "job_102", Status: subgoalReceiptVerified, RequiredCount: 2}
	if !tr.recordSubgoalReceipt(r2) {
		t.Fatal("expected second distinct entity accepted")
	}
	if v, ok := tr.subgoalVerdict(); !ok || v != stateVerified {
		t.Fatalf("expected VERIFIED_DONE at 2/2, got %q ok=%v", v, ok)
	}
	bad := &subgoalReceiptV1{SubgoalID: "bad id", EntityKey: "x", Status: subgoalReceiptVerified}
	if bad.valid() {
		t.Fatal("expected invalid subgoal_id rejected")
	}
}

func TestOpenControlStoreStartupFKMetadataCheck(t *testing.T) {
	ctx := context.Background()
	dbPath := filepath.Join(t.TempDir(), "dangling.db")
	store, err := openControlStore(ctx, dbPath, "test-key")
	if err != nil {
		t.Fatalf("fresh open failed: %v", err)
	}
	if err := store.db.Close(); err != nil {
		t.Fatal(err)
	}

	// Inject a dangling foreign key pointing to a non-existent parent table.
	rawDB, err := sql.Open("sqlite", "file:"+filepath.ToSlash(dbPath)+"?_pragma=foreign_keys(OFF)")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := rawDB.ExecContext(ctx, `CREATE TABLE orphan_fk_probe (id TEXT PRIMARY KEY, parent_id TEXT REFERENCES nonexistent_parent_table(id))`); err != nil {
		rawDB.Close()
		t.Fatal(err)
	}
	rawDB.Close()

	_, err = openControlStore(ctx, dbPath, "test-key")
	if err == nil || !strings.Contains(err.Error(), "nonexistent_parent_table") {
		t.Fatalf("expected startup metadata check to catch missing parent, got: %v", err)
	}
}

func TestReadBoundedHTMLBodyHandlesLargeDuckDuckGoPage(t *testing.T) {
	large := testDuckBody + strings.Repeat("<div>padding</div>", 15000)
	if len(large) <= 64*1024 {
		t.Fatalf("test fixture too small: %d", len(large))
	}
	raw, err := readBoundedHTMLBody(strings.NewReader(large))
	if err != nil {
		t.Fatalf("unexpected error reading large HTML: %v", err)
	}
	if len(raw) > maxWebDecodeBytes {
		t.Fatalf("exceeded decode cap: %d", len(raw))
	}
	hits, err := duckResults(raw)
	if err != nil || len(hits) == 0 {
		t.Fatalf("expected DuckDuckGo results extracted from large HTML, got hits=%d err=%v", len(hits), err)
	}
}
