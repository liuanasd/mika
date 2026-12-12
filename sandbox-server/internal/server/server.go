package server

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
	"strings"

	"github.com/liuanasd/mika/sandbox-server/internal/auth"
	sbfs "github.com/liuanasd/mika/sandbox-server/internal/fs"
	"github.com/liuanasd/mika/sandbox-server/internal/runtime"
)

const maxJSONBodyBytes = 28 * 1024 * 1024 // accommodates 20 MiB base64 file payloads

type uploadRequest struct {
	SessionID     string          `json:"session_id"`
	Path          string          `json:"path"`
	CreateOnly    json.RawMessage `json:"create_only_path"`
	ContentBase64 string          `json:"content_base64"`
	ContentText   string          `json:"content_text"`
}

// A destructive reset has no implicit default. Read one object with one exact
// field and consume EOF; ordinary struct decoding accepts duplicates and nulls.
func resetSession(w http.ResponseWriter, r *http.Request) (string, error) {
	if r.Body == nil {
		return "", sbfs.ErrInvalidSession
	}
	defer r.Body.Close()
	d := json.NewDecoder(http.MaxBytesReader(w, r.Body, 64*1024))
	if t, err := d.Token(); err != nil || t != json.Delim('{') {
		return "", sbfs.ErrInvalidSession
	}
	if key, err := d.Token(); err != nil || key != "session_id" {
		return "", sbfs.ErrInvalidSession
	}
	var sid string
	if err := d.Decode(&sid); err != nil {
		return "", sbfs.ErrInvalidSession
	}
	if t, err := d.Token(); err != nil || t != json.Delim('}') {
		return "", sbfs.ErrInvalidSession
	}
	if _, err := d.Token(); err != io.EOF {
		return "", sbfs.ErrInvalidSession
	}
	return sbfs.ResetSessionID(sid)
}

