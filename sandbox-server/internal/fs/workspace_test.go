package fs

import (
	"errors"
	"os"
	"path/filepath"
	"runtime"
	"testing"
)

func TestResolveSafePathRejectsTraversal(t *testing.T) {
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
		if _, err := ResolveSafePath(root, p); err == nil {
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
	if _, err := ResolveSafePath(root, "escape/secret.txt"); !errors.Is(err, ErrPathTraversal) {
		t.Fatalf("expected ErrPathTraversal for symlink escape, got %v", err)
	}
	if err := WriteFileAndCheck(root, "escape/pwn.txt"); !errors.Is(err, ErrPathTraversal) {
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
	if got, err := SanitizeSessionID("p:proj_42"); err != nil || got != "p-proj_42" {
		t.Fatalf("unexpected colon-normalized session result: %q %v", got, err)
	}
}
