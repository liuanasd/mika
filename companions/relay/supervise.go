package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"html/template"
	"io"
	"log"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

// The supervision console keeps each authorized token in gateway memory only.
// It supports both full-control sessions (mode="full") and legacy single-task scoped sessions (mode="scoped").
type superviseSession struct {
	token          string
	mode           string
	taskID         string
	supervisorID   string
	supervisorName string
	created        time.Time
	seen           time.Time
}

const (
	superviseCookie      = "mika_supervise"
	superviseIdle        = 7 * 24 * time.Hour
	superviseMax         = 14 * 24 * time.Hour
	superviseMaxSessions = 16
)

type superviseStore struct {
	mu       sync.Mutex
	sessions map[string]*superviseSession
	now      func() time.Time
}

func newSuperviseStore() *superviseStore {
	return &superviseStore{sessions: map[string]*superviseSession{}, now: time.Now}
}

func (s *superviseStore) open(token, mode, taskID, supervisorID, supervisorName string) string {
	id := secret()
	s.mu.Lock()
	defer s.mu.Unlock()
	now := s.now()
	s.cleanupLocked(now)
	if len(s.sessions) >= superviseMaxSessions {
		var oldest string
		var at time.Time
		for k, sess := range s.sessions {
			if oldest == "" || sess.seen.Before(at) {
				oldest, at = k, sess.seen
			}
		}
		delete(s.sessions, oldest)
	}
	s.sessions[id] = &superviseSession{
		token:          token,
		mode:           mode,
		taskID:         taskID,
		supervisorID:   supervisorID,
		supervisorName: supervisorName,
		created:        now,
		seen:           now,
	}
	return id
}

func (s *superviseStore) lookup(id string) (*superviseSession, bool) {
	if id == "" {
		return nil, false
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	now := s.now()
	s.cleanupLocked(now)
	sess := s.sessions[id]
	if sess == nil {
		return nil, false
	}
	sess.seen = now
	copySess := *sess
	return &copySess, true
}

func (s *superviseStore) close(id string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.sessions, id)
}

func (s *superviseStore) cleanupLocked(now time.Time) {
	for k, sess := range s.sessions {
		if now.Sub(sess.seen) > superviseIdle || now.Sub(sess.created) > superviseMax {
			delete(s.sessions, k)
		}
	}
}

func (g *gateway) superviseStore() *superviseStore {
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.supervise == nil {
		g.supervise = newSuperviseStore()
	}
	return g.supervise
}

var connectivityTmpl = template.Must(template.New("connectivity").Parse(`<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Mika Supervise Connectivity</title>
<link rel="stylesheet" href="/console.css">
</head>
<body>
<main class="login">
  <section class="login-card" aria-labelledby="conn-title">
    <div class="brand"><span class="mark">OK</span><h1 id="conn-title">Mika Supervise Connectivity</h1></div>
    <p class="lead">此页面仅用于外部浏览器与 AI 监督端验证 HTTPS 网关连通性，不包含任何任务、令牌、设备或内网敏感信息。</p>
    <dl>
      <dt class="label">一次性验证编号 (verification_code)</dt>
      <dd id="verification-code">{{.Code}}</dd>
      <dt class="label">页面请求编号 (request_id)</dt>
      <dd id="request-id">{{.RequestID}}</dd>
      <dt class="label">当前 UTC 时间 (utc_time)</dt>
      <dd id="utc-time">{{.UTCTime}}</dd>
      <dt class="label">服务版本 (service_version)</dt>
      <dd id="service-version">{{.Version}}</dd>
      <dt class="label">网关健康状态 (gateway_health)</dt>
      <dd id="gateway-health">{{.Health}}</dd>
    </dl>
    <p class="note">下一步：如需进入远程 AI 控制台，请打开 <a href="/supervise">/supervise</a> 并由机主完成令牌登录。</p>
  </section>
</main>
</body>
</html>
`))

func randomHexUpper(nBytes int) string {
	b := make([]byte, nBytes)
	if _, err := rand.Read(b); err != nil {
		panic("secure random unavailable")
	}
	return strings.ToUpper(hex.EncodeToString(b))
}

