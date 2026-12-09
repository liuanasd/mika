package main

import (
	"io"
	"net/http"
	"net/url"
	"strings"
	"testing"

	"github.com/coder/websocket"
)

func superviseLogin(t *testing.T, f *fixture, c *websocket.Conn, supToken, taskID string) *http.Cookie {
	t.Helper()
	done := make(chan struct{})
	go func() {
		defer close(done)
		req := readFrame(t, c)
		if req.Method != http.MethodGet || req.Path != "/api/v1/supervise/session" || req.Headers["authorization"] != "Bearer "+supToken {
			t.Errorf("unexpected supervise login probe: %s %s auth=%q", req.Method, req.Path, req.Headers["authorization"])
		}
		sendFrame(t, c, frame{
			Type: "response", ID: req.ID, Status: 200,
			Headers: map[string]string{"content-type": "application/json"},
			Body:    []byte(`{"authorized":true,"task_id":"` + taskID + `","supervisor_id":"dot","supervisor_name":"Dot"}`),
		})
	}()
	form := url.Values{"token": {supToken}}
	status, headers, _ := f.request(t, "POST", "/supervise/login", "", form.Encode(), "application/x-www-form-urlencoded")
	if status != 200 {
		t.Fatalf("supervise login status %d", status)
	}
	<-done
	cookies := (&http.Response{Header: headers}).Cookies()
	if len(cookies) == 0 || cookies[0].Name != superviseCookie || !cookies[0].HttpOnly || cookies[0].SameSite != http.SameSiteStrictMode {
		t.Fatalf("missing strict httponly supervise cookie: %v", cookies)
	}
	return cookies[0]
}

func TestSupervisePageIsolationLoginAndGuidanceForwarding(t *testing.T) {
	f := newFixture(t)
	status, headers, page := f.request(t, "GET", "/supervise", "", "", "")
	if status != 200 || !strings.Contains(string(page), "Mika Supervise") {
		t.Fatalf("supervise page: %d", status)
	}
	if csp := headers.Get("Content-Security-Policy"); !strings.Contains(csp, "connect-src 'self'") {
		t.Fatalf("supervise CSP unexpected: %q", csp)
	}

	if unauth, _, _ := f.request(t, "GET", "/supervise/api/task", "", "", ""); unauth != 401 {
		t.Fatalf("expected 401 without session, got %d", unauth)
	}

	f.pair(t)
	c := f.connect(t)
	supToken := "sup_task_specific_token_123"
	cookie := superviseLogin(t, f, c, supToken, "task-ro-1")

	// Session endpoint never exposes the token and pins task_id.
	sessStatus, _, sessBody := requestWithCookie(t, f, "GET", "/supervise/session", cookie)
	if sessStatus != 200 || !strings.Contains(string(sessBody), `"task_id":"task-ro-1"`) || strings.Contains(string(sessBody), supToken) {
		t.Fatalf("unexpected session body: %d %s", sessStatus, sessBody)
	}

	// GET /supervise/api/task pins path strictly to authorized task-ro-1 and strips Origin/Cookie.
	readDone := make(chan struct{})
	go func() {
		defer close(readDone)
		req := readFrame(t, c)
		if req.Method != "GET" || req.Path != "/api/v1/supervise/tasks/task-ro-1" {
			t.Errorf("unexpected task read forward: %s %s", req.Method, req.Path)
		}
		if req.Headers["authorization"] != "Bearer "+supToken || req.Headers["origin"] != "" || req.Headers["cookie"] != "" {
			t.Errorf("bad forwarded headers: %v", req.Headers)
		}
		sendFrame(t, c, frame{
			Type: "response", ID: req.ID, Status: 200,
			Headers: map[string]string{"content-type": "application/json"},
			Body:    []byte(`{"task_id":"task-ro-1","status":"running"}`),
		})
	}()
	req, _ := http.NewRequest("GET", f.server.URL+"/supervise/api/task", nil)
	req.AddCookie(cookie)
	req.Header.Set("Origin", f.server.URL)
	resp, err := f.client.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	body, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	<-readDone
	if resp.StatusCode != 200 || !strings.Contains(string(body), `"task_id":"task-ro-1"`) {
		t.Fatalf("task proxy failed: %d %s", resp.StatusCode, body)
	}

	// POST /supervise/api/guidance rejects foreign Origin and forwards same-origin guidance to task-ro-1.
	badReq, _ := http.NewRequest("POST", f.server.URL+"/supervise/api/guidance", strings.NewReader(`{}`))
	badReq.AddCookie(cookie)
	badReq.Header.Set("Origin", "https://evil.example")
	badReq.Header.Set("Content-Type", "application/json")
	badResp, err := f.client.Do(badReq)
	if err != nil {
		t.Fatal(err)
	}
	badResp.Body.Close()
	if badResp.StatusCode != 403 {
		t.Fatalf("expected 403 for foreign origin guidance, got %d", badResp.StatusCode)
	}

	gDone := make(chan struct{})
	go func() {
		defer close(gDone)
		req := readFrame(t, c)
		if req.Method != "POST" || req.Path != "/api/v1/supervise/tasks/task-ro-1/guidance" {
			t.Errorf("unexpected guidance path: %s %s", req.Method, req.Path)
		}
		sendFrame(t, c, frame{
			Type: "response", ID: req.ID, Status: 202,
			Headers: map[string]string{"content-type": "application/json"},
			Body:    []byte(`{"accepted":true,"task_id":"task-ro-1"}`),
		})
	}()
	gReq, _ := http.NewRequest("POST", f.server.URL+"/supervise/api/guidance", strings.NewReader(`{"guidance_id":"g1","observed":"o","why_pivot":"w","next_step":"n","proof":"p"}`))
	gReq.AddCookie(cookie)
	gReq.Header.Set("Origin", f.server.URL)
	gReq.Header.Set("Content-Type", "application/json")
	gResp, err := f.client.Do(gReq)
	if err != nil {
		t.Fatal(err)
	}
	gResp.Body.Close()
	<-gDone
	if gResp.StatusCode != 202 {
		t.Fatalf("expected 202 for guidance, got %d", gResp.StatusCode)
	}
}

