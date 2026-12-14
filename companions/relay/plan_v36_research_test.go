package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestV36ResearchSharesTwoInferenceSlots(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	var calls, live, peak atomic.Int32
	entered := make(chan struct{}, 3)
	release := make(chan struct{})
	up := &stepUpstream{url: localModelEndpoint, client: &http.Client{Transport: v33ReplyTransport(func(r *http.Request) (*http.Response, error) {
		calls.Add(1)
		n := live.Add(1)
		defer live.Add(-1)
		for previous := peak.Load(); n > previous && !peak.CompareAndSwap(previous, n); previous = peak.Load() {
		}
		entered <- struct{}{}
		select {
		case <-release:
		case <-r.Context().Done():
			return nil, r.Context().Err()
		}
		return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(`{"choices":[{"message":{"content":"ok"}}]}`))}, nil
	})}}
	done := make(chan error, 2)
	for range 2 {
		go func() {
			_, err := up.chat(ctx, modelRequest{Model: "main"})
			done <- err
		}()
	}
	for range 2 {
		select {
		case <-entered:
		case <-ctx.Done():
			t.Fatal("two inferences did not enter the shared transport")
		}
	}
	db, err := sql.Open("sqlite", ":memory:")
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	fence := &stepKnowledgeFence{db: db, current: func(context.Context, *sql.Tx) bool { return true }}
	parent := modelRequest{Model: "main", knowledge: fence, routes: &planV2Routes{primary: planV2Capabilities{name: "main", window: 8192, output: 1024}}}
	query := planV2TechQuery{topic: "storage"}
	req := researchRequest(parent, planV2WebEvidence{Topic: query.topic}, []publicCheck{{q: query}})
	_, err = up.chatPhoneStep(ctx, req, time.Now().Add(100*time.Millisecond))
	if !errors.Is(err, context.DeadlineExceeded) || calls.Load() != 2 {
		t.Fatalf("research escaped busy inference lanes: calls=%d err=%v", calls.Load(), err)
	}
	close(release)
	for range 2 {
		if err := <-done; err != nil {
			t.Fatal(err)
		}
	}
	if _, err := up.chatPhoneStep(ctx, req, time.Now().Add(2*time.Second)); err != nil {
		t.Fatal(err)
	}
	if calls.Load() != 3 || peak.Load() != 2 || live.Load() != 0 {
		t.Fatalf("calls=%d peak=%d live=%d", calls.Load(), peak.Load(), live.Load())
	}
	t.Logf("isolated transport calls=%d peak=%d live=%d", calls.Load(), peak.Load(), live.Load())
}

func responseV36(t *testing.T, content string) modelResponse {
	t.Helper()
	var r modelResponse
	raw, _ := json.Marshal(content)
	if e := json.Unmarshal([]byte(`{"choices":[{"finish_reason":"stop","message":{"content":`+string(raw)+`}}]}`), &r); e != nil {
		t.Fatal(e)
	}
	return r
}