func validControlID(s string) bool {
	if s == "" || len(s) > 120 {
		return false
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		ok := (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_'
		if !ok {
			return false
		}
	}
	return true
}

func (g *gateway) superviseConnectivity(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		w.Header().Set("Allow", http.MethodGet)
		failure(w, 405, "method_not_allowed")
		return
	}
	if g.limited(r, "connectivity", 60) {
		w.Header().Set("Retry-After", "60")
		failure(w, 429, "rate_limited")
		return
	}
	code := "CONN-" + randomHexUpper(6)
	reqID := "req-" + strings.ToLower(randomHexUpper(6))
	utc := g.now().UTC().Format(time.RFC3339)
	var buf bytes.Buffer
	err := connectivityTmpl.Execute(&buf, map[string]string{
		"Code":      code,
		"RequestID": reqID,
		"UTCTime":   utc,
		"Version":   gatewayVersion,
		"Health":    "ok",
	})
	if err != nil {
		failure(w, 500, "page_unavailable")
		return
	}
	log.Printf("supervise_connectivity request_id=%s verification_code=%s utc=%s client=%s", reqID, code, utc, g.client(r))
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("X-Request-Id", reqID)
	_, _ = w.Write(buf.Bytes())
}

func (g *gateway) supervisePage(w http.ResponseWriter, r *http.Request) {
	if r.Method != "GET" {
		failure(w, 405, "method_not_allowed")
		return
	}
	b, err := webFiles.ReadFile("web/supervise.html")
	if err != nil {
		failure(w, 404, "not_found")
		return
	}
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	_, _ = w.Write(b)
}

func (g *gateway) superviseSessionEndpoint(w http.ResponseWriter, r *http.Request) {
	if r.Method != "GET" {
		failure(w, 405, "method_not_allowed")
		return
	}
	resp := map[string]any{"connected": false}
	if c, err := r.Cookie(superviseCookie); err == nil {
		if sess, ok := g.superviseStore().lookup(c.Value); ok {
			resp["connected"] = true
			resp["mode"] = sess.mode
			if sess.taskID != "" {
				resp["task_id"] = sess.taskID
			}
			resp["supervisor_id"] = sess.supervisorID
			resp["supervisor_name"] = sess.supervisorName
		}
	}
	writeJSON(w, 200, resp)
}

type superviseAuthResponse struct {
	headers http.Header
	status  int
	body    bytes.Buffer
}

func (r *superviseAuthResponse) Header() http.Header    { return r.headers }
func (r *superviseAuthResponse) WriteHeader(status int) { r.status = status }
func (r *superviseAuthResponse) Write(p []byte) (int, error) {
	if r.body.Len() < 64_000 {
		remain := 64_000 - r.body.Len()
		if len(p) > remain {
			p = p[:remain]
		}
		_, _ = r.body.Write(p)
	}
	return len(p), nil
}

func (g *gateway) probePhoneAuth(r *http.Request, path, token string) superviseAuthResponse {
	ctx, cancel := context.WithTimeout(r.Context(), 10*time.Second)
	defer cancel()
	probe := r.Clone(ctx)
	probe.Method = http.MethodGet
	probe.URL.Path, probe.URL.RawPath, probe.URL.RawQuery = path, "", ""
	probe.Body = http.NoBody
	probe.Header = http.Header{"Authorization": {"Bearer " + token}, "Accept": {"application/json"}}
	if forwarded := r.Header.Values("X-Forwarded-For"); len(forwarded) != 0 {
		probe.Header["X-Forwarded-For"] = forwarded
	}
	result := superviseAuthResponse{headers: make(http.Header)}
	g.proxy(&result, probe)
	return result
}