func TestSuperviseConnectivityProbeGeneratesFreshNonSensitiveHTML(t *testing.T) {
	f := newFixture(t)
	s1, h1, b1 := f.request(t, http.MethodGet, "/supervise/connectivity", "", "", "")
	if s1 != http.StatusOK {
		t.Fatalf("connectivity status 1: %d", s1)
	}
	if ct := h1.Get("Content-Type"); !strings.Contains(ct, "text/html") {
		t.Fatalf("unexpected content-type: %q", ct)
	}
	if reqID := h1.Get("X-Request-Id"); !strings.HasPrefix(reqID, "req-") {
		t.Fatalf("missing X-Request-Id: %q", reqID)
	}
	html1 := string(b1)
	for _, want := range []string{"Mika Supervise Connectivity", "CONN-", "req-", gatewayVersion, ">ok<"} {
		if !strings.Contains(html1, want) {
			t.Fatalf("missing %q in connectivity html", want)
		}
	}
	for _, forbidden := range []string{testOwner, "Bearer", "127.0.0.1", "task_id"} {
		if strings.Contains(html1, forbidden) {
			t.Fatalf("sensitive string %q leaked in connectivity page", forbidden)
		}
	}

	s2, h2, b2 := f.request(t, http.MethodGet, "/supervise/connectivity", "", "", "")
	if s2 != http.StatusOK {
		t.Fatalf("connectivity status 2: %d", s2)
	}
	if h1.Get("X-Request-Id") == h2.Get("X-Request-Id") || html1 == string(b2) {
		t.Fatalf("expected fresh random verification code and request_id per call")
	}

	postStatus, _, _ := f.request(t, http.MethodPost, "/supervise/connectivity", "", "", "")
	if postStatus != http.StatusMethodNotAllowed {
		t.Fatalf("expected 405 on POST /supervise/connectivity, got %d", postStatus)
	}
}