func NewHandler(token string, rt runtime.SandboxRuntime) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, r *http.Request) {
		info, err := rt.Health(r.Context())
		if err != nil {
			writeJSON(w, http.StatusServiceUnavailable, map[string]any{
				"ok":             false,
				"status":         info.Status,
				"isolation_mode": info.IsolationMode,
				"error":          err.Error(),
			})
			return
		}
		writeJSON(w, http.StatusOK, info)
	})

	mux.HandleFunc("POST /exec", func(w http.ResponseWriter, r *http.Request) {
		var req runtime.ExecRequest
		if err := decodeJSON(w, r, &req); err != nil {
			writeErr(w, http.StatusBadRequest, err.Error())
			return
		}
		if strings.TrimSpace(req.Command) == "" {
			writeErr(w, http.StatusBadRequest, "command is required")
			return
		}
		snap, running, err := rt.Exec(r.Context(), req)
		if err != nil {
			code := http.StatusInternalServerError
			if errors.Is(err, sbfs.ErrInvalidSession) || errors.Is(err, runtime.ErrEmptyCommand) {
				code = http.StatusBadRequest
			}
			writeErr(w, code, err.Error())
			return
		}
		if running {
			writeJSON(w, http.StatusAccepted, snap)
			return
		}
		writeJSON(w, http.StatusOK, snap)
	})

	mux.HandleFunc("GET /tasks/{task_id}", func(w http.ResponseWriter, r *http.Request) {
		taskID := strings.TrimSpace(r.PathValue("task_id"))
		if taskID == "" {
			writeErr(w, http.StatusBadRequest, "task_id is required")
			return
		}
		snap, ok := rt.GetTask(taskID)
		if !ok {
			writeErr(w, http.StatusNotFound, "task not found")
			return
		}
		writeJSON(w, http.StatusOK, snap)
	})

	mux.HandleFunc("POST /tasks/{task_id}/kill", func(w http.ResponseWriter, r *http.Request) {
		taskID := strings.TrimSpace(r.PathValue("task_id"))
		if taskID == "" {
			writeErr(w, http.StatusBadRequest, "task_id is required")
			return
		}
		snap, err := rt.KillTask(r.Context(), taskID)
		if err != nil {
			if errors.Is(err, runtime.ErrTaskNotFound) {
				writeErr(w, http.StatusNotFound, err.Error())
				return
			}
			writeErr(w, http.StatusInternalServerError, err.Error())
			return
		}
		if snap.Status == "kill_requested" {
			writeJSON(w, http.StatusAccepted, snap)
			return
		}
		writeJSON(w, http.StatusOK, snap)
	})

	mux.HandleFunc("POST /files/upload", func(w http.ResponseWriter, r *http.Request) {
		var req uploadRequest
		if err := decodeJSON(w, r, &req); err != nil {
			writeErr(w, http.StatusBadRequest, err.Error())
			return
		}
		var data []byte
		var err error
		if req.ContentBase64 != "" {
			data, err = base64.StdEncoding.DecodeString(req.ContentBase64)
			if err != nil {
				writeErr(w, http.StatusBadRequest, "invalid base64 payload")
				return
			}
		} else {
			data = []byte(req.ContentText)
		}
		// Use a distinct field, never a modifier on "path": an older daemon
		// must reject the missing path rather than overwrite a concurrently
		// created file. An unavailable no-replace operation is a hard failure.
		if req.CreateOnly != nil {
			var path string
			if err := json.Unmarshal(req.CreateOnly, &path); err != nil || path == "" {
				writeErr(w, http.StatusBadRequest, "invalid conditional path")
				return
			}
			creator, supported := rt.(interface {
				CreateFile(string, string, []byte) (string, error)
			})
			if _, err := sbfs.ResetSessionID(req.SessionID); err != nil || req.Path != "" || !supported {
				writeErr(w, http.StatusBadRequest, "invalid conditional create")
				return
			}
			rel, err := creator.CreateFile(req.SessionID, path, data)
			if errors.Is(err, os.ErrExist) {
				writeErr(w, http.StatusConflict, "file already exists")
				return
			}
			if err != nil {
				writeFSErr(w, err)
				return
			}
			writeJSON(w, http.StatusOK, map[string]any{
				"ok": true, "created": true, "path": "/workspace/" + rel, "size": len(data),
			})
			return
		}
		rel, err := rt.WriteFile(req.SessionID, req.Path, data)
		if err != nil {
			writeFSErr(w, err)
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{
			"ok":   true,
			"path": "/workspace/" + rel,
			"size": len(data),
		})
	})

	mux.HandleFunc("GET /files/download", func(w http.ResponseWriter, r *http.Request) {
		q := r.URL.Query()
		sessionID := q.Get("session_id")
		relPath := q.Get("path")
		data, err := rt.ReadFile(sessionID, relPath)
		if errors.Is(err, sbfs.ErrLeafMissing) {
			writeJSON(w, http.StatusNotFound, map[string]any{
				"ok": false, "error": "file not found", "code": "LEAF_MISSING",
				"session_id": sessionID, "path": relPath,
			})
			return
		}
		if err != nil {
			writeFSErr(w, err)
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{
			"ok":             true,
			"path":           relPath,
			"session_id":     sessionID,
			"content_base64": base64.StdEncoding.EncodeToString(data),
			"size":           len(data),
		})
	})

	mux.HandleFunc("GET /files/list", func(w http.ResponseWriter, r *http.Request) {
		q := r.URL.Query()
		sessionID := q.Get("session_id")
		relPath := q.Get("path")
		entries, err := rt.ListFiles(sessionID, relPath)
		if err != nil {
			writeFSErr(w, err)
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{
			"ok":      true,
			"entries": entries,
		})
	})

	mux.HandleFunc("POST /sandbox/reset", func(w http.ResponseWriter, r *http.Request) {
		sid, err := resetSession(w, r)
		if err != nil {
			writeErr(w, http.StatusBadRequest, "explicit canonical session_id required")
			return
		}
		if err := rt.Reset(r.Context(), sid); err != nil {
			code := http.StatusInternalServerError
			if errors.Is(err, sbfs.ErrInvalidSession) {
				code = http.StatusBadRequest
			}
			writeErr(w, code, err.Error())
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{
			"ok":     true,
			"status": "reset",
		})
	})

	return auth.Middleware(token, mux)
}

func decodeJSON(w http.ResponseWriter, r *http.Request, out any) error {
	defer r.Body.Close()
	limited := http.MaxBytesReader(w, r.Body, maxJSONBodyBytes)
	dec := json.NewDecoder(limited)
	if err := dec.Decode(out); err != nil && !errors.Is(err, io.EOF) {
		return errors.New("invalid JSON body")
	}
	return nil
}

func writeFSErr(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, sbfs.ErrPathTraversal):
		writeErr(w, http.StatusForbidden, err.Error())
	case errors.Is(err, sbfs.ErrInvalidPath), errors.Is(err, sbfs.ErrInvalidSession):
		writeErr(w, http.StatusBadRequest, err.Error())
	case errors.Is(err, sbfs.ErrFileTooLarge):
		writeErr(w, http.StatusRequestEntityTooLarge, err.Error())
	case os.IsNotExist(err):
		writeErr(w, http.StatusNotFound, "file not found")
	default:
		writeErr(w, http.StatusInternalServerError, err.Error())
	}
}

func writeErr(w http.ResponseWriter, status int, msg string) {
	writeJSON(w, status, map[string]any{
		"ok":    false,
		"error": msg,
	})
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}