func (g *gateway) superviseLogin(w http.ResponseWriter, r *http.Request) {
	if r.Method != "POST" {
		failure(w, 405, "method_not_allowed")
		return
	}
	if o := r.Header.Get("Origin"); o != "" && o != g.originForHost(r.Host) {
		failure(w, 403, "invalid_origin")
		return
	}
	if g.limited(r, "supervise", 10) {
		w.Header().Set("Retry-After", "60")
		failure(w, 429, "rate_limited")
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, 4096)
	if err := r.ParseForm(); err != nil {
		failure(w, 400, "invalid_request")
		return
	}
	token := strings.TrimSpace(r.PostForm.Get("token"))
	if token == "" || len(token) > 512 || strings.ContainsAny(token, "\r\n") {
		failure(w, 400, "invalid_token")
		return
	}

	// 1. Prefer full-control phone token (/api/v1/control/overview), unless token explicitly starts with scoped sup_.
	if !strings.HasPrefix(token, "sup_") {
		res := g.probePhoneAuth(r, "/api/v1/control/overview", token)
		switch res.status {
		case http.StatusOK:
			id := g.superviseStore().open(token, "full", "", "dot_remote", "Dot Remote")
			http.SetCookie(w, &http.Cookie{
				Name: superviseCookie, Value: id, Path: "/supervise", HttpOnly: true,
				Secure: strings.HasPrefix(g.base, "https://"), SameSite: http.SameSiteStrictMode,
				MaxAge: int(superviseIdle.Seconds()),
			})
			writeJSON(w, 200, map[string]any{
				"connected":       true,
				"mode":            "full",
				"supervisor_id":   "dot_remote",
				"supervisor_name": "Dot Remote",
			})
			return
		case http.StatusTooManyRequests:
			if retry := res.headers.Get("Retry-After"); retry != "" {
				w.Header().Set("Retry-After", retry)
			}
			failure(w, http.StatusTooManyRequests, "rate_limited")
			return
		case http.StatusUnauthorized, http.StatusForbidden:
			// Continue to check legacy scoped supervision token just in case, or reject below.
		case http.StatusNotFound:
			// Older phone build without /api/v1/control yet; fall through cleanly.
		default:
			failure(w, http.StatusServiceUnavailable, "device_unavailable")
			return
		}
	}

	// 2. Fallback: single-task scoped supervision token (/api/v1/supervise/session)
	result := g.probePhoneAuth(r, "/api/v1/supervise/session", token)
	switch result.status {
	case http.StatusOK:
	case http.StatusUnauthorized, http.StatusForbidden:
		failure(w, http.StatusUnauthorized, "invalid_token")
		return
	case http.StatusTooManyRequests:
		if retry := result.headers.Get("Retry-After"); retry != "" {
			w.Header().Set("Retry-After", retry)
		}
		failure(w, http.StatusTooManyRequests, "rate_limited")
		return
	default:
		failure(w, http.StatusServiceUnavailable, "device_unavailable")
		return
	}
	var payload struct {
		Authorized     bool   `json:"authorized"`
		TaskID         string `json:"task_id"`
		SupervisorID   string `json:"supervisor_id"`
		SupervisorName string `json:"supervisor_name"`
	}
	if err := json.Unmarshal(result.body.Bytes(), &payload); err != nil || !payload.Authorized || strings.TrimSpace(payload.TaskID) == "" {
		failure(w, http.StatusBadGateway, "invalid_session_response")
		return
	}
	id := g.superviseStore().open(token, "scoped", payload.TaskID, payload.SupervisorID, payload.SupervisorName)
	http.SetCookie(w, &http.Cookie{
		Name: superviseCookie, Value: id, Path: "/supervise", HttpOnly: true,
		Secure: strings.HasPrefix(g.base, "https://"), SameSite: http.SameSiteStrictMode,
		MaxAge: int(superviseIdle.Seconds()),
	})
	writeJSON(w, 200, map[string]any{
		"connected":       true,
		"mode":            "scoped",
		"task_id":         payload.TaskID,
		"supervisor_id":   payload.SupervisorID,
		"supervisor_name": payload.SupervisorName,
	})
}

func (g *gateway) superviseLogout(w http.ResponseWriter, r *http.Request) {
	if r.Method != "POST" {
		failure(w, 405, "method_not_allowed")
		return
	}
	if o := r.Header.Get("Origin"); o != "" && o != g.originForHost(r.Host) {
		failure(w, 403, "invalid_origin")
		return
	}
	if c, err := r.Cookie(superviseCookie); err == nil {
		g.superviseStore().close(c.Value)
	}
	http.SetCookie(w, &http.Cookie{
		Name: superviseCookie, Value: "", Path: "/supervise", HttpOnly: true,
		Secure: strings.HasPrefix(g.base, "https://"), SameSite: http.SameSiteStrictMode, MaxAge: -1,
	})
	writeJSON(w, 200, map[string]bool{"connected": false})
}

