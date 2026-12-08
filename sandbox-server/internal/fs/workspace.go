package fs

import (
	"errors"
	"fmt"
	iofs "io/fs"
	"os"
	"path/filepath"
	"sort"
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
	ErrInvalidPath     = errors.New("invalid workspace path")
	ErrPathTraversal   = errors.New("path escapes workspace")
	ErrFileTooLarge    = errors.New("file exceeds max allowed size")
	ErrInvalidSession  = errors.New("invalid session id")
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

// ResolveSafePath resolves rel within root while blocking path traversal ("..")
// and symlink escapes pointing outside root.
func ResolveSafePath(root, rel string) (string, error) {
	if strings.ContainsRune(rel, 0) {
		return "", ErrInvalidPath
	}
	normalized := strings.ReplaceAll(strings.TrimSpace(rel), "\\", "/")
	normalized = strings.TrimPrefix(normalized, "/workspace/")
	if normalized == "/workspace" {
		return "", ErrInvalidPath
	}
	normalized = strings.TrimPrefix(normalized, "./")
	if normalized == "" || normalized == "." || strings.HasPrefix(normalized, "/") {
		return "", ErrInvalidPath
	}
	for _, seg := range strings.Split(normalized, "/") {
		if seg == ".." {
			return "", ErrPathTraversal
		}
	}

	absRoot, err := filepath.Abs(root)
	if err != nil {
		return "", err
	}
	canonRoot, err := filepath.EvalSymlinks(absRoot)
	if err != nil {
		return "", err
	}

	cleaned := filepath.Clean(filepath.FromSlash(normalized))
	if cleaned == "." || cleaned == ".." || strings.HasPrefix(cleaned, ".."+string(filepath.Separator)) || filepath.IsAbs(cleaned) {
		return "", ErrPathTraversal
	}

	candidate := filepath.Join(canonRoot, cleaned)
	if !isWithinRoot(canonRoot, candidate) {
		return "", ErrPathTraversal
	}

	// Check the deepest existing ancestor (and leaf if present) via EvalSymlinks
	// to defeat symlinks inside the workspace that point outside canonRoot.
	probe := candidate
	var missing []string
	for {
		info, lerr := os.Lstat(probe)
		if lerr == nil {
			resolved, rerr := filepath.EvalSymlinks(probe)
			if rerr != nil {
				// Dangling symlink leaf or unreadable target must be rejected.
				if info.Mode()&os.ModeSymlink != 0 {
					return "", ErrPathTraversal
				}
				return "", rerr
			}
			if resolved != canonRoot && !isWithinRoot(canonRoot, resolved) {
				return "", ErrPathTraversal
			}
			for i := len(missing) - 1; i >= 0; i-- {
				resolved = filepath.Join(resolved, missing[i])
			}
			if !isWithinRoot(canonRoot, resolved) {
				return "", ErrPathTraversal
			}
			return resolved, nil
		}
		if !os.IsNotExist(lerr) {
			return "", lerr
		}
		if probe == canonRoot {
			break
		}
		missing = append(missing, filepath.Base(probe))
		probe = filepath.Dir(probe)
	}

	return candidate, nil
}

func isWithinRoot(canonRoot, target string) bool {
	if target == canonRoot {
		return false
	}
	rel, err := filepath.Rel(canonRoot, target)
	if err != nil {
		return false
	}
	return rel != "." && rel != ".." && !strings.HasPrefix(rel, ".."+string(filepath.Separator))
}

func WriteFile(root, rel string, data []byte) (string, error) {
	if int64(len(data)) > MaxFileBytes {
		return "", ErrFileTooLarge
	}
	target, err := ResolveSafePath(root, rel)
	if err != nil {
		return "", err
	}
	if err := os.MkdirAll(filepath.Dir(target), 0o777); err != nil {
		return "", err
	}
	tmp, err := os.CreateTemp(filepath.Dir(target), ".aura-tmp-*")
	if err != nil {
		return "", err
	}
	tmpName := tmp.Name()
	cleanup := true
	defer func() {
		if cleanup {
			_ = os.Remove(tmpName)
		}
	}()
	if _, err := tmp.Write(data); err != nil {
		_ = tmp.Close()
		return "", err
	}
	if err := tmp.Chmod(0o644); err != nil {
		_ = tmp.Close()
		return "", err
	}
	if err := tmp.Close(); err != nil {
		return "", err
	}
	if err := os.Rename(tmpName, target); err != nil {
		return "", err
	}
	cleanup = false
	relOut, err := filepath.Rel(root, target)
	if err != nil {
		return filepath.ToSlash(rel), nil
	}
	return filepath.ToSlash(relOut), nil
}

func ReadFile(root, rel string) ([]byte, error) {
	target, err := ResolveSafePath(root, rel)
	if err != nil {
		return nil, err
	}
	info, err := os.Stat(target)
	if err != nil {
		return nil, err
	}
	if info.IsDir() {
		return nil, fmt.Errorf("%w: target is a directory", ErrInvalidPath)
	}
	if info.Size() > MaxFileBytes {
		return nil, ErrFileTooLarge
	}
	return os.ReadFile(target)
}

func ListFiles(root, rel string, maxEntries int) ([]FileEntry, error) {
	if maxEntries <= 0 {
		maxEntries = 200
	}
	absRoot, err := filepath.Abs(root)
	if err != nil {
		return nil, err
	}
	canonRoot, err := filepath.EvalSymlinks(absRoot)
	if err != nil {
		return nil, err
	}
	trimmed := strings.TrimSpace(strings.ReplaceAll(rel, "\\", "/"))
	trimmed = strings.TrimPrefix(trimmed, "/workspace")
	trimmed = strings.Trim(trimmed, "/")
	startDir := canonRoot
	if trimmed != "" && trimmed != "." {
		resolved, rerr := ResolveSafePath(canonRoot, trimmed)
		if rerr != nil {
			return nil, rerr
		}
		startDir = resolved
	}
	var out []FileEntry
	err = filepath.WalkDir(startDir, func(path string, d iofs.DirEntry, werr error) error {
		if werr != nil {
			return nil
		}
		if path == startDir {
			return nil
		}
		name := d.Name()
		if d.IsDir() && (name == ".pylib" || name == ".mika") {
			return filepath.SkipDir
		}
		relPath, rerr := filepath.Rel(canonRoot, path)
		if rerr != nil {
			return nil
		}
		info, ierr := d.Info()
		if ierr != nil {
			return nil
		}
		out = append(out, FileEntry{
			Path:      filepath.ToSlash(relPath),
			Size:      info.Size(),
			IsDir:     d.IsDir(),
			ModTimeMs: info.ModTime().UnixMilli(),
		})
		if len(out) >= maxEntries {
			return iofs.SkipAll
		}
		return nil
	})
	if err != nil && !errors.Is(err, iofs.SkipAll) {
		return nil, err
	}
	sort.Slice(out, func(i, j int) bool {
		return out[i].Path < out[j].Path
	})
	return out, nil
}