func TestV36TypedWebAndChatOnly(t *testing.T) {
	m := conversationInput{Question: "帮我确认手机存储", ChatOnly: true}
	r := responseV36(t, `{"goal_status":"DEVICE_REQUIRED"}`)
	if s, a, ok := m.reply(r); !ok || s != "COMPLETED" || a == "" {
		t.Fatal("chat escaped into execution")
	}
	m.ChatOnly = false
	if s, _, ok := m.reply(r); !ok || s != "DEVICE_REQUIRED" {
		t.Fatal("auto handoff changed")
	}
	m.History = []conversationTurn{{"user", "不要联网查找"}}
	if m.allowWeb() {
		t.Fatal("forgot no-web instruction")
	}
	m.History = nil
	if !m.allowWeb() {
		t.Fatal("lost normal lookup")
	}
	for _, extra := range []string{`"subgoals":["storage","storage"]`, `"subgoals":["theme"]`, `"subgoals":["storage","battery","wifi"]`, `"subgoals":["untrusted"]`, `"q":"phone-number"`, `"url":"https://localhost"`, `"platform":"private"`, `"subgoals":[]`, `"subgoals":null`} {
		q, requested := planV2WebRequest(responseV36(t, `{"action_type":"web_search","topic":"theme",`+extra+"}"))
		if !requested || q.terms() != "" {
			t.Fatalf("bad outbound slot: %+v", q)
		}
	}
	q, ok := planV2WebRequest(responseV36(t, `{"action_type":"web_search","topic":"storage","platform":"android","subgoals":["file_manager","downloads"]}`))
	if !ok || q.terms() != "android storage space" || len(q.subgoals) != 2 {
		t.Fatal(q)
	}
	for _, raw := range []string{`{"checks":[0]}`, `{"checks":[2,2]}`, `{"checks":[4]}`, `{"checks":[1],"command":"tap"}`, `{"checks":[1],"checks":[2]}`, `{"checks":[1,2,3]}`} {
		if researchOrder(responseV36(t, raw), 3) != nil {
			t.Fatal("untrusted ranking accepted")
		}
	}
	for _, addr := range []string{"http://support.google.com/android/answer/1234", "https://127.0.0.1/search", "https://internal.local/search", "https://api.stackexchange.com@127.0.0.1/2.3/search/advanced", "https://support.google.com/redirect?url=bad", "https://support.google.com/android/answer/1234?hl=en&pii=private"} {
		u, _ := url.Parse(addr)
		if (planV2WebConfig{backend: "public_tech"}).permits(u) || planV2SearchEndpoint(addr) {
			t.Fatal("unsafe public destination")
		}
	}
}

func TestV36ResearchDeadlines(t *testing.T) {
	now := time.Unix(42, 0)
	for _, tc := range []struct{ left, rank, check time.Duration }{
		{35 * time.Second, 10 * time.Second, 25 * time.Second},
		{22 * time.Second, 8 * time.Second, 12 * time.Second},
		{15500 * time.Millisecond, 1500 * time.Millisecond, 5500 * time.Millisecond},
		{13 * time.Second, -time.Second, 3 * time.Second},
	} {
		end := now.Add(tc.left)
		rank, check := researchDeadlines(now, end)
		if rank.Sub(now) != tc.rank || check.Sub(now) != tc.check || check.Sub(rank) < 4*time.Second || end.Sub(check) != 10*time.Second {
			t.Fatalf("remaining %v: rank=%v check=%v", tc.left, rank.Sub(now), check.Sub(now))
		}
	}
}

