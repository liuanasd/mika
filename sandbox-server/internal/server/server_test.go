package server

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"

	sbfs "github.com/liuanasd/mika/sandbox-server/internal/fs"
	"github.com/liuanasd/mika/sandbox-server/internal/runtime"
)

type fakeRuntime struct {
	wsRoot string
	mu     sync.Mutex
	tasks  map[string]runtime.TaskSnapshot
	killed map[string]bool
	resets int
}

func newFakeRuntime(t *testing.T) *fakeRuntime {
	t.Helper()
	return &fakeRuntime{
		wsRoot: t.TempDir(),
		tasks:  make(map[string]runtime.TaskSnapshot),
		killed: make(map[string]bool),
	}
}

func (f *fakeRuntime) Health(ctx context.Context) (runtime.HealthInfo, error) {
	return runtime.HealthInfo{
		OK:                  true,
		Status:              "ready",
		IsolationMode:       "gvisor",
		FreeMemMB:           1400,
		TotalMemMB:          2048,
		MemLimit:            "768m",
		PidsLimit:           128,
		ActiveContainers:    1,
		PreinstalledTools:   append([]string(nil), runtime.PreinstalledToolsSummary...),
		NetIsolatedBridge:   runtime.SandboxNetworkName,
		WorkspaceFSHardened: true,
	}, nil
}

func (f *fakeRuntime) Exec(ctx context.Context, req runtime.ExecRequest) (runtime.TaskSnapshot, bool, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if req.Command == "sleep_async" {
		snap := runtime.TaskSnapshot{
			OK:        false,
			TaskID:    "t-async-1",
			SessionID: "default",
			Status:    "running",
			ExitCode:  -1,
		}
		f.tasks[snap.TaskID] = snap
		return snap, true, nil
	}
	if req.Command == "timeout_cmd" {
		snap := runtime.TaskSnapshot{
			OK:         false,
			TaskID:     "t-timeout-1",
			SessionID:  "default",
			Status:     "timed_out",
			ExitCode:   124,
			TimedOut:   true,
			DurationMs: int64(req.TimeoutSec) * 1000,
			Error:      "command timed out",
		}
		f.tasks[snap.TaskID] = snap
		return snap, false, nil
	}
	snap := runtime.TaskSnapshot{
		OK:         true,
		TaskID:     "t-sync-1",
		SessionID:  req.SessionID,
		Status:     "completed",
		Stdout:     "ok\n",
		ExitCode:   0,
		DurationMs: 12,
	}
	f.tasks[snap.TaskID] = snap
	return snap, false, nil
}

func (f *fakeRuntime) GetTask(taskID string) (runtime.TaskSnapshot, bool) {
	f.mu.Lock()
	defer f.mu.Unlock()
	snap, ok := f.tasks[taskID]
	return snap, ok
}

func (f *fakeRuntime) KillTask(ctx context.Context, taskID string) (runtime.TaskSnapshot, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	snap, ok := f.tasks[taskID]
	if !ok {
		return runtime.TaskSnapshot{}, runtime.ErrTaskNotFound
	}
	f.killed[taskID] = true
	snap.Status = "killed"
	snap.OK = false
	snap.ExitCode = 137
	snap.Error = "task killed"
	f.tasks[taskID] = snap
	return snap, nil
}

func (f *fakeRuntime) WriteFile(sessionID, relPath string, data []byte) (string, error) {
	sid, err := sbfs.SanitizeSessionID(sessionID)
	if err != nil {
		return "", err
	}
	dir := filepath.Join(f.wsRoot, sid)
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return "", err
	}
	return sbfs.WriteFile(dir, relPath, data)
}

func (f *fakeRuntime) ReadFile(sessionID, relPath string) ([]byte, error) {
	sid, err := sbfs.SanitizeSessionID(sessionID)
	if err != nil {
		return nil, err
	}
	dir := filepath.Join(f.wsRoot, sid)
	return sbfs.ReadFile(dir, relPath)
}

func (f *fakeRuntime) Reset(ctx context.Context, sessionID string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.resets++
	return nil
}

func (f *fakeRuntime) Close() {}

func doReq(t *testing.T, h http.Handler, method, target, token string, body any) *httptest.ResponseRecorder {
	t.Helper()
	var buf bytes.Buffer
	if body != nil {
		if err := json.NewEncoder(&buf).Encode(body); err != nil {
			t.Fatal(err)
		}
	}
	req := httptest.NewRequest(method, target, &buf)
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	return rec
}

