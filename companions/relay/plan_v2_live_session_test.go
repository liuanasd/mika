package main

import (
	"context"
	"fmt"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// Exercise the real single-connection store, encrypted checkpoint, reserve/issue,
// STATUS and receipt paths. No model, device or real-time endurance claim.
type sessionHarness struct {
	t   *testing.T
	c   *controlPlane
	id  controlIdentity
	now time.Time
	in  planV2Input
	seq int
}

func newSessionHarness(t *testing.T, limit string) *sessionHarness {
	t.Helper()
	t.Setenv("MIKA_PLAN_V2_MAX_STEPS", limit)
	db, err := openControlStore(context.Background(), filepath.Join(t.TempDir(), "relay.db"), "test-rollover-private-key")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.db.Close() })
	h := &sessionHarness{t: t, now: time.Now().UTC().Truncate(time.Second),
		id: controlIdentity{id: "test-device", tenant: "default", version: 89, general: true},
		c:  newControlPlane(db, "test-rollover-private-key", "https://relay.invalid", "", nil)}
	h.c.now = func() time.Time { return h.now }
	if _, err = db.db.Exec("INSERT INTO control_users(id,tier,daily_quota,tenant_id) VALUES('test-user','free',10,'default')"); err != nil {
		t.Fatal(err)
	}
	if _, err = db.db.Exec("INSERT INTO control_devices(id,user_id,fingerprint_hash,token_hash,revoked,tenant_id) VALUES(?,'test-user',?,?,0,'default')", h.id.id, digest(strings.Repeat("f", 64)), digest("test-token")); err != nil {
		t.Fatal(err)
	}
	h.in = planV2Input{TaskID: "task_" + strings.Repeat("b", 32), Step: 1, GoalRevision: 1,
		Goal: "Read public information, do not send", Package: "com.wangzan101.mika.dev", Version: "89",
		Capabilities: []string{"open_app", "wait", "fail"}, Apps: []planV2App{{Package: "org.example.demo", Label: "Demo", Version: "1", Signer: strings.Repeat("c", 64)}}}
	return h
}