func TestV36ResearchMeterAndProgress(t *testing.T) {
	db, err := sql.Open("sqlite", ":memory:")
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	var fenced, modelCalls int
	fence := &stepKnowledgeFence{db: db, current: func(context.Context, *sql.Tx) bool { fenced++; return true }}
	parent := modelRequest{planV2: true, planStep: 7, Model: "main", routes: &planV2Routes{primary: planV2Capabilities{name: "main", window: 8192, output: 1024}},
		knowledge: fence, visionFrame: "private-frame", Messages: []modelMessage{stringMessage("system", "private-system"), stringMessage("user", "private-goal")}}
	up := &stepUpstream{url: localModelEndpoint, client: &http.Client{Transport: v33ReplyTransport(func(r *http.Request) (*http.Response, error) {
		modelCalls++
		raw, e := io.ReadAll(r.Body)
		if e != nil || strings.Contains(string(raw), "private-") || strings.Contains(string(raw), "image_url") || strings.Contains(string(raw), "https:") || !strings.Contains(string(raw), "Researcher") {
			t.Fatal("unsafe or missing research role")
		}
		return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(`{"choices":[{"message":{"content":"{\"checks\":[1,2]}"}}]}`))}, nil
	})}}
	topic := planV2TechQuery{topic: "storage", platform: "android", subgoals: []string{"downloads"}}
	trace := planV2Trace{Revision: 1, webConfig: planV2WebConfig{backend: "public_tech"}}
	meter := &planV2Metrics{}
	ctx, cancel := context.WithTimeout(context.WithValue(context.Background(), planV2MeterKey{}, meter), 25*time.Second)
	defer cancel()
	w := httptest.NewRecorder()
	req := httptest.NewRequest("POST", "/", nil)
	req.Header.Set("Accept", "text/event-stream")
	stream := newPlanV2ReplyWriter(w, req, 7)
	end := time.Now().Add(25 * time.Second)
	lookup := func(c publicCheck, until time.Time) bool {
		if len(trace.Web) > 0 && !until.Equal(end.Add(-10*time.Second)) {
			t.Fatal("secondary lookup ate into the executor reserve")
		}
		host := "android.stackexchange.com"
		if c.publisher {
			host = "support.google.com"
		}
		trace.Web = append(trace.Web, planV2WebEvidence{Topic: c.q.topic, Backend: "public_tech", Status: "found", Source: "https://" + host + "/example", SourceSHA256: strings.Repeat("a", 64), Labels: []string{"Storage", "private-person"}})
		return true
	}
	_, _ = stream.withProgress(ctx, cancel, &trace, func(call context.Context) (planV2Action, error) {
		if !up.researchGroup(call, end, &trace, topic, parent, true, false, lookup) {
			t.Error("research skipped")
		}
		return planV2Action{}, nil
	})
	if len(trace.Web) != 3 || modelCalls != 1 || fenced != 1 || len(meter.Calls) != 1 || meter.Calls[0].DecisionAdmission != "research_selected" {
		t.Fatalf("call/fence mismatch: %#v %#v", trace.Web, meter)
	}
	report := trace.Web[0].Research
	if report == nil || report.Subgoals != 3 || report.Sources != 2 || strings.Join(report.Shared, ",") != "Storage" {
		t.Fatalf("bad corroboration: %+v", report)
	}
	got := strings.Join(trace.planV2WebMemory(), " ")
	if !strings.Contains(got, "shared public hints: Storage") || strings.Contains(got, "private-") || len(got) > 129 {
		t.Fatal("invalid context projection")
	}
	raw := w.Body.String()
	for _, marker := range []string{"（1/3）", "（2/3）", "（3/3）"} {
		if !strings.Contains(raw, marker) {
			t.Fatalf("missing %s", marker)
		}
	}
	if strings.Contains(raw, "private-") || strings.Contains(raw, "https:") || strings.Contains(raw, "android.stackexchange.com") {
		t.Fatal("private data in SSE")
	}
	trace.Web = nil
	topic.subgoals = nil
	if up.researchGroup(ctx, time.Now().Add(25*time.Second), &trace, topic, parent, true, false, lookup) || modelCalls != 1 || len(trace.Web) != 1 {
		t.Fatal("simple lookup expanded")
	}
	trace.Web = nil
	if up.researchGroup(ctx, time.Now().Add(25*time.Second), &trace, topic, parent, false, true, lookup) || modelCalls != 1 {
		t.Fatal("spent last executor slot")
	}
	trace.Web = nil
	if up.researchGroup(ctx, time.Now().Add(15*time.Second), &trace, topic, parent, true, true, lookup) || modelCalls != 1 || len(trace.Web) != 1 || trace.Web[0].Research != nil {
		t.Fatal("started researcher with no time to verify and execute")
	}
	trace.Web = nil
	blocked := func(publicCheck, time.Time) bool { return false }
	if up.researchGroup(ctx, time.Now().Add(25*time.Second), &trace, topic, parent, true, true, blocked) || len(trace.Web) > 0 {
		t.Fatal("ignored cooldown")
	}
}

