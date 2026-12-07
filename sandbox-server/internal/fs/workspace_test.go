package fs

import (
	"errors"
	"os"
	"path/filepath"
	"runtime"
	"syscall"
	"testing"
)

func TestWorkspaceAPIsRejectInvalidPaths(t *testing.T) {
	root := t.TempDir()

	bad := []string{
		"",
		".",
		"/",
		"/etc/passwd",
		"../secret",
		"sub/../../secret",
		"..\\..\\etc\\passwd",
		"foo\x00bar",
	}
	for _, p := range bad {
		if _, err := ReadFile(root, p); err == nil {
			t.Fatalf("expected error for %q, got nil", p)
		}
	}
}

func TestWriteAndReadRoundTrip(t *testing.T) {
	root := t.TempDir()
	rel, err := WriteFile(root, "scripts/hello.py", []byte("print('ok')\n"))
	if err != nil {
		t.Fatalf("write failed: %v", err)
	}
	if rel != "scripts/hello.py" {
		t.Fatalf("unexpected rel path: %q", rel)
	}
	got, err := ReadFile(root, "/workspace/scripts/hello.py")
	if err != nil {
		t.Fatalf("read failed: %v", err)
	}
	if string(got) != "print('ok')\n" {
		t.Fatalf("unexpected content: %q", string(got))
	}
}

func TestSymlinkEscapeBlocked(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("symlink privileges vary on Windows")
	}
	root := t.TempDir()
	outside := t.TempDir()
	outsideFile := filepath.Join(outside, "secret.txt")
	if err := os.WriteFile(outsideFile, []byte("top-secret"), 0o600); err != nil {
		t.Fatal(err)
	}
	linkPath := filepath.Join(root, "escape")
	if err := os.Symlink(outside, linkPath); err != nil {
		t.Fatal(err)
	}
	if _, err := ReadFile(root, "escape/secret.txt"); !errors.Is(err, ErrPathTraversal) {
		t.Fatalf("expected ErrPathTraversal for symlink escape, got %v", err)
	}
	if err := WriteFileAndCheck(root, "escape/output.txt"); !errors.Is(err, ErrPathTraversal) {
		t.Fatalf("expected ErrPathTraversal on write through symlink, got %v", err)
	}
}

func WriteFileAndCheck(root, rel string) error {
	_, err := WriteFile(root, rel, []byte("x"))
	return err
}

func TestSanitizeSessionID(t *testing.T) {
	if got, err := SanitizeSessionID(""); err != nil || got != "default" {
		t.Fatalf("unexpected empty session result: %q %v", got, err)
	}
	if _, err := SanitizeSessionID("../bad"); err == nil {
		t.Fatalf("expected error on bad session id")
	}
	if got, err := SanitizeSessionID("conv_123-abc"); err != nil || got != "conv_123-abc" {
		t.Fatalf("unexpected valid session result: %q %v", got, err)
	}
}

func TestReadFileRejectsNonRegularAndOversized(t *testing.T) {
	root := t.TempDir()
	if err := syscall.Mkfifo(filepath.Join(root, "pipe"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := ReadFile(root, "pipe"); !errors.Is(err, ErrInvalidPath) {
		t.Fatalf("expected invalid file type: %v", err)
	}
	path := filepath.Join(root, "large.txt")
	if err := os.WriteFile(path, nil, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Truncate(path, MaxFileBytes+1); err != nil {
		t.Fatal(err)
	}
	if _, err := ReadFile(root, "large.txt"); !errors.Is(err, ErrFileTooLarge) {
		t.Fatalf("expected file size limit: %v", err)
	}
}

func TestWriteFileReplacesRegularFile(t *testing.T) {
	root := t.TempDir()
	for _, content := range []string{"first", "second"} {
		if _, err := WriteFile(root, "d/e/item.txt", []byte(content)); err != nil {
			t.Fatal(err)
		}
	}
	if b, err := ReadFile(root, "d/e/item.txt"); err != nil || string(b) != "second" {
		t.Fatalf("unexpected final contents: %q, %v", b, err)
	}
	matches, err := filepath.Glob(filepath.Join(root, "d/e/.aura-tmp-*"))
	if err != nil || len(matches) != 0 {
		t.Fatalf("temporary files remained: %v, %v", matches, err)
	}
}

func TestWriteFileOwnedPreservesSandboxAccess(t *testing.T) {
	root := t.TempDir()
	uid, gid := os.Geteuid(), os.Getegid()
	if uid == 0 {
		uid, gid = 1000, 1000
	}
	if _, err := WriteFileOwned(root, "outer/inner/file.txt", []byte("ready"), uid, gid); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"outer", "outer/inner", "outer/inner/file.txt"} {
		info, err := os.Stat(filepath.Join(root, name))
		if err != nil {
			t.Fatal(err)
		}
		stat, ok := info.Sys().(*syscall.Stat_t)
		if !ok || stat.Uid != uint32(uid) || stat.Gid != uint32(gid) {
			t.Fatalf("unexpected ownership for %s: %+v", name, stat)
		}
		if want := os.FileMode(0o644); !info.IsDir() && info.Mode().Perm() != want {
			t.Fatalf("unexpected regular file permissions: %o", info.Mode().Perm())
		}
		if info.IsDir() && info.Mode().Perm()&0o700 != 0o700 {
			t.Fatalf("directory inaccessible to sandbox owner: %o", info.Mode().Perm())
		}
	}
}
