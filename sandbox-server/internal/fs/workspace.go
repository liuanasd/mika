package fs

import (
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"syscall"
)

const MaxFileBytes int64 = 20 * 1024 * 1024 // 20 MiB

var (
	ErrInvalidPath    = errors.New("invalid workspace path")
	ErrPathTraversal  = errors.New("path escapes workspace")
	ErrFileTooLarge   = errors.New("file exceeds max allowed size")
	ErrInvalidSession = errors.New("invalid session id")
)

// SanitizeSessionID restricts session IDs to safe filesystem and container identifier characters.
func SanitizeSessionID(raw string) (string, error) {
	s := strings.TrimSpace(raw)
	if s == "" {
		return "default", nil
	}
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

// cleanWorkspacePath parses API paths without inspecting the mutable filesystem.
func cleanWorkspacePath(rel string) (string, error) {
	if strings.ContainsRune(rel, 0) {
		return "", ErrInvalidPath
	}
	normalized := strings.ReplaceAll(strings.TrimSpace(rel), "\\", "/")
	normalized = strings.TrimPrefix(normalized, "/workspace/")
	normalized = strings.TrimPrefix(normalized, "./")
	if normalized == "" || normalized == "." || strings.HasPrefix(normalized, "/") {
		return "", ErrInvalidPath
	}
	for _, seg := range strings.Split(normalized, "/") {
		if seg == ".." {
			return "", ErrPathTraversal
		}
	}
	cleaned := filepath.Clean(filepath.FromSlash(normalized))
	if cleaned == "." || !filepath.IsLocal(cleaned) {
		return "", ErrInvalidPath
	}
	return cleaned, nil
}

// During file transfer the workspace can still be changed by a running
// container. Each filesystem operation must stay rooted, not use an earlier
// symlink check as a grant to operate on an absolute pathname.
func rootedPathError(err error) error {
	if err == nil || errors.Is(err, os.ErrNotExist) {
		return err
	}
	// os.Root does not expose its escape error as a public sentinel.
	var pathErr *os.PathError
	if errors.Is(err, syscall.ELOOP) || (errors.As(err, &pathErr) && pathErr.Err.Error() == "path escapes from parent") {
		return ErrPathTraversal
	}
	return err
}

func WriteFile(root, rel string, data []byte) (string, error) {
	return writeFile(root, rel, data, -1, -1)
}

// WriteFileOwned hands the newly created file and directories to the sandbox
// user. Ownership changes are made through an already-confined descriptor;
// an existing destination is never opened privileged for chmod or chown.
func WriteFileOwned(root, rel string, data []byte, uid, gid int) (string, error) {
	return writeFile(root, rel, data, uid, gid)
}

func writeFile(rootPath, rel string, data []byte, uid, gid int) (string, error) {
	if int64(len(data)) > MaxFileBytes {
		return "", ErrFileTooLarge
	}
	target, err := cleanWorkspacePath(rel)
	if err != nil {
		return "", err
	}
	root, err := os.OpenRoot(rootPath)
	if err != nil {
		return "", err
	}
	defer root.Close()

	parent := filepath.Dir(target)
	if err := makeParents(root, parent, uid, gid); err != nil {
		return "", rootedPathError(err)
	}

	// A destination link is not a file-transfer target. The final rooted rename
	// also does not follow a leaf symlink, even if its type changes meanwhile.
	if info, err := root.Lstat(target); err == nil {
		if info.Mode()&os.ModeSymlink != 0 {
			return "", ErrPathTraversal
		}
		if !info.Mode().IsRegular() {
			return "", ErrInvalidPath
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return "", rootedPathError(err)
	}

	var nonce [16]byte
	if _, err := rand.Read(nonce[:]); err != nil {
		return "", err
	}
	tmpName := filepath.Join(parent, ".aura-tmp-"+hex.EncodeToString(nonce[:]))
	tmp, err := root.OpenFile(tmpName, os.O_WRONLY|os.O_CREATE|os.O_EXCL|syscall.O_NOFOLLOW, 0o600)
	if err != nil {
		return "", rootedPathError(err)
	}
	renamed := false
	defer func() {
		_ = tmp.Close()
		if !renamed {
			_ = root.Remove(tmpName)
		}
	}()
	if _, err := tmp.Write(data); err != nil {
		return "", err
	}
	if uid >= 0 {
		if err := tmp.Chown(uid, gid); err != nil {
			return "", err
		}
	}
	if err := tmp.Chmod(0o644); err != nil {
		return "", err
	}
	if err := tmp.Close(); err != nil {
		return "", err
	}
	if err := root.Rename(tmpName, target); err != nil {
		return "", rootedPathError(err)
	}
	renamed = true
	return filepath.ToSlash(target), nil
}

func makeParents(root *os.Root, parent string, uid, gid int) error {
	if parent == "." {
		return nil
	}
	prefix := ""
	for _, seg := range strings.Split(parent, string(filepath.Separator)) {
		prefix = filepath.Join(prefix, seg)
		if err := root.Mkdir(prefix, 0o755); err != nil {
			if !errors.Is(err, os.ErrExist) {
				return err
			}
			continue
		}
		if uid < 0 {
			continue
		}
		dir, err := root.OpenFile(prefix, os.O_RDONLY|syscall.O_DIRECTORY|syscall.O_NOFOLLOW, 0)
		if err != nil {
			return err
		}
		err = dir.Chown(uid, gid)
		_ = dir.Close()
		if err != nil {
			return err
		}
	}
	return nil
}

func ReadFile(rootPath, rel string) ([]byte, error) {
	target, err := cleanWorkspacePath(rel)
	if err != nil {
		return nil, err
	}
	root, err := os.OpenRoot(rootPath)
	if err != nil {
		return nil, err
	}
	defer root.Close()

	// A FIFO (or other special filesystem object) must not block the daemon
	// before it can inspect its type. Read only from the descriptor we check.
	f, err := root.OpenFile(target, os.O_RDONLY|syscall.O_NONBLOCK|syscall.O_NOFOLLOW, 0)
	if err != nil {
		return nil, rootedPathError(err)
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		return nil, err
	}
	if !info.Mode().IsRegular() {
		return nil, fmt.Errorf("%w: target is not a regular file", ErrInvalidPath)
	}
	if stat, ok := info.Sys().(*syscall.Stat_t); !ok || stat.Nlink != 1 {
		return nil, fmt.Errorf("%w: target has multiple links", ErrInvalidPath)
	}
	if info.Size() > MaxFileBytes {
		return nil, ErrFileTooLarge
	}
	data, err := io.ReadAll(io.LimitReader(f, MaxFileBytes+1))
	if err != nil {
		return nil, err
	}
	if int64(len(data)) > MaxFileBytes {
		return nil, ErrFileTooLarge
	}
	return data, nil
}