// Exercise the actual research serializer, gateway fence and loopback HTTP wire.
// Synthetic SQLite records, a synthetic phone context and local HTTP replies only.
func TestV36ResearchReviewerWireOmitsPrivateTraining(t *testing.T) {
	const card, strategy = "private_research_card_31", "private_research_strategy_64"
	const screen, goal = "screen_private_67", "search private_wish_42"
	f := newPortableFixture(t)
	f.card(card, "knowledge", "third_party", "OriginOS", 36, "123", 1, "active")
	f.card(strategy, "strategies", "third_party", "OriginOS", 36, "123", 1, "canary")
	for _, p := range []string{"private_reuse", "distill"} {
		f.grant("local", p, "123")
	}
	in, run, selected := f.recall("OriginOS", 36, "123", false)
	if selected != trainerHints["search_entry"]+" "+trainerHints["verify_detail"] ||
		len(run.Trace.TrainerHits) != 2 || run.Trace.TrainerHits[0].ID != card ||
		run.Trace.TrainerHits[1].ID != strategy || run.Trace.TrainerHits[1].Route != "adaptive" {
		t.Fatal("missing actual private card and strategy selection")
	}
	run.Hint = selected
	run.Trace.BurstSample = &burstEdge{Page: strings.Repeat("a8", 32), Type: "tap", TargetMAC: strings.Repeat("6c", 32)}
	in.Step, in.Goal, in.Package = 1, goal, "org.example.reader"
	in.Controls = []planV2Node{{Ref: "e1", Role: "TextView", Text: screen}}
	parent := modelRequest{planV2: true, planStep: 1, Model: "planner", routes: &planV2Routes{
		primary: planV2Capabilities{name: "planner", window: 8192, output: 1024},
		backup:  planV2Capabilities{name: "reviewer", window: 8192, output: 1024},
	}}
	if err := planV2BuildContext(&parent, &in, &run); err != nil || run.Hint != selected ||
		len(parent.Messages) != 2 || !strings.Contains(string(parent.Messages[1].Content), screen) ||
		!strings.Contains(string(parent.Messages[1].Content), goal) {
		t.Fatal("expected a real parent context with current screen and local-only advice")
	}
	parent.visionFrame = "private_frame_73"
	var calls, fences atomic.Int32
	parent.knowledge = &stepKnowledgeFence{db: f.c.store.db, current: func(ctx context.Context, tx *sql.Tx) bool {
		fences.Add(1)
		return f.c.trainerLiveHint(ctx, tx, &run.Trace) == selected
	}}

	// Inspect keys and values, including nested JSON encoded as message strings.
	restricted := []string{card, strategy, trainerHints["search_entry"], trainerHints["verify_detail"],
		"search_entry", "verify_detail", "adaptive", "optional_advice", "trainerhits", "burstsample",
		run.Trace.BurstSample.Page, run.Trace.BurstSample.TargetMAC, screen, "private_wish_42", string(parent.visionFrame), "image_url"}
	var leaks func(string) bool
	leaks = func(s string) bool {
		lower := strings.ToLower(s)
		for _, token := range restricted {
			if token == "" || strings.Contains(lower, strings.ToLower(token)) {
				return true
			}
		}
		if json.Valid([]byte(s)) {
			d := json.NewDecoder(strings.NewReader(s))
			for {
				token, err := d.Token()
				if err != nil {
					break
				}
				if value, ok := token.(string); ok && leaks(value) {
					return true
				}
			}
		}
		return false
	}
	escaped, _ := json.Marshal("{\"debug\":\"\\u0070" + card[1:] + "\"}")
	if !leaks(string(escaped)) {
		t.Fatal("sentinel missed escaped, nested private ID")
	}

	web, _, gets := newSearchTest(t, vc89StackConfig, func(w http.ResponseWriter, r *http.Request) {
		header, err := json.Marshal(r.Header)
		uri, decodeErr := url.QueryUnescape(r.RequestURI)
		if err != nil || decodeErr != nil || leaks(uri) || leaks(string(header)) || r.ContentLength != 0 {
			t.Error("private or malformed public lookup")
		}
		switch r.Host + r.URL.Path {
		case "api.stackexchange.com/2.3/search/advanced":
			w.Header().Set("Content-Type", "application/json")
			io.WriteString(w, vc89Question)
		case "api.stackexchange.com/2.3/questions/17/answers":
			w.Header().Set("Content-Type", "application/json")
			io.WriteString(w, vc89Answer)
		case "support.google.com/android/topic/7651524":
			w.Header().Set("Content-Type", "text/html")
			io.WriteString(w, vc89Index)
		case "support.google.com/android/answer/12345":
			w.Header().Set("Content-Type", "text/html")
			io.WriteString(w, vc89Article)
		default:
			t.Error("unexpected search destination")
		}
	})
	provider := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		if fences.Load() != 3 || gets.Load() != 2 {
			t.Error("expected two fenced lookups and a fresh reviewer authority check")
		}
		raw, err := io.ReadAll(r.Body)
		header, headerErr := json.Marshal(r.Header)
		if err != nil || headerErr != nil || r.Method != http.MethodPost ||
			"http://"+r.Host+r.RequestURI != localModelEndpoint || r.Header.Get("Authorization") != "Bearer test-only" ||
			leaks(r.RequestURI) || leaks(string(header)) || leaks(string(raw)) {
			t.Error("private data or invalid envelope at reviewer HTTP endpoint")
		}
		var wire struct {
			Model    string
			Messages []struct{ Role, Content string }
		}
		var review struct {
			Topic   string
			Labels  []string `json:"public_labels"`
			Options []struct {
				Terms     string `json:"public_terms"`
				Publisher bool   `json:"publisher_help"`
			}
		}
		if json.Unmarshal(raw, &wire) != nil || wire.Model != "reviewer" || len(wire.Messages) != 2 ||
			wire.Messages[1].Role != "user" || json.Unmarshal([]byte(wire.Messages[1].Content), &review) != nil ||
			review.Topic != "storage" || !strings.Contains(strings.Join(review.Labels, " "), "Storage") ||
			len(review.Options) == 0 || !review.Options[0].Publisher || review.Options[0].Terms != "storage space" {
			t.Error("missing typed public topic, source label or publisher choice at distinct reviewer")
		}
		w.Header().Set("Content-Type", "application/json")
		io.WriteString(w, `{"choices":[{"message":{"content":"{\"checks\":[1]}"},"finish_reason":"stop"}]}`)
	}))
	defer provider.Close()
	local, err := url.Parse(provider.URL)
	if err != nil {
		t.Fatal(err)
	}
	up := newStepUpstream("test-only")
	up.web = web
	up.client.Transport = v33ReplyTransport(func(req *http.Request) (*http.Response, error) {
		if req.URL.String() != localModelEndpoint {
			t.Fatal("unexpected reviewer destination")
		}
		r := req.Clone(req.Context())
		r.URL.Host = local.Host
		return provider.Client().Transport.RoundTrip(r)
	})
	run.Trace.webConfig = web.config()
	q, ok := planV2WebRequest(responseV36(t, `{"action_type":"web_search","topic":"storage","platform":"android"}`))
	if !ok || !up.research(context.Background(), time.Now().Add(30*time.Second), parent.knowledge, &run.Trace, 1, q, parent, true, true) ||
		calls.Load() != 1 || fences.Load() != 5 || gets.Load() != 4 || len(run.Trace.Web) != 2 {
		t.Fatalf("incomplete review: calls=%d fences=%d public GETs=%d", calls.Load(), fences.Load(), gets.Load())
	}
	if report := run.Trace.Web[0].Research; report == nil || report.SingleModel ||
		report.Admission != "research_selected" || report.Sources != 2 {
		t.Fatal("reviewer did not drive the independent publisher check")
	}
	t.Logf("selected=%d, public GETs=%d, reviewer POSTs=%d, live SQL checks=%d, distinct sources=%d", len(run.Trace.TrainerHits), gets.Load(), calls.Load(), fences.Load(), run.Trace.Web[0].Research.Sources)
}
