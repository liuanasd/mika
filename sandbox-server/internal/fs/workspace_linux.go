//go:build linux

package fs

import (
	"crypto/rand"
	"encoding/hex"
	"errors"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strings"

	"golang.org/x/sys/unix"
)

const dirFlags = unix.O_RDONLY | unix.O_DIRECTORY | unix.O_CLOEXEC | unix.O_NOFOLLOW

// Use dir-relative operations even after lexical validation. Inside the
// workspace, no symlinks, proc-style magic links or mount crossings. Unsupported
// kernels or filters return an error; do not fall back to an absolute operation.
func beneath(dir *os.File, name string, flags int) (*os.File, error) {
	fd, err := unix.Openat2(int(dir.Fd()), name, &unix.OpenHow{
		Flags:   uint64(flags | unix.O_CLOEXEC | unix.O_NOFOLLOW),
		Resolve: unix.RESOLVE_BENEATH | unix.RESOLVE_NO_SYMLINKS | unix.RESOLVE_NO_XDEV,
	})
	if errors.Is(err, unix.ELOOP) || errors.Is(err, unix.EXDEV) || errors.Is(err, unix.ENOTDIR) {
		return nil, ErrPathTraversal
	}
	if err != nil {
		return nil, err
	}
	return os.NewFile(uintptr(fd), name), nil
}

// The mount source used by Docker must have trusted ancestors as well. None
// of the directories above the per-session mount may be controlled by its uid.
func openBase(raw string, create bool) (*os.File, error) {
	base, err := filepath.Abs(raw)
	if err != nil || raw == "" || base == "/" || strings.ContainsAny(base, ":\x00") {
		return nil, ErrInvalidPath
	}
	fd, err := unix.Open("/", dirFlags, 0)
	if err != nil {
		return nil, err
	}
	dir := os.NewFile(uintptr(fd), "/")
	segments := strings.Split(strings.TrimPrefix(base, "/"), "/")
	for i, seg := range segments {
		fd, err := unix.Openat(int(dir.Fd()), seg, dirFlags, 0)
		if create && errors.Is(err, unix.ENOENT) {
			if err = unix.Mkdirat(int(dir.Fd()), seg, 0o755); err == nil || errors.Is(err, unix.EEXIST) {
				fd, err = unix.Openat(int(dir.Fd()), seg, dirFlags, 0)
			}
		}
		dir.Close()
		if err != nil {
			return nil, err
		}
		dir = os.NewFile(uintptr(fd), seg)
		var st unix.Stat_t
		if err = unix.Fstat(fd, &st); err != nil {
			dir.Close()
			return nil, err
		}
		// A sticky root-owned intermediate (e.g. /tmp) only protects an
		// existing entry owned by the daemon/root. Never use it for staging.
		sticky := i+1 < len(segments) && st.Uid == 0 && st.Mode&unix.S_ISVTX != 0
		if (st.Uid != 0 && int(st.Uid) != os.Geteuid()) || (st.Mode&0o022 != 0 && !sticky) {
			dir.Close()
			return nil, ErrPathTraversal
		}
	}
	return dir, nil
}

func PrepareBase(root string) (string, error) {
	path, err := filepath.Abs(root)
	if root == "" || err != nil {
		return "", ErrInvalidPath
	}
	base, err := openBase(path, true)
	if err != nil {
		return "", err
	}
	defer base.Close()
	// Fail early if the required containment primitive is not available.
	check, err := beneath(base, ".", dirFlags)
	if err != nil {
		return "", err
	}
	return path, check.Close()
}

func ownNew(file *os.File) error {
	if os.Geteuid() == 0 {
		return file.Chown(1000, 1000)
	}
	return nil
}

func tempName() (string, error) {
	var nonce [16]byte
	if _, err := rand.Read(nonce[:]); err != nil {
		return "", err
	}
	return ".mika-stage-" + hex.EncodeToString(nonce[:]), nil
}

// New directories are owned by descriptor before publishing. Never recursively
// chown existing entries, and never expose a mutable workspace name to chown.
func subdir(base, dir *os.File, name string, create bool) (*os.File, error) {
	next, err := beneath(dir, name, dirFlags)
	if !create || !errors.Is(err, unix.ENOENT) {
		return next, err
	}
	tmp, err := tempName()
	if err != nil {
		return nil, err
	}
	bfd := int(base.Fd())
	if err = unix.Mkdirat(bfd, tmp, 0o755); err != nil {
		return nil, err
	}
	defer unix.Unlinkat(bfd, tmp, unix.AT_REMOVEDIR)
	child, err := beneath(base, tmp, dirFlags)
	if err != nil {
		return nil, err
	}
	defer child.Close()
	if err = ownNew(child); err != nil {
		return nil, err
	}
	if err = unix.Renameat2(bfd, tmp, int(dir.Fd()), name, unix.RENAME_NOREPLACE); err != nil && !errors.Is(err, unix.EEXIST) {
		return nil, err
	}
	return beneath(dir, name, dirFlags)
}

