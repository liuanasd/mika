//go:build linux

package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestV36CompetingReviewTransactions(t *testing.T) {
	f := newPortableFixture(t)
	ctx := context.Background()
	f.card("qa_race", "knowledge", "third_party", "OriginOS", 36, "123", 1, "pending_review")
	start := make(chan struct{})
	type result struct {
		op   string
		code int
	}
	done := make(chan result, 2)
	// Bypass the HTTP limiter and contend for the actual SQLite store.
	for _, op := range []string{"approve", "reject"} {
		go func() {
			body, _ := json.Marshal(trainerEval{ID: "qa_race", Version: 1, Operation: op})
			<-start
			_, code := f.c.trainerMutation(ctx, "evaluations", body)
			done <- result{op, code}
		}()
	}
	close(start)
	first, second := <-done, <-done
	if first.code != 200 {
		first, second = second, first
	}
	if first.code != 200 || second.code != 409 {
		t.Fatalf("expected one commit and one conflict: %+v %+v", first, second)
	}
	var status, op string
	var count int
	err := f.c.store.db.QueryRow(`SELECT a.status,e.operation,count(*) FROM control_trainer_assets a
 JOIN control_trainer_events e USING(asset_id,version) WHERE a.asset_id='qa_race'`).Scan(&status, &op, &count)
	want := map[string]string{"approve": "canary", "reject": "rejected"}[first.op]
	if err != nil || count != 1 || op != first.op || status != want {
		t.Fatalf("mismatched commit: err=%v count=%d decision=%s status=%s", err, count, op, status)
	}
	t.Logf("store winner=%s status=%s conflict=%d decisions=%d", first.op, status, second.code, count)

	// Failure after retiring a previous trial must roll back all three writes.
	f.card("qa_rollback", "knowledge", "third_party", "OriginOS", 36, "123", 1, "canary")
	f.card("qa_rollback", "knowledge", "third_party", "OriginOS", 36, "123", 2, "pending_review")
	f.exec(`CREATE TRIGGER fail_review BEFORE INSERT ON control_trainer_events
 WHEN NEW.asset_id='qa_rollback' BEGIN SELECT RAISE(ABORT, 'test event failure'); END`)
	body := []byte(`{"asset_id":"qa_rollback","version":2,"operation":"approve"}`)
	if _, code := f.c.trainerMutation(ctx, "evaluations", body); code != 503 {
		t.Fatalf("expected storage failure, got %d", code)
	}
	err = f.c.store.db.QueryRow(`SELECT count(*) FROM control_trainer_assets WHERE asset_id='qa_rollback'
 AND ((version=1 AND status='canary') OR (version=2 AND status='pending_review'))`).Scan(&count)
	if err != nil || count != 2 {
		t.Fatalf("partial decision survived rollback: count=%d err=%v", count, err)
	}
}

