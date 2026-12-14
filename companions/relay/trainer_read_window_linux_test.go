//go:build linux

package main

import (
	"encoding/json"
	"fmt"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"
)

// Exercise the private HTTP handler and the real SQL over isolated, synthetic
// terminal rows. A granted row stands for the output of the live consent view;
// this test never opens a production DB or records an actual device receipt.
type windowFixture struct {
	portableFixture
	g               *gateway
	draft, reviewer string
}

func newWindowFixture(t *testing.T) windowFixture {
	t.Helper()
	f := newPortableFixture(t)
	f.exec(`ALTER TABLE control_plan_v2 ADD step_no INTEGER DEFAULT 2;
 ALTER TABLE control_plan_v2 ADD step_no_v2 INTEGER;
 CREATE TABLE control_tasks(id TEXT PRIMARY KEY, tenant_id TEXT, device_id TEXT, status TEXT, created_at INTEGER, terminal_at INTEGER);
 CREATE TABLE control_plan_v2_checkpoint(task_id TEXT PRIMARY KEY,step_no INTEGER);`)
	home, err := os.UserHomeDir()
	if err != nil {
		t.Fatal(err)
	}
	dir, err := os.MkdirTemp(home, ".mika-window-")
	if err != nil {
		t.Fatal(err)
	}
	token := filepath.Join(dir, "trainer.token")
	t.Cleanup(func() { os.Remove(token); os.Remove(dir) })
	key := []byte("mktr_" + strings.Repeat("b", 64))
	if err = os.WriteFile(token, key, 0600); err != nil {
		t.Fatal(err)
	}
	if _, err = readPlanV2Gateway(token); err != nil {
		t.Fatal("private test token fixture: ", err)
	}
	f.c.trainerTokenFile = token
	f.c.trainerLane = make(chan struct{}, 1)
	f.c.redeemKey = []byte("test-only-window")
	return windowFixture{f, &gateway{base: "https://relay.example", control: f.c},
		string(trainerScopedKey(key, "mkdr_")), string(trainerScopedKey(key, "mkrv_"))}
}

type windowPage struct {
	Items []trainerTrajectory `json:"trajectories"`
	Stats []struct {
		Kind                      string
		Tasks, Eligible, Verified int
		Seconds                   int `json:"total_seconds"`
	} `json:"metrics"`
	Eligible map[string]int `json:"eligible_by_kind"`
	Next     string         `json:"next_cursor"`
}

func (f windowFixture) get(route, token string, want int) windowPage {
	f.t.Helper()
	r := httptest.NewRequest("GET", f.g.base+"/api/v1/trainer/"+route, nil)
	r.RemoteAddr = "127.0.0.1:1234"
	if token != "" {
		r.Header.Set("Authorization", "Bearer "+token)
	}
	w := httptest.NewRecorder()
	f.g.ServeHTTP(w, r)
	if w.Code != want {
		f.t.Fatalf("%s: got %d want %d", route, w.Code, want)
	}
	var page windowPage
	if want == 200 {
		if err := json.Unmarshal(w.Body.Bytes(), &page); err != nil {
			f.t.Fatal(err)
		}
		// Numeric echoes must be present on both endpoints on every filtered
		// page; the old response has neither key (not even null or zero).
		var fields map[string]json.RawMessage
		if err := json.Unmarshal(w.Body.Bytes(), &fields); err != nil {
			f.t.Fatal(err)
		}
		for _, key := range []string{"from_ts", "to_ts"} {
			if string(fields[key]) != r.URL.Query().Get(key) {
				f.t.Fatalf("%s: wrong or unexpected %s echo %s", route, key, fields[key])
			}
		}
		for _, field := range []string{"task_", "sensitive-fixture", "org.example.reader", "tenant", "device", "signer", "terminal_at"} {
			if strings.Contains(w.Body.String(), field) {
				f.t.Fatalf("unexpected raw field %s", field)
			}
		}
	}
	return page
}