func PrepareSession(root, sid string) (string, error) {
	if _, err := ResetSessionID(sid); err != nil {
		return "", err
	}
	base, err := openBase(root, false)
	if err != nil {
		return "", err
	}
	defer base.Close()
	dir, err := subdir(base, base, sid, true)
	if err != nil {
		return "", err
	}
	defer dir.Close()
	return filepath.Join(root, sid), nil
}

type workspace struct {
	base, dir *os.File
}

func (w *workspace) close() {
	w.dir.Close()
	w.base.Close()
}

func enter(root string, dirs []string, create bool) (*workspace, error) {
	path, err := filepath.Abs(root)
	if err != nil || root == "" {
		return nil, ErrInvalidPath
	}
	base, err := openBase(filepath.Dir(path), false)
	if err != nil {
		return nil, err
	}
	dir, err := beneath(base, filepath.Base(path), dirFlags)
	if err != nil {
		base.Close()
		return nil, err
	}
	for _, elem := range dirs {
		next, err := subdir(base, dir, elem, create)
		dir.Close()
		if err != nil {
			base.Close()
			return nil, err
		}
		dir = next
	}
	return &workspace{base, dir}, nil
}

// Inspect with O_PATH; no FIFO/device I/O and no following symlinks.
func kind(dir *os.File, name string) (os.FileInfo, error) {
	f, err := beneath(dir, name, unix.O_PATH)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		return nil, err
	}
	if info.Mode()&os.ModeSymlink != 0 {
		return nil, ErrPathTraversal
	}
	if !info.IsDir() && !info.Mode().IsRegular() {
		return nil, ErrInvalidPath
	}
	if info.Mode().IsRegular() {
		var st unix.Stat_t
		if err = unix.Fstat(int(f.Fd()), &st); err != nil {
			return nil, err
		}
		if st.Nlink != 1 {
			return nil, ErrPathTraversal
		}
	}
	return info, nil
}

// ResolveSafePath is only for validation/display, never for the operation.
func ResolveSafePath(root, rel string) (string, error) {
	parts, err := elements(rel, false)
	if err != nil {
		return "", err
	}
	w, err := enter(root, parts[:len(parts)-1], false)
	if err == nil {
		defer w.close()
		_, err = kind(w.dir, parts[len(parts)-1])
	}
	if err != nil && !errors.Is(err, unix.ENOENT) {
		return "", err
	}
	return filepath.Join(root, strings.Join(parts, "/")), nil
}

func WriteFile(root, rel string, data []byte) (string, error) {
	return writeFile(root, rel, data, false)
}

// CreateFile publishes only to an absent leaf under an existing verified parent.
// A concurrent owner of the name always wins, even after our last lookup.
func CreateFile(root, rel string, data []byte) (string, error) {
	return writeFile(root, rel, data, true)
}

func writeFile(root, rel string, data []byte, createOnly bool) (string, error) {
	if int64(len(data)) > MaxFileBytes {
		return "", ErrFileTooLarge
	}
	parts, err := elements(rel, false)
	if err != nil {
		return "", err
	}
	w, err := enter(root, parts[:len(parts)-1], !createOnly)
	if err != nil {
		return "", err
	}
	defer w.close()
	name := parts[len(parts)-1]
	existing, err := kind(w.dir, name)
	if err != nil && !errors.Is(err, unix.ENOENT) {
		return "", err
	}
	if createOnly && existing != nil {
		return "", os.ErrExist
	}
	if existing != nil && existing.IsDir() {
		return "", ErrInvalidPath
	}

	// Staging is outside the container's writable mount. Rename replaces a
	// directory entry; it cannot dereference even a last-instant substituted link.
	tmp, err := tempName()
	if err != nil {
		return "", err
	}
	basefd := int(w.base.Fd())
	fd, err := unix.Openat(basefd, tmp, unix.O_CREAT|unix.O_EXCL|unix.O_WRONLY|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0o600)
	if err != nil {
		return "", err
	}
	defer unix.Unlinkat(basefd, tmp, 0)
	f := os.NewFile(uintptr(fd), tmp)
	if _, err = f.Write(data); err == nil {
		err = f.Chmod(0o644)
	}
	if err == nil {
		err = ownNew(f)
	}
	if closeErr := f.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		return "", err
	}
	if createOnly {
		err = unix.Renameat2(basefd, tmp, int(w.dir.Fd()), name, unix.RENAME_NOREPLACE)
	} else {
		err = unix.Renameat(basefd, tmp, int(w.dir.Fd()), name)
	}
	if err != nil {
		return "", err
	}
	return strings.Join(parts, "/"), nil
}