func TestSuperviseFullControlLoginActionsAndRevocation(t *testing.T) {
	f := newFixture(t)
	f.pair(t)
	c := f.connect(t)
	fullToken := "mika_full_control_token_xyz"

	// 1. Login probes /api/v1/control/overview and sets full-control session.
	loginDone := make(chan struct{})
	go func() {
		defer close(loginDone)
		req := readFrame(t, c)
		if req.Method != http.MethodGet || req.Path != "/api/v1/control/overview" || req.Headers["authorization"] != "Bearer "+fullToken {
			t.Errorf("unexpected full login probe: %s %s auth=%q", req.Method, req.Path, req.Headers["authorization"])
		}
		sendFrame(t, c, frame{
			Type: "response", ID: req.ID, Status: 200,
			Headers: map[string]string{"content-type": "application/json"},
			Body:    []byte(`{"api_version":2,"phone_connected":true}`),
		})
	}()
	form := url.Values{"token": {fullToken}}
	status, headers, body := f.request(t, "POST", "/supervise/login", "", form.Encode(), "application/x-www-form-urlencoded")
	<-loginDone
	if status != 200 || !strings.Contains(string(body), `"mode":"full"`) {
		t.Fatalf("full login failed: %d %s", status, body)
	}
	cookies := (&http.Response{Header: headers}).Cookies()
	if len(cookies) == 0 {
		t.Fatalf("missing session cookie")
	}
	cookie := cookies[0]

	// 2. Task action forwards safely to /api/v1/control/tasks/<id>/pause and strips Cookie/Origin.
	actDone := make(chan struct{})
	go func() {
		defer close(actDone)
		req := readFrame(t, c)
		if req.Method != "POST" || req.Path != "/api/v1/control/tasks/conv-1/pause" || req.Headers["origin"] != "" || req.Headers["cookie"] != "" {
			t.Errorf("unexpected task-action forward: %s %s hdr=%v", req.Method, req.Path, req.Headers)
		}
		sendFrame(t, c, frame{
			Type: "response", ID: req.ID, Status: 200,
			Headers: map[string]string{"content-type": "application/json"},
			Body:    []byte(`{"ok":true}`),
		})
	}()
	actReq, _ := http.NewRequest("POST", f.server.URL+"/supervise/api/task-action", strings.NewReader(`{"task_id":"conv-1","action":"pause","payload":{}}`))
	actReq.AddCookie(cookie)
	actReq.Header.Set("Origin", f.server.URL)
	actReq.Header.Set("Content-Type", "application/json")
	actResp, err := f.client.Do(actReq)
	if err != nil {
		t.Fatal(err)
	}
	actResp.Body.Close()
	<-actDone
	if actResp.StatusCode != 200 {
		t.Fatalf("expected 200 on task-action pause, got %d", actResp.StatusCode)
	}

	// Rejects unknown action without hitting phone
	badAct, _ := http.NewRequest("POST", f.server.URL+"/supervise/api/task-action", strings.NewReader(`{"task_id":"conv-1","action":"shell_exec"}`))
	badAct.AddCookie(cookie)
	badAct.Header.Set("Origin", f.server.URL)
	badAct.Header.Set("Content-Type", "application/json")
	badResp, err := f.client.Do(badAct)
	if err != nil {
		t.Fatal(err)
	}
	badResp.Body.Close()
	if badResp.StatusCode != 400 {
		t.Fatalf("expected 400 on invalid action, got %d", badResp.StatusCode)
	}

	// 3. Phone returning 401 immediately revokes gateway session.
	revDone := make(chan struct{})
	go func() {
		defer close(revDone)
		req := readFrame(t, c)
		sendFrame(t, c, frame{
			Type: "response", ID: req.ID, Status: 401,
			Headers: map[string]string{"content-type": "application/json"},
			Body:    []byte(`{"error":{"code":"invalid_token"}}`),
		})
	}()
	revReq, _ := http.NewRequest("GET", f.server.URL+"/supervise/api/overview", nil)
	revReq.AddCookie(cookie)
	revResp, err := f.client.Do(revReq)
	if err != nil {
		t.Fatal(err)
	}
	revResp.Body.Close()
	<-revDone
	if revResp.StatusCode != 401 {
		t.Fatalf("expected 401 on revoked token, got %d", revResp.StatusCode)
	}
	sessStatus, _, sessBody := requestWithCookie(t, f, "GET", "/supervise/session", cookie)
	if sessStatus != 200 || !strings.Contains(string(sessBody), `"connected":false`) {
		t.Fatalf("expected session cleared after 401, got %d %s", sessStatus, sessBody)
	}
}