func (h *sessionHarness) request(body string) *http.Request {
	r := httptest.NewRequest("POST", "https://relay.invalid/api/v1/tasks/state", strings.NewReader(body))
	r.Header.Set("Authorization", "Bearer test-token")
	r.Header.Set("X-Mika-Device-Fingerprint", strings.Repeat("f", 64))
	r.Header.Set("Content-Type", "application/json")
	return r
}
func (h *sessionHarness) status(action string, want int) string {
	h.t.Helper()
	w := httptest.NewRecorder()
	h.c.planV2State(w, h.request(fmt.Sprintf(`{"state":"STATUS","task_id":%q,"action_id":%q}`, h.in.TaskID, action)), h.id)
	if w.Code != want {
		h.t.Fatalf("STATUS want %d got %d: %s", want, w.Code, w.Body.String())
	}
	return w.Body.String()
}
func (h *sessionHarness) reserve() (planV2Run, error) {
	h.t.Helper()
	h.seq++
	h.in.FrameID = fmt.Sprintf("%032x", h.seq)
	h.in.working = nil
	if code := h.in.validate(); code != "" {
		h.t.Fatalf("step %d invalid: %s", h.in.Step, code)
	}
	return h.c.reservePlanV2(context.Background(), h.request(""), h.id, &h.in)
}
func (h *sessionHarness) issue(action string) planV2Run {
	h.t.Helper()
	run, err := h.reserve()
	if err != nil || run.Trace.State != stateRunning {
		h.t.Fatalf("reserve %d: %v %s %s", h.in.Step, err, run.Trace.State, run.Trace.FailureCode)
	}
	out := planV2Output{planV2Action: planV2Action{Type: action}}
	if action == "finish" || action == "tap" {
		out.Ref = "e1"
	}
	if action == "open_app" {
		out.Package = h.in.Apps[0].Package
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	if err = h.c.issuePlanV2(ctx, h.request(""), h.id, &h.in, &run, &out, nil); err != nil {
		h.t.Fatalf("issue %d: %v", h.in.Step, err)
	}
	h.in.GoalRevision = run.Trace.Revision
	h.in.CheckpointID = run.Session.ID
	h.in.RevisionNote = ""
	h.in.Receipt = &planV2Receipt{ActionID: run.Pending.ID, Result: "APPLIED"}
	h.in.Step++
	h.in.Package = h.in.Apps[0].Package
	h.in.Version = "1"
	h.in.Capabilities = []string{"wait", "observe", "fail"}
	h.in.Controls = []planV2Node{{Text: "Public information", Role: "TextView", Resource: "org.example.demo:id/title", Ref: "e1"}}
	h.now = h.now.Add(time.Second)
	return run
}

func TestDurableReservationCrossesSessionLimit(t *testing.T) {
	h := newSessionHarness(t, "2")
	start := h.issue("open_app")
	h.status(start.Pending.ID, 200)
	h.status(start.Pending.ID, 409)
	if !strings.Contains(h.status("", 200), "RECEIPT") {
		t.Fatal("preflight should be consumed")
	}
	h.in.RevisionNote = "Read the next page too"
	last := h.issue("wait")
	next := h.issue("observe")
	if last.Session.ID == next.Session.ID || next.Step != 3 || next.Trace.Revision != 2 || next.Session.Tree.Original != h.in.Goal || len(next.Session.Tree.Revisions) != 1 {
		t.Fatal("lost task identity or revision")
	}
	h.status(start.Pending.ID, 409)
	if !strings.Contains(h.status("", 200), "REPLAN") {
		t.Fatal("missing checkpoint")
	}
}

func (h *sessionHarness) scalar(query string) string {
	h.t.Helper()
	var result string
	if err := h.c.store.db.QueryRow(query).Scan(&result); err != nil {
		h.t.Fatal(err)
	}
	return result
}

func TestDurableReservationLifetimeAndStepWindows(t *testing.T) {
	for _, tc := range []struct {
		name     string
		count    int
		interval time.Duration
	}{
		{"default_2048_steps", 2050, time.Second}, {"active_8h_plus", 580, 50 * time.Second},
	} {
		t.Run(tc.name, func(t *testing.T) {
			h := newSessionHarness(t, "2048")
			start := h.now
			first := h.issue("open_app")
			h.status(first.Pending.ID, 200)
			h.in.RevisionNote = "Look at another public page; do not delete"
			var next planV2Run
			for i := 2; i <= tc.count; i++ {
				h.now = start.Add(time.Duration(i-1) * tc.interval)
				next = h.issue("observe")
			}
			if next.Trace.TaskID != first.Trace.TaskID || next.Trace.SessionEpoch != 2 || next.Trace.Revision != 2 || next.Session.Tree.Original != h.in.Goal || len(next.Session.Tree.Revisions) != 1 || next.Step != tc.count || next.Trace.ArchivedSteps+len(next.Trace.Steps) != tc.count-1 || next.Session.ExpiresAt <= first.Session.ExpiresAt {
				t.Fatal("session handoff failed to preserve identity, progress or lifetime")
			}
			if !strings.Contains(h.scalar("SELECT forbid_json FROM control_general_routes"), "forbid_send_message") || !strings.Contains(h.scalar("SELECT forbid_json FROM control_general_routes"), "forbid_delete") {
				t.Fatalf("lost denials: %s", h.scalar("SELECT forbid_json FROM control_general_routes"))
			}
			if h.scalar("SELECT count(*) FROM control_plan_v2_facts") == "0" || h.scalar("SELECT count(*) FROM control_plan_v2_stages") == "0" || h.scalar("SELECT count(*) FROM control_plan_v2_handoff") != "1" {
				t.Fatal("missing preserved evidence or handoff")
			}
			if strings.Contains(h.scalar("SELECT goal_tree_json FROM control_user_tasks")+h.scalar("SELECT goal_tree_json FROM control_plan_v2_handoff"), "public") {
				t.Fatal("plaintext copied into handoff")
			}
			h.status(first.Pending.ID, 409)
			h.in.Capabilities = append(h.in.Capabilities, "finish")
			end := h.issue("finish")
			h.in.Receipt.Result = "VERIFIED"
			terminal, err := h.reserve()
			if err != nil || terminal.Trace.State != stateVerified || terminal.Step != tc.count+1 || !terminal.Trace.Confirmed || end.Pending.Proof == "" || h.scalar("SELECT status FROM control_user_tasks") != stateVerified {
				t.Fatalf("terminal proof not retained: %v %s", err, terminal.Trace.State)
			}
			if h.scalar("SELECT count(*)=count(DISTINCT action_id) AND min(step_no)=1 AND max(step_no)=count(*) FROM control_plan_v2_ledger") != "1" {
				t.Fatal("ledger gap or duplicate action")
			}
			if !strings.Contains(h.status("", 200), stateVerified) {
				t.Fatal("lost verified STATUS")
			}
			w := httptest.NewRecorder()
			tx, err := h.c.store.db.Begin()
			if err != nil {
				t.Fatal(err)
			}
			defer tx.Rollback()
			if !h.c.writePlanV2Projection(context.Background(), tx, w, h.request(""), h.id, controlTask{ID: h.in.TaskID, Status: stateVerified}) || w.Code != 200 {
				t.Fatalf("bad verified projection: %s", w.Body.String())
			}
			t.Logf("logical step %d, epoch %d, elapsed %s, status %s", terminal.Step, terminal.Trace.SessionEpoch, h.now.Sub(start), terminal.Trace.State)
		})
	}
}

func TestDurableReservationDoesNotRearmCheckedOrStaleTicket(t *testing.T) {
	h := newSessionHarness(t, "1")
	start := h.issue("open_app")
	h.status(start.Pending.ID, 200)
	prev := h.in
	h.in.Step = 1
	h.in.Receipt = nil
	if _, err := h.reserve(); err == nil {
		t.Fatal("preflight lost; replan must not execute")
	}
	if h.scalar("SELECT count(*) FROM control_plan_v2_handoff") != "0" {
		t.Fatal("renewed without receipt")
	}
	h.in = prev
	next := h.issue("open_app")
	if next.Pending.ID == start.Pending.ID || next.Session.ID == start.Session.ID {
		t.Fatal("reused ticket")
	}
	h.status(start.Pending.ID, 409)
	if _, err := h.reserve(); err == nil {
		t.Fatal("accepted new action without its own preflight")
	}
	h.status(next.Pending.ID, 200)
	h.status(next.Pending.ID, 409)
	h.in.CheckpointID = start.Session.ID
	if _, err := h.reserve(); err == nil {
		t.Fatal("old checkpoint reused")
	}
	h.in.CheckpointID = next.Session.ID
	h.in.Receipt.Result = "CANCELLED"
	stop, err := h.reserve()
	if err != nil || stop.Trace.State != stateCancelled || h.scalar("SELECT count(*) FROM control_plan_v2_handoff") != "1" {
		t.Fatalf("STOP lost: %v %s", err, stop.Trace.State)
	}
}

func TestDurableReservationDoesNotRenewInactiveOrUncertainWork(t *testing.T) {
	for _, test := range []string{"expired", "unknown", "hold", "revoke", "replayed", "stale_owner", "storage"} {
		t.Run(test, func(t *testing.T) {
			h := newSessionHarness(t, "1")
			first := h.issue("open_app")
			h.status(first.Pending.ID, 200)
			db := h.c.store.db
			var e error
			switch test {
			case "expired":
				h.now = time.Unix(first.Session.ExpiresAt, 0)
			case "unknown", "hold":
				h.in.Receipt.Result = "UNKNOWN"
				h.in.Receipt.Reason = "PLAN_INTERRUPTED"
				if test == "hold" {
					h.in.Receipt.Result = "HELD"
					h.in.Receipt.Reason = "PROTECTED_SCREEN"
				}
			case "revoke":
				_, e = db.Exec("UPDATE control_devices SET revoked=1")
			case "replayed":
				h.seq = 0
			case "stale_owner":
				_, e = db.Exec(`INSERT INTO control_user_tasks(user_task_id,device_id,tenant_id,active_session_id,created_at,updated_at)
 SELECT id,device_id,tenant_id,'some-other-session',created_at,created_at FROM control_tasks`)
			case "storage":
				_, e = db.Exec(`CREATE TRIGGER fail_handoff BEFORE INSERT ON control_plan_v2_handoff BEGIN SELECT RAISE(ABORT,'fault'); END`)
			}
			if e != nil {
				t.Fatal(e)
			}
			run, err := h.reserve()
			if err == nil && run.Trace.State == stateRunning {
				t.Fatal("renewed unsafe session")
			}
			if h.scalar("SELECT count(*) FROM control_plan_v2_handoff") != "0" {
				t.Fatal("partial handoff committed")
			}
			if test == "hold" && (err != nil || run.Trace.State != stateHuman || !strings.Contains(h.status("", 200), "HELD")) {
				t.Fatalf("lost hold %v %s", err, run.Trace.State)
			}
			if test == "storage" {
				if err == nil || planV2PublicError(err).status != 503 || h.scalar("SELECT count(*) FROM control_plan_v2_ledger") != "0" || h.scalar("SELECT count(*) FROM control_user_tasks") != "0" || !strings.Contains(h.status("", 200), "RECEIPT") {
					t.Fatal("failed to roll back reservation and receipt")
				}
				if _, e = db.Exec("DROP TRIGGER fail_handoff"); e != nil {
					t.Fatal(e)
				}
				h.issue("wait")
				if h.scalar("SELECT count(*) FROM control_plan_v2_ledger") != "1" {
					t.Fatal("retry replayed receipt")
				}
			}
		})
	}
}

func TestDurableReservationRevisionCounterIsMonotonic(t *testing.T) {
	h := newSessionHarness(t, "2048")
	first := h.issue("open_app")
	h.status(first.Pending.ID, 200)
	for i := 2; i <= 34; i++ {
		h.in.RevisionNote = fmt.Sprintf("Read part %d", i)
		n := h.issue("observe")
		if n.Trace.Revision != i || len(n.Session.Tree.Revisions) != i-1 {
			t.Fatalf("lost revision %d", i)
		}
	}
	if h.scalar("SELECT user_goal_revision FROM control_user_tasks") != "34" || h.scalar("SELECT goal_revision_id FROM control_plan_v2_checkpoint") != "2" {
		t.Fatal("session-local revision leaked to user task")
	}
}

func TestDurableReservationUncertainWriteStaysUnknown(t *testing.T) {
	h := newSessionHarness(t, "2")
	start := h.issue("open_app")
	h.status(start.Pending.ID, 200)
	h.in.Controls[0].Clickable = true
	h.in.Capabilities = append(h.in.Capabilities, "tap")
	tap := h.issue("tap")
	h.status(tap.Pending.ID, 200)
	if !strings.Contains(h.status("", 200), "RECEIPT") {
		t.Fatal("replan must not replace checked write")
	}
	h.in.Receipt.Result = "UNKNOWN"
	h.in.Receipt.Reason = "PLAN_INTERRUPTED"
	run, err := h.reserve()
	if err != nil || run.Trace.State != planV2Unknown || run.Trace.Unresolved != 1 || h.scalar("SELECT count(*) FROM control_plan_v2_handoff") != "0" {
		t.Fatalf("unknown write was misclassified: %v %s", err, run.Trace.State)
	}
	h.status(tap.Pending.ID, 409)
	if !strings.Contains(h.status("", 200), "TERMINAL") {
		t.Fatal("unresolved write was re-armed")
	}
}

func TestDurableReservationOnlyExplicitHandoffCanLeaveHold(t *testing.T) {
	h := newSessionHarness(t, "1")
	start := h.issue("open_app")
	h.status(start.Pending.ID, 200)
	for i := 2; i <= 3; i++ {
		h.in.Receipt.Result = "HELD"
		h.in.Receipt.Reason = "PROTECTED_SCREEN"
		run, err := h.reserve()
		if err != nil || run.Trace.State != stateHuman {
			t.Fatalf("lost protected hold: %v %s", err, run.Trace.State)
		}
		h.in.Receipt = nil
		h.in.ResumeHeld = false
		if _, err := h.reserve(); err == nil {
			t.Fatal("silently resumed protected task")
		}
		h.in.ResumeHeld = true
		next := h.issue("observe")
		h.in.ResumeHeld = false
		if next.Step != i || next.Trace.SessionEpoch != i || !next.Trace.HadHold || h.scalar("SELECT status FROM control_user_tasks") != "ACTIVE" {
			t.Fatal("failed to resume same task after explicit hold resolution")
		}
	}
}

func TestDurableReservationRetiresOldProposalOnRevision(t *testing.T) {
	h := newSessionHarness(t, "1")
	first := h.issue("open_app")
	prev := h.in
	h.in.Step = 1
	h.in.Receipt = nil
	h.in.RevisionNote = "Only inspect the public page"
	revised := h.issue("open_app")
	if revised.Trace.Revision != 2 || revised.Pending.ID == first.Pending.ID || revised.Session.ID == first.Session.ID {
		t.Fatal("stale proposal survived steering")
	}
	h.status(first.Pending.ID, 409)
	h.status(revised.Pending.ID, 200)
	latest := h.in
	h.in = prev
	if _, err := h.reserve(); err == nil {
		t.Fatal("stale proposal accepted after steering")
	}
	h.in = latest
	next := h.issue("observe")
	if next.Trace.Revision != 2 || next.Trace.SessionEpoch != 2 || h.scalar("SELECT count(*) FROM control_plan_v2_ledger") != "1" {
		t.Fatal("wrong receipt crossed handoff")
	}
}