func (f windowFixture) seed(n int, terminal int64, both bool) string {
	f.t.Helper()
	id := fmt.Sprintf("task_%032x", n)
	trace := planV2Trace{TaskID: id, TenantID: "tenant", DeviceID: "device", State: stateVerified,
		LearningAllowed: true, Confirmed: true, TaskKey: "sensitive-fixture", Steps: []planV2TraceStep{{Number: 1, ActionType: "tap", Result: "APPLIED", Reason: "sensitive-fixture"}}}
	raw, err := json.Marshal(trace)
	if err != nil {
		f.t.Fatal(err)
	}
	f.exec("INSERT INTO control_tasks VALUES(?,'tenant','device',?,?,?)", id, stateVerified, terminal-15, terminal)
	f.exec("INSERT INTO control_plan_v2(task_id,state,invalidated,trace_json) VALUES(?,?,0,?)", id, stateVerified, string(raw))
	f.grant(id, "distill", "123")
	for _, k := range []string{"knowledge", "strategies"} {
		f.exec(`INSERT INTO control_trainer_runs VALUES(?,'window_card',1,?,'org.example.reader','OriginOS',36,'123',1,?,0,0,0,'tenant','device','signer')`, id, k, stateVerified)
		if !both {
			break
		}
	}
	return f.c.planV2MAC("trainer-run", "tenant", id)[:32]
}

func TestTrainerWindowHTTPValidationAndScope(t *testing.T) {
	f := newWindowFixture(t)
	const bounds = "from_ts=1&to_ts=86401"
	for _, kind := range []string{"trajectories", "metrics"} {
		for _, bad := range []string{
			"from_ts=1", "to_ts=2", "from_ts=0&to_ts=1", "from_ts=2&to_ts=2", "from_ts=3&to_ts=2",
			"from_ts=-1&to_ts=1", "from_ts=01&to_ts=2", "from_ts=1&to_ts=86402", "from_ts=1&to_ts=1.5",
			"from_ts=1&to_ts=9223372036854775808", bounds + "&from_ts=2", bounds + "&to_ts=2",
		} {
			f.get(kind+"?"+bad, f.draft, 400)
		}
		f.get(kind+"?"+bounds, "", 401)
		f.get(kind+"?"+bounds, f.draft, 200)
	}
	f.get("metrics?status=pending_review&"+bounds, f.reviewer, 400)
	f.get("trajectories?"+bounds, f.reviewer, 403)
	f.get("metrics?"+bounds, f.reviewer, 200)
}