func TestWorkflowRoutesRequireFullSessionAndForwardOnlyValidatedRequests(t *testing.T) {
	f := newFixture(t)
	token := "test-workflow-full-owner"
	scoped := f.g.superviseStore().open("scoped", "scoped", "task-1", "test", "test")
	full := f.g.superviseStore().open(token, "full", "", "test", "test")
	response := func(method, path, session, origin, body string) int {
		t.Helper()
		req, err := http.NewRequest(method, f.server.URL+path, strings.NewReader(body))
		if err != nil {
			t.Fatal(err)
		}
		if session != "" {
			req.AddCookie(&http.Cookie{Name: superviseCookie, Value: session})
		}
		if origin != "" {
			req.Header.Set("Origin", origin)
		}
		res, err := f.client.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer res.Body.Close()
		return res.StatusCode
	}
	for _, tc := range []struct {
		method, path, session, origin, body string
		want                                int
	}{
		{"GET", "/supervise/api/workflows", "", "", "", 401},
		{"GET", "/supervise/api/workflows", scoped, "", "", 403},
		{"POST", "/supervise/api/workflow", scoped, "", "{}", 403},
		{"POST", "/supervise/api/workflow", full, "https://other.example", "{}", 403},
		{"DELETE", "/supervise/api/workflow", full, "", "", 405},
		{"GET", "/supervise/api/workflow?id=foo&id=bar", full, "", "", 400},
		{"POST", "/supervise/api/workflow", full, "", "not json", 400},
		{"POST", "/supervise/api/workflow", full, "", strings.Repeat("x", 128<<10+1), 413},
	} {
		if status := response(tc.method, tc.path, tc.session, tc.origin, tc.body); status != tc.want {
			t.Errorf("%s %s = %d, want %d", tc.method, tc.path, status, tc.want)
		}
	}

	f.pair(t)
	c := f.connect(t)
	defer c.CloseNow()
	done := make(chan struct{})
	go func() {
		defer close(done)
		r := readFrame(t, c)
		if r.Method != "POST" || r.Path != "/api/v1/control/workflow" ||
			r.Headers["authorization"] != "Bearer "+token || r.Headers["origin"] != "" ||
			r.Headers["cookie"] != "" || string(r.Body) != "{}" {
			t.Errorf("unexpected forwarded workflow request: %#v", r)
		}
		sendFrame(t, c, frame{Type: "response", ID: r.ID, Status: 201, Body: []byte("{}")})
	}()
	if status := response("POST", "/supervise/api/workflow", full, f.server.URL, "{}"); status != 201 {
		t.Fatalf("expected forwarded response, got %d", status)
	}
	<-done
}

func TestPendingApprovalRequiresExactFullSameOriginConsoleRoute(t *testing.T) {
	f := newFixture(t)
	f.pair(t)
	c := f.connect(t)
	const owner = "test-full-owner"
	full := f.g.superviseStore().open(owner, "full", "", "test", "test")
	scoped := f.g.superviseStore().open("test-scoped-owner", "scoped", "task-1", "test", "test")
	request := func(action, session, origin, site string) *http.Response {
		t.Helper()
		payload := `{"pending_id":"00000000-0000-0000-0000-000000000001","run_id":"run-1","action_digest":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"`
		if action == "approval-decision" {
			payload += `,"decision":"cancel"`
		}
		req, err := http.NewRequest(http.MethodPost, f.server.URL+"/supervise/api/task-action", strings.NewReader(
			`{"task_id":"task-1","action":"`+action+`","payload":`+payload+`}}`))
		if err != nil {
			t.Fatal(err)
		}
		req.Header.Set("Origin", origin)
		req.Header.Set("Sec-Fetch-Site", site)
		req.Header.Set("Content-Type", "application/json")
		if session != "" {
			req.AddCookie(&http.Cookie{Name: superviseCookie, Value: session})
		}
		res, err := f.client.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		return res
	}
	for _, test := range []struct {
		session, origin, site string
		want                  int
	}{
		{"", f.server.URL, "same-origin", 401},
		{scoped, f.server.URL, "same-origin", 403},
		{full, "https://foreign.example", "cross-site", 403},
		{full, "", "same-origin", 403},
		{full, f.server.URL, "", 403},
	} {
		res := request("approval-decision", test.session, test.origin, test.site)
		res.Body.Close()
		if res.StatusCode != test.want {
			t.Errorf("status=%d, want %d for origin %q / site %q", res.StatusCode, test.want, test.origin, test.site)
		}
	}
	for _, action := range []string{"approval-preview", "approval-decision"} {
		rawStatus, _, _ := f.request(t, "POST", "/api/v1/control/tasks/task-1/"+action, owner, "{}", "application/json")
		if rawStatus != http.StatusNotFound {
			t.Fatalf("raw approval path returned %d without an authenticated browser session", rawStatus)
		}
		done := make(chan struct{})
		go func() {
			defer close(done)
			req := readFrame(t, c)
			if req.Path != "/api/v1/control/tasks/task-1/"+action || req.Method != http.MethodPost ||
				req.Headers["authorization"] != "Bearer "+owner || req.Headers["cookie"] != "" || req.Headers["origin"] != "" ||
				!strings.Contains(string(req.Body), `"run_id":"run-1"`) {
				t.Errorf("unexpected forwarded approval request: %s %s", req.Method, req.Path)
			}
			sendFrame(t, c, frame{
				Type: "response", ID: req.ID, Status: 200,
				Headers: map[string]string{"content-type": "application/json"},
				Body:    []byte(`{"ok":true}`),
			})
		}()
		res := request(action, full, f.server.URL, "same-origin")
		res.Body.Close()
		<-done
		if res.StatusCode != 200 || res.Header.Get("Cache-Control") != "no-store" {
			t.Errorf("unexpected browser approval response: status=%d cache=%q", res.StatusCode, res.Header.Get("Cache-Control"))
		}
	}
}