// This exercises the receipt gate with synthetic, isolated traces. It cannot
// certify any deployed device or promote any live card.
func TestV36ReviewedTrialNeedsDistinctDeviceReceipts(t *testing.T) {
	f := newLearningFixture(t)
	ctx := context.Background()
	f.card("review_trial", "knowledge", "third_party", "OriginOS", 36, "123", 1, "pending_review")
	decision := []byte(`{"asset_id":"review_trial","version":1,"operation":"approve"}`)
	if _, status := f.c.trainerMutation(ctx, "evaluations", decision); status != 200 {
		t.Fatalf("approval failed: %d", status)
	}
	for _, id := range []string{"local", "server", "unconfirmed", "legacy"} {
		f.grant(id, "distill", "123")
		f.grant(id, "private_reuse", "123")
	}
	_, run, hint := f.recall("OriginOS", 36, "123", false)
	if hint == "" || len(run.Trace.TrainerHits) != 1 || run.Trace.TrainerHits[0].Status != "canary" {
		t.Fatal("approval did not start an isolated trial")
	}
	record := func(id, source string, confirmed bool) {
		t.Helper()
		trace := run.Trace
		trace.TaskID, trace.State, trace.Confirmed = id, stateVerified, confirmed
		trace.AppPackage, trace.AppVersion, trace.SigningDigest = trace.EntryPackage, trace.EntryVersion, trace.EntrySigningDigest
		trace.TrainerContext.Advised = true
		trace.Steps = []planV2TraceStep{{Number: 1, ActionType: "finish", Result: "VERIFIED"}}
		b, err := json.Marshal(trace)
		if err != nil {
			t.Fatal(err)
		}
		f.exec("INSERT OR IGNORE INTO control_plan_v2(task_id,state,invalidated,trace_json) VALUES(?,?,0,?)", id, stateVerified, string(b))
		f.tx(func(tx *sql.Tx) {
			if err := f.c.trainerRecord(ctx, tx, &trace, source); err != nil {
				t.Fatal(err)
			}
			if err := tx.Commit(); err != nil {
				t.Fatal(err)
			}
		})
	}
	check := func(want string, score, receipts int) {
		t.Helper()
		var status string
		var confidence, count int
		err := f.c.store.db.QueryRow(`SELECT status,confidence,
 (SELECT count(*) FROM control_trainer_runs WHERE asset_id='review_trial')
 FROM control_trainer_assets WHERE asset_id='review_trial'`).Scan(&status, &confidence, &count)
		if err != nil || status != want || confidence != score || count != receipts {
			t.Fatalf("status=%s confidence=%d receipts=%d error=%v", status, confidence, count, err)
		}
	}
	const device = "device_terminal_feedback"
	record("server", "model", true)
	record("unconfirmed", device, false)
	check("canary", 60, 0)
	record("legacy", device, true) // selection and a finish alone cannot promote
	check("canary", 60, 0)
	one := f.learningRun(1, "verified")
	f.replayLearning(one)
	check("canary", 65, 1)
	f.learningRun(2, "verified")
	check("active", 70, 2)
}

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
	serve := func(peer, token, path, body string) *httptest.ResponseRecorder {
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
		return w
	}
	request := func(peer, token, path, body string, want int) string {
		t.Helper()
		w := serve(peer, token, path, body)
		if w.Code != want {
			t.Fatalf("%s: %d want %d, %s", path, w.Code, want, w.Body.String())
		}
		return w.Body.String()
	}
	const queue = "metrics?status=pending_review"
	const v1 = `{"asset_id":"qa_daily","version":1,"package_name":"org.example.reader","rom_family":"OriginOS","android_api":36,"app_version":"123","scope":"third_party","intent":"search","hint":"row_title","status":"pending_review"}`
	const decision = `{"asset_id":"qa_daily","version":1,"operation":"approve"}`
	for route, body := range map[string]string{
		"trajectories": "", "metrics": "", "knowledge": v1, "strategies": v1, "evaluations": decision,
	} {
		for _, peer := range []string{"public", "proxy"} {
			request(peer, operator, route, body, 404)
		}
		request("", "", route, body, 401)
		request("", "mktr_"+strings.Repeat("2", 64), route, body, 401)
	}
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
	if _, _, hint := f.recall("OriginOS", 36, "123", false); hint != "" {
		t.Fatal("rejected strategy entered runtime recall")
	}
	// A legacy operator card permits an old version-only client, but a
	// supplied digest must never silently degrade to that compatibility lane.
	request("", review, "evaluations", strings.TrimSuffix(decision, "}")+`,"content_digest":"`+digest("wrong")+`"}`, 409)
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
	t.Run("concurrent_review", func(t *testing.T) {
		// A single accepted HTTP response, a single immutable decision event,
		// and exactly that state visible after the two requests have joined.
		payload := strings.NewReplacer("qa_daily", "qa_race", "row_title", "backtrack").Replace(v1)
		if w := serve("", draft, "knowledge", payload); w.Code != 201 {
			t.Fatalf("race setup: HTTP %d", w.Code)
		}
		// Force a busy admission independently of goroutine scheduling. The
		// short-circuit must neither decide the draft nor append an event.
		f.c.trainerLane <- struct{}{}
		busy := serve("", review, "evaluations", strings.Replace(decision, "qa_daily", "qa_race", 1))
		<-f.c.trainerLane
		if busy.Code != 503 || busy.Header().Get("Retry-After") != "1" || !strings.Contains(busy.Body.String(), "TRAINER_BUSY") {
			t.Fatalf("busy gate: HTTP %d", busy.Code)
		}
		var pending int
		err := f.c.store.db.QueryRow(`SELECT count(*) FROM control_trainer_assets a
 WHERE a.asset_id='qa_race' AND a.status='pending_review' AND NOT EXISTS
 (SELECT 1 FROM control_trainer_events e WHERE e.asset_id=a.asset_id AND e.prior_status='pending_review')`).Scan(&pending)
		if err != nil || pending != 1 {
			t.Fatalf("busy request committed a decision: %d %v", pending, err)
		}
		start := make(chan struct{})
		type result struct {
			op   string
			code int
		}
		done := make(chan result, 2)
		decide := func(op string) int {
			body := strings.NewReplacer("qa_daily", "qa_race", "approve", op).Replace(decision)
			return serve("", review, "evaluations", body).Code
		}
		for _, op := range []string{"approve", "reject"} {
			go func() {
				<-start
				done <- result{op, decide(op)}
			}()
		}
		close(start)
		first, second := <-done, <-done
		if first.code != 200 {
			first, second = second, first
		}
		if first.code != 200 || second.code != 409 && second.code != 503 || decide(second.op) != 409 {
			t.Fatalf("expected one decision plus busy/conflict, then conflict: %+v %+v", first, second)
		}
		want := map[string]string{"approve": "canary", "reject": "rejected"}[first.op]
		var total, matching int
		err = f.c.store.db.QueryRow(`SELECT count(*),count(*) FILTER (
 WHERE e.operation=? AND e.new_status=? AND a.status=e.new_status AND a.confidence=60)
 FROM control_trainer_events e JOIN control_trainer_assets a USING(asset_id,version)
 WHERE e.asset_id='qa_race' AND e.version=1 AND e.prior_status='pending_review'`, first.op, want).Scan(&total, &matching)
		if err != nil || total != 1 || matching != 1 {
			t.Fatalf("decision/state mismatch: %v total=%d matching=%d", err, total, matching)
		}
		t.Logf("winner=%s HTTP=%d loser=%s HTTP=%d retry=409 state=%s decisions=%d", first.op, first.code, second.op, second.code, want, total)
	})
	t.Run("daily_digest_transaction", func(t *testing.T) {
		// Same independent golden vectors as the Python review tool.
		const a = "daily_a9360f1076d3de95f41deffa"
		const b = "daily_8f31e22bb3deb2fe49b8e230"
		const hashA = "20d776f5c57340b2633fe0cd1e90b7c83cf38f7c0239c9c7e9f3e08f4982968d"
		const hashB = "a961ebc5a036e5b18e36f0a40edf2f504628e2a3afa49ffca24eb1542363da54"
		oldNow := f.c.now
		defer func() { f.c.now = oldNow }()
		f.c.now = func() time.Time { return time.Unix(100, 0) }
		knowledge := strings.NewReplacer("qa_daily", a, "row_title", "backtrack", "search", "recovery").Replace(v1)
		request("", operator, "knowledge", strings.Replace(knowledge, `,"status":"pending_review"`, "", 1), 400)
		request("", draft, "knowledge", knowledge, 201)
		f.c.now = func() time.Time { return time.Unix(101, 0) }
		strategy := strings.NewReplacer(a, b, `"status"`, `"route":"adaptive","status"`, "backtrack", "verify_detail").Replace(knowledge)
		request("", draft, "strategies", strategy, 201)
		read := func(id string) string {
			t.Helper()
			var page struct {
				Entries []trainerDraft `json:"pending_review"`
			}
			raw := request("", review, queue, "", 200)
			if err := json.Unmarshal([]byte(raw), &page); err != nil {
				t.Fatal(err)
			}
			for _, row := range page.Entries {
				if row.ID == id {
					return row.ContentDigest
				}
			}
			t.Fatal("expected pending daily draft")
			return ""
		}
		if read(a) != hashA || read(b) != hashB || read(a) != hashA {
			t.Fatal("wrong digest or unstable queue")
		}
		base := strings.Replace(decision, "qa_daily", a, 1)
		approve := func(hash string) string { return strings.TrimSuffix(base, "}") + `,"content_digest":"` + hash + `"}` }
		request("", draft, "evaluations", approve(hashA), 403)
		request("", review, "evaluations", base, 400)
		request("", operator, "evaluations", base, 400)
		request("", review, "evaluations", approve(""), 400)
		request("", review, "evaluations", strings.Replace(approve(hashA), "content_digest", "content_sha256", 1), 400)
		request("", review, "evaluations", approve(strings.ToUpper(hashA)), 400)
		request("", review, "evaluations", strings.Replace(approve(hashA), `"`+hashA+`"`, "null", 1), 400)
		request("", review, "evaluations", strings.TrimSuffix(approve(hashA), "}")+`,"content_digest":"`+hashA+`"}`, 400)
		request("", review, "evaluations", approve(hashB), 409)
		// Display A, then change *the same stored ID and version* before
		// posting A's decision. Neither changed content nor changed scope
		// may be approved. No event or unrelated trial may be affected.
		for _, change := range []string{"hint='public_help'", "scope='system'", "android_api=35", "app_version='124'", "rom_family='AOSP'"} {
			f.exec("UPDATE control_trainer_assets SET "+change+" WHERE asset_id=?", a)
			if read(a) == hashA {
				t.Fatal("digest failed to bind", change)
			}
			request("", review, "evaluations", approve(hashA), 409)
			f.exec("UPDATE control_trainer_assets SET hint='backtrack',scope='third_party',android_api=36,app_version='123',rom_family='OriginOS' WHERE asset_id=?", a)
		}
		f.exec("UPDATE control_trainer_assets SET route='backup' WHERE asset_id=?", b)
		if read(b) == hashB {
			t.Fatal("strategy route not bound")
		}
		request("", review, "evaluations", strings.Replace(approve(hashB), a, b, 1), 409)
		var count int
		if err := f.c.store.db.QueryRow("SELECT count(*) FROM control_trainer_events WHERE asset_id IN (?,?) AND operation='approve'", a, b).Scan(&count); err != nil || count != 0 {
			t.Fatal("drift was committed", err, count)
		}
		if got := request("", review, "evaluations", approve(read(a)), 200); !strings.Contains(got, `"status":"canary"`) {
			t.Fatal("approval must not activate")
		}
		request("", review, "evaluations", approve(hashA), 409)
		request("", review, "evaluations", strings.NewReplacer(a, b, "approve", "reject").Replace(base), 200)
		request("", operator, "evaluations", strings.Replace(base, "approve", "stale", 1), 200)
		if err := f.c.store.db.QueryRow("SELECT count(*) FROM control_trainer_events WHERE asset_id=? AND operation='approve' AND new_status='canary'", a).Scan(&count); err != nil || count != 1 {
			t.Fatal("not exactly one trial", err, count)
		}
	})
	if err = os.Remove(path); err != nil {
		t.Fatal(err)
	}
	request("", draft, "knowledge", v1, 401)
	request("", review, queue, "", 401)
}
