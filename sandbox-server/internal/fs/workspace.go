package fs

import (
	"errors"
	"strings"
)

type FileEntry struct {
	Path      string `json:"path"`
	Size      int64  `json:"size"`
	IsDir     bool   `json:"is_dir"`
	ModTimeMs int64  `json:"mod_time_ms"`
}

const MaxFileBytes int64 = 20 * 1024 * 1024 // 20 MiB

var (
	ErrInvalidPath    = errors.New("invalid workspace path")
	ErrLeafMissing    = errors.New("file not found") // only after a verified parent-directory lookup
	ErrPathTraversal  = errors.New("path escapes workspace")
	ErrFileTooLarge   = errors.New("file exceeds max allowed size")
	ErrInvalidSession = errors.New("invalid session id")
)

// SanitizeSessionID restricts session IDs to safe filesystem and container identifier characters.
// Colons (e.g. "p:project1") are normalized to "-" so project workspace keys remain valid.
func SanitizeSessionID(raw string) (string, error) {
	s := strings.TrimSpace(raw)
	if s == "" {
		return "default", nil
	}
	s = strings.ReplaceAll(s, ":", "-")
	if len(s) > 64 {
		return "", ErrInvalidSession
	}
	for _, r := range s {
		if !((r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9') || r == '-' || r == '_') {
			return "", ErrInvalidSession
		}
	}
	return s, nil
}

// ResetSessionID rejects missing, aliased and partially normalized targets.
// Other non-destructive v1 APIs retain the historical default session.
func ResetSessionID(raw string) (string, error) {
	sid, err := SanitizeSessionID(raw)
	if err != nil || sid != raw || raw == "" {
		return "", ErrInvalidSession
	}
	return sid, nil
}

// No returned string is a file authority. The Linux path opens every directory
// relative to a verified handle, and uses the same handles for the operation.
func elements(rel string, allowRoot bool) ([]string, error) {
	raw := strings.TrimSpace(strings.ReplaceAll(rel, "\\", "/"))
	if allowRoot && (raw == "" || raw == "." || raw == "/" || raw == "/workspace" || raw == "/workspace/") {
		return nil, nil
	}
	raw = strings.TrimPrefix(raw, "/workspace/")
	raw = strings.TrimPrefix(raw, "./")
	if raw == "" || strings.HasPrefix(raw, "/") || strings.ContainsRune(raw, 0) || len(raw) > 4096 {
		return nil, ErrInvalidPath
	}
	parts := strings.Split(raw, "/")
	if len(parts) > 64 {
		return nil, ErrInvalidPath
	}
	for _, elem := range parts {
		switch elem {
		case "..":
			return nil, ErrPathTraversal
		case ".", "":
			return nil, ErrInvalidPath
		}
	}
	return parts, nil
}