func TestTrainerWindowUsesTerminalUTCAndRespectsLiveEligibility(t *testing.T) {
	f := newWindowFixture(t)
	midnight := time.Date(2026, 12, 14, 0, 0, 0, 0, time.UTC).Unix()
	before := f.seed(1, midnight-1, false)
	start := f.seed(2, midnight, true)
	last := f.seed(3, midnight+86399, false)
	after := f.seed(4, midnight+86400, false)
	// Both sides of midnight belong to exactly one interval. Creation time
	// is deliberately earlier than from_ts for the first item in each day.
	cases := []struct {
		from, to   int64
		ids        []string
		strategies int
	}{
		{midnight - 1, midnight, []string{before}, 0},
		{midnight, midnight + 86400, []string{last, start}, 1},
		{midnight + 86400, midnight + 86401, []string{after}, 0},
		{midnight + 1, midnight + 7, []string{}, 0},
		{0, 0, []string{after, last, start, before}, 1},
	}
	for _, tc := range cases {
		q := ""
		if tc.from != 0 {
			q = fmt.Sprintf("?from_ts=%d&to_ts=%d", tc.from, tc.to)
		}
		traces := f.get("trajectories"+q, f.draft, 200)
		var ids []string
		for _, it := range traces.Items {
			ids = append(ids, it.ID)
		}
		if traces.Items == nil || traces.Next != "" || !slices.Equal(ids, tc.ids) {
			t.Fatalf("wrong events or cursor for %s: %v", q, traces)
		}
		metrics := f.get("metrics"+q, f.reviewer, 200)
		if metrics.Next != "" || metrics.Stats == nil || metrics.Eligible == nil || metrics.Eligible["knowledge"] != len(tc.ids) ||
			metrics.Eligible["strategies"] != tc.strategies || len(metrics.Stats) != len(metrics.Eligible) {
			t.Fatalf("wrong metrics for %s: %v", q, metrics)
		}
		for _, m := range metrics.Stats {
			if m.Tasks != metrics.Eligible[m.Kind] || m.Verified != m.Tasks || m.Eligible != m.Tasks || m.Seconds != 15*m.Tasks {
				t.Fatalf("wrong totals for %s: %v", q, m)
			}
		}
	}
	q := fmt.Sprintf("?from_ts=%d&to_ts=%d", midnight, midnight+86400)
	if v := f.get("metrics"+q+"&kind=knowledge&asset_id=window_card&version=1", f.draft, 200); len(v.Stats) != 1 || v.Stats[0].Tasks != 2 {
		t.Fatalf("asset filter: %v", v)
	}
	if v := f.get("trajectories"+q+"&rom_family=AOSP", f.draft, 200); len(v.Items) != 0 {
		t.Fatal("lost ROM isolation")
	}
	f.exec("DELETE FROM control_plan_learning_live WHERE task_id=?", fmt.Sprintf("task_%032x", 2))
	f.exec("UPDATE control_plan_v2 SET invalidated=1 WHERE task_id=?", fmt.Sprintf("task_%032x", 3))
	if v := f.get("trajectories"+q, f.draft, 200); len(v.Items) != 0 {
		t.Fatal("invalidated or revoked trajectory exported")
	}
	if v := f.get("metrics"+q, f.draft, 200); len(v.Eligible)+len(v.Stats) != 0 {
		t.Fatal("invalidated or revoked metrics exported")
	}
}

func TestTrainerWindowSparseCursorAndSameSecondPagination(t *testing.T) {
	f := newWindowFixture(t)
	const second = 1800000000
	var want []string
	for i := 1; i <= 69; i++ {
		want = append(want, f.seed(i, second, false))
		f.seed(i+100, second-1, false)
	}
	// More than one legacy candidate page after the window. A raw rowid
	// LIMIT before filtering would return empty pages and unrelated cursors.
	for i := 200; i < 280; i++ {
		f.seed(i, second+1, false)
	}
	slices.Reverse(want)
	const q = "?from_ts=1800000000&to_ts=1800000001"
	for _, kind := range []string{"trajectories", "metrics"} {
		path := kind + q
		if kind == "trajectories" {
			path += "&limit=11"
		}
		next := ""
		last := int64(1<<63 - 1)
		total := 0
		for pageNo := 1; ; pageNo++ {
			page := f.get(path+next, f.draft, 200)
			if kind == "trajectories" {
				if len(page.Items) != min(11, len(want)-total) {
					t.Fatalf("empty or incorrectly sized page %d", pageNo)
				}
				for _, tr := range page.Items {
					if tr.ID != want[total] {
						t.Fatalf("missing, duplicated or reordered item %d", total)
					}
					total++
				}
			} else {
				n := min(64, len(want)-total)
				if len(page.Stats) != 1 || page.Stats[0].Tasks != n || page.Eligible["knowledge"] != n {
					t.Fatalf("metrics page %d: %v", pageNo, page)
				}
				total += n
			}
			if page.Next == "" {
				break
			}
			n, err := strconv.ParseInt(page.Next, 10, 64)
			if err != nil || n < 1 || n >= last || total >= len(want) {
				t.Fatalf("invalid continuation %q", page.Next)
			}
			last = n
			next = "&cursor=" + page.Next
		}
		if total != len(want) {
			t.Fatalf("%s: got %d want %d", kind, total, len(want))
		}
	}
	for _, kind := range []string{"trajectories", "metrics"} {
		v := f.get(kind+"?from_ts=1800000002&to_ts=1800000003", f.draft, 200)
		if len(v.Items)+len(v.Stats) != 0 || v.Next != "" {
			t.Fatal("empty window must have no cursor")
		}
	}
}