func TestServerSecurityAndEndpoints(t *testing.T) {
	const tok = "test-bearer-xyz"
	rt := newFakeRuntime(t)
	h := NewHandler(tok, rt)

	// 1. Auth required
	if rec := doReq(t, h, http.MethodGet, "/health", "", nil); rec.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 without token, got %d", rec.Code)
	}

	// 2. Health ok
	rec := doReq(t, h, http.MethodGet, "/health", tok, nil)
	if rec.Code != http.StatusOK {
		t.Fatalf("health failed: %d %s", rec.Code, rec.Body.String())
	}
	var health runtime.HealthInfo
	if err := json.Unmarshal(rec.Body.Bytes(), &health); err != nil {
		t.Fatal(err)
	}
	var wire map[string]json.RawMessage
	if err := json.Unmarshal(rec.Body.Bytes(), &wire); err != nil || string(wire["workspace_fs_hardened"]) != "true" {
		t.Fatalf("missing hardened filesystem capability: %s", rec.Body.String())
	}
	if !health.WorkspaceFSHardened || health.IsolationMode != "gvisor" || !health.OK || len(health.PreinstalledTools) == 0 || health.NetIsolatedBridge != runtime.SandboxNetworkName {
		t.Fatalf("unexpected health: %+v", health)
	}

	// 3. Path traversal blocked on upload & download
	badUp := doReq(t, h, http.MethodPost, "/files/upload", tok, map[string]any{
		"session_id":   "s1",
		"path":         "../../etc/shadow",
		"content_text": "nope",
	})
	if badUp.Code != http.StatusForbidden {
		t.Fatalf("expected 403 for traversal upload, got %d", badUp.Code)
	}
	badDown := doReq(t, h, http.MethodGet, "/files/download?session_id=s1&path=../secret", tok, nil)
	if badDown.Code != http.StatusForbidden {
		t.Fatalf("expected 403 for traversal download, got %d", badDown.Code)
	}

	// 4. Upload + Download roundtrip
	up := doReq(t, h, http.MethodPost, "/files/upload", tok, map[string]any{
		"session_id":     "s1",
		"path":           "app/main.py",
		"content_base64": base64.StdEncoding.EncodeToString([]byte("print(42)")),
	})
	if up.Code != http.StatusOK {
		t.Fatalf("upload failed: %d %s", up.Code, up.Body.String())
	}
	down := doReq(t, h, http.MethodGet, "/files/download?session_id=s1&path=app/main.py", tok, nil)
	if down.Code != http.StatusOK {
		t.Fatalf("download failed: %d %s", down.Code, down.Body.String())
	}
	var dl map[string]any
	_ = json.Unmarshal(down.Body.Bytes(), &dl)
	raw, _ := base64.StdEncoding.DecodeString(dl["content_base64"].(string))
	if string(raw) != "print(42)" {
		t.Fatalf("unexpected downloaded file content: %q", string(raw))
	}

	// 5. Async exec + poll + kill
	asyncRec := doReq(t, h, http.MethodPost, "/exec", tok, map[string]any{
		"session_id": "s1",
		"command":    "sleep_async",
	})
	if asyncRec.Code != http.StatusAccepted {
		t.Fatalf("expected 202 for async exec, got %d", asyncRec.Code)
	}
	pollRec := doReq(t, h, http.MethodGet, "/tasks/t-async-1", tok, nil)
	if pollRec.Code != http.StatusOK {
		t.Fatalf("expected 200 on poll, got %d", pollRec.Code)
	}
	killRec := doReq(t, h, http.MethodPost, "/tasks/t-async-1/kill", tok, nil)
	if killRec.Code != http.StatusOK {
		t.Fatalf("expected 200 on kill, got %d", killRec.Code)
	}
	var killedSnap runtime.TaskSnapshot
	_ = json.Unmarshal(killRec.Body.Bytes(), &killedSnap)
	if killedSnap.Status != "killed" {
		t.Fatalf("expected killed status, got %s", killedSnap.Status)
	}

	// 6. Timeout propagation & Reset
	toRec := doReq(t, h, http.MethodPost, "/exec", tok, map[string]any{
		"session_id":  "s1",
		"command":     "timeout_cmd",
		"timeout_sec": 5,
		"sync":        true,
	})
	if toRec.Code != http.StatusOK {
		t.Fatalf("expected 200 on timed_out sync result, got %d", toRec.Code)
	}
	var toSnap runtime.TaskSnapshot
	_ = json.Unmarshal(toRec.Body.Bytes(), &toSnap)
	if !toSnap.TimedOut || toSnap.ExitCode != 124 {
		t.Fatalf("unexpected timeout snapshot: %+v", toSnap)
	}

	resetRec := doReq(t, h, http.MethodPost, "/sandbox/reset", tok, map[string]any{"session_id": "s1"})
	if resetRec.Code != http.StatusOK || rt.resets != 1 {
		t.Fatalf("reset failed: code=%d resets=%d", resetRec.Code, rt.resets)
	}
	_ = time.Millisecond
}