func (g *gateway) superviseProxy(w http.ResponseWriter, r *http.Request) {
	c, err := r.Cookie(superviseCookie)
	if err != nil {
		failure(w, 401, "not_connected")
		return
	}
	sess, ok := g.superviseStore().lookup(c.Value)
	if !ok {
		failure(w, 401, "not_connected")
		return
	}
	if r.Method == http.MethodPost {
		if o := r.Header.Get("Origin"); o != "" && o != g.originForHost(r.Host) {
			failure(w, 403, "invalid_origin")
			return
		}
	}

	var targetMethod, targetPath, targetQuery string
	var forwardBody []byte

	if sess.mode != "full" {
		// Legacy single-task scoped token strictly pinned to sess.taskID
		switch r.URL.Path {
		case "/supervise/api/task":
			targetMethod, targetPath = http.MethodGet, "/api/v1/supervise/tasks/"+url.PathEscape(sess.taskID)
		case "/supervise/api/plan":
			targetMethod, targetPath = http.MethodPost, "/api/v1/supervise/tasks/"+url.PathEscape(sess.taskID)+"/plan"
		case "/supervise/api/guidance":
			targetMethod, targetPath = http.MethodPost, "/api/v1/supervise/tasks/"+url.PathEscape(sess.taskID)+"/guidance"
		default:
			failure(w, 403, "scoped_mode_only")
			return
		}
	} else {
		switch r.URL.Path {
		case "/supervise/api/overview":
			targetMethod, targetPath = http.MethodGet, "/api/v1/control/overview"
			if since := r.URL.Query().Get("since_seq"); since != "" && validControlID(since) {
				targetQuery = "since_seq=" + url.QueryEscape(since)
			}
		case "/supervise/api/conversations":
			if r.Method == http.MethodGet {
				targetMethod, targetPath = http.MethodGet, "/api/v1/control/conversations"
			} else {
				targetMethod, targetPath = http.MethodPost, "/api/v1/control/conversations"
			}
		case "/supervise/api/conversation":
			id := r.URL.Query().Get("id")
			if !validControlID(id) {
				failure(w, 400, "invalid_conversation_id")
				return
			}
			targetMethod, targetPath = http.MethodGet, "/api/v1/control/conversations/"+url.PathEscape(id)
		case "/supervise/api/tasks":
			targetMethod, targetPath = http.MethodPost, "/api/v1/control/tasks"
		case "/supervise/api/task":
			id := r.URL.Query().Get("id")
			if !validControlID(id) {
				failure(w, 400, "invalid_task_id")
				return
			}
			targetMethod, targetPath = http.MethodGet, "/api/v1/control/tasks/"+url.PathEscape(id)
			if since := r.URL.Query().Get("since_seq"); since != "" && validControlID(since) {
				targetQuery = "since_seq=" + url.QueryEscape(since)
			}
		case "/supervise/api/plan":
			id := r.URL.Query().Get("id")
			if !validControlID(id) {
				failure(w, 400, "invalid_task_id")
				return
			}
			targetMethod, targetPath = http.MethodPost, "/api/v1/control/tasks/"+url.PathEscape(id)+"/plan"
		case "/supervise/api/guidance":
			id := r.URL.Query().Get("id")
			if !validControlID(id) {
				failure(w, 400, "invalid_task_id")
				return
			}
			targetMethod, targetPath = http.MethodPost, "/api/v1/control/tasks/"+url.PathEscape(id)+"/steer"
		case "/supervise/api/task-action":
			if r.Method != http.MethodPost {
				w.Header().Set("Allow", http.MethodPost)
				failure(w, 405, "method_not_allowed")
				return
			}
			raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 64<<10))
			if err != nil {
				failure(w, 413, "body_too_large")
				return
			}
			var reqObj struct {
				TaskID  string          `json:"task_id"`
				Action  string          `json:"action"`
				Payload json.RawMessage `json:"payload"`
			}
			if json.Unmarshal(raw, &reqObj) != nil || !validControlID(reqObj.TaskID) {
				failure(w, 400, "invalid_request")
				return
			}
			switch reqObj.Action {
			case "approval-preview", "approval-decision":
				// A verified full-control browser session must explicitly initiate each review.
				if r.Header.Get("Origin") != g.originForHost(r.Host) || r.Header.Get("Sec-Fetch-Site") != "same-origin" {
					failure(w, 403, "invalid_origin")
					return
				}
			case "steer", "plan", "pause", "resume", "cancel", "restart", "answer", "accept":
			default:
				failure(w, 400, "invalid_action")
				return
			}
			targetMethod = http.MethodPost
			targetPath = "/api/v1/control/tasks/" + url.PathEscape(reqObj.TaskID) + "/" + reqObj.Action
			if len(reqObj.Payload) > 0 && string(reqObj.Payload) != "null" {
				forwardBody = reqObj.Payload
			} else {
				forwardBody = []byte("{}")
			}
		case "/supervise/api/model":
			targetMethod, targetPath = http.MethodPost, "/api/v1/control/model"
		case "/supervise/api/global":
			if r.Method != http.MethodPost {
				failure(w, 405, "method_not_allowed")
				return
			}
			raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 4096))
			if err != nil {
				failure(w, 413, "body_too_large")
				return
			}
			var reqObj struct {
				Action string `json:"action"`
			}
			if json.Unmarshal(raw, &reqObj) != nil || (reqObj.Action != "pause" && reqObj.Action != "resume") {
				failure(w, 400, "invalid_action")
				return
			}
			targetMethod, targetPath = http.MethodPost, "/api/v1/control/global/"+reqObj.Action
			forwardBody = []byte("{}")
		case "/supervise/api/workflows":
			targetMethod, targetPath = http.MethodGet, "/api/v1/control/workflows"
		case "/supervise/api/workflow":
			targetPath = "/api/v1/control/workflow"
			switch r.Method {
			case http.MethodGet:
				values, err := url.ParseQuery(r.URL.RawQuery)
				if err != nil || len(values) != 1 || len(values["id"]) != 1 || !validControlID(values.Get("id")) {
					failure(w, 400, "invalid_workflow_id")
					return
				}
				targetMethod, targetQuery = http.MethodGet, "id="+url.QueryEscape(values.Get("id"))
			case http.MethodPost:
				if r.URL.RawQuery != "" {
					failure(w, 400, "invalid_workflow_query")
					return
				}
				raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 128<<10))
				if err != nil {
					failure(w, 413, "body_too_large")
					return
				}
				if !json.Valid(raw) {
					failure(w, 400, "invalid_json")
					return
				}
				targetMethod, forwardBody = http.MethodPost, raw
			default:
				w.Header().Set("Allow", "GET, POST")
				failure(w, 405, "method_not_allowed")
				return
			}
		case "/supervise/api/tools":
			if r.Method == http.MethodGet {
				targetMethod, targetPath = http.MethodGet, "/api/v1/control/tools"
			} else {
				targetMethod, targetPath = http.MethodPost, "/api/v1/control/tools"
			}
		default:
			failure(w, 404, "not_found")
			return
		}
	}

	if r.Method != targetMethod {
		w.Header().Set("Allow", targetMethod)
		failure(w, 405, "method_not_allowed")
		return
	}

	next := r.Clone(r.Context())
	next.Method = targetMethod
	next.URL.Path = targetPath
	next.URL.RawPath = ""
	next.URL.RawQuery = targetQuery
	if forwardBody != nil {
		next.Body = io.NopCloser(bytes.NewReader(forwardBody))
		next.ContentLength = int64(len(forwardBody))
		next.Header.Set("Content-Type", "application/json")
	}
	next.Header.Del("Cookie")
	next.Header.Del("Origin")
	next.Header.Set("Authorization", "Bearer "+sess.token)
	next.Header.Set("Accept", "application/json")

	rec := &statusAwareWriter{header: make(http.Header)}
	g.proxy(rec, next)
	// If the phone turned OFF remote control or revoked tokens, invalidate the gateway session immediately.
	if rec.status == http.StatusUnauthorized {
		g.superviseStore().close(c.Value)
		http.SetCookie(w, &http.Cookie{
			Name: superviseCookie, Value: "", Path: "/supervise", HttpOnly: true,
			Secure: strings.HasPrefix(g.base, "https://"), SameSite: http.SameSiteStrictMode, MaxAge: -1,
		})
	}
	for k, vs := range rec.header {
		for _, v := range vs {
			w.Header().Add(k, v)
		}
	}
	if rec.status == 0 {
		rec.status = http.StatusOK
	}
	w.WriteHeader(rec.status)
	_, _ = w.Write(rec.body.Bytes())
}

type statusAwareWriter struct {
	header http.Header
	status int
	body   bytes.Buffer
}

func (s *statusAwareWriter) Header() http.Header         { return s.header }
func (s *statusAwareWriter) WriteHeader(code int)        { s.status = code }
func (s *statusAwareWriter) Write(p []byte) (int, error) { return s.body.Write(p) }