func ReadFile(root, rel string) ([]byte, error) {
	parts, err := elements(rel, false)
	if err != nil {
		return nil, err
	}
	w, err := enter(root, parts[:len(parts)-1], false)
	if err != nil {
		return nil, err
	}
	defer w.close()
	name := parts[len(parts)-1]
	info, err := kind(w.dir, name)
	// A missing ancestor, refused read, or disappearance after observing
	// the leaf is NOT a typed absence receipt.
	if errors.Is(err, unix.ENOENT) {
		return nil, ErrLeafMissing
	}
	if err != nil {
		return nil, err
	}
	if !info.Mode().IsRegular() {
		return nil, ErrInvalidPath
	}
	f, err := beneath(w.dir, name, unix.O_RDONLY|unix.O_NONBLOCK|unix.O_NOCTTY)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	var st unix.Stat_t
	if err = unix.Fstat(int(f.Fd()), &st); err != nil {
		return nil, err
	}
	current, err := f.Stat()
	if err != nil || !os.SameFile(info, current) || !current.Mode().IsRegular() || st.Nlink != 1 {
		return nil, ErrPathTraversal
	}
	if current.Size() > MaxFileBytes {
		return nil, ErrFileTooLarge
	}
	data, err := io.ReadAll(io.LimitReader(f, MaxFileBytes+1))
	if int64(len(data)) > MaxFileBytes {
		return nil, ErrFileTooLarge
	}
	return data, err
}

func ListFiles(root, rel string, maxEntries int) ([]FileEntry, error) {
	parts, err := elements(rel, true)
	if err != nil {
		return nil, err
	}
	w, err := enter(root, parts, false)
	if err != nil {
		return nil, err
	}
	defer w.close()
	if maxEntries <= 0 || maxEntries > 200 {
		maxEntries = 200
	}
	out := make([]FileEntry, 0, maxEntries)
	remaining := 2048
	var list func(*os.File, string, int) error
	list = func(dir *os.File, prefix string, depth int) error {
		for remaining > 0 && len(out) < maxEntries {
			names, err := dir.Readdirnames(32)
			if err == io.EOF {
				break
			}
			if err != nil {
				return err
			}
			for _, name := range names {
				if remaining <= 0 || len(out) >= maxEntries {
					break
				}
				remaining--
				if name == ".pylib" || name == ".mika" {
					continue
				}
				info, err := kind(dir, name)
				if err != nil {
					continue
				}
				path := filepath.Join(prefix, name)
				out = append(out, FileEntry{Path: path, Size: info.Size(), IsDir: info.IsDir(), ModTimeMs: info.ModTime().UnixMilli()})
				if depth < 64 && info.IsDir() && len(out) < maxEntries {
					child, err := beneath(dir, name, dirFlags)
					if err != nil {
						continue
					}
					err = list(child, path, depth+1)
					child.Close()
					if err != nil {
						return err
					}
				}
			}
		}
		return nil
	}
	if err := list(w.dir, strings.Join(parts, "/"), len(parts)); err != nil {
		return nil, err
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Path < out[j].Path })
	return out, nil
}

func RemoveSession(root, sid string) error {
	if _, err := ResetSessionID(sid); err != nil {
		return err
	}
	base, err := openBase(root, false)
	if err != nil {
		return err
	}
	defer base.Close()
	remaining := 100000
	var remove func(*os.File, string, int) error
	remove = func(parent *os.File, name string, depth int) error {
		if depth > 64 || remaining <= 0 {
			return ErrInvalidPath
		}
		remaining--
		dir, err := beneath(parent, name, dirFlags)
		if errors.Is(err, unix.ENOENT) {
			return nil
		}
		if err != nil {
			// Inside a session remove a non-directory entry itself, never its target.
			if depth > 0 && errors.Is(err, ErrPathTraversal) {
				return unix.Unlinkat(int(parent.Fd()), name, 0)
			}
			return err
		}
		defer dir.Close()
		for {
			names, err := dir.Readdirnames(32)
			if err == io.EOF {
				break
			}
			if err != nil {
				return err
			}
			for _, child := range names {
				if err = remove(dir, child, depth+1); err != nil {
					return err
				}
			}
		}
		return unix.Unlinkat(int(parent.Fd()), name, unix.AT_REMOVEDIR)
	}
	return remove(base, sid, 0)
}
