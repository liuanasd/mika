//go:build linux

package main

import (
	"io"
	"os"
	"path/filepath"
	"syscall"
)

// The publisher renames a complete, read-only envelope into a trusted
// directory. Read the single open descriptor, never three file paths.
func readStatusBanner(path string) []byte {
	if !filepath.IsAbs(path) {
		return nil
	}
	for dir := filepath.Dir(path); ; dir = filepath.Dir(dir) {
		fi, err := os.Lstat(dir)
		if err != nil || !trustedPlanV2Path(fi, true) {
			return nil
		}
		if dir == "/" {
			break
		}
	}
	before, err := os.Lstat(path)
	if err != nil || (before.Mode() != 0400 && before.Mode() != 0440 && before.Mode() != 0444) ||
		before.Size() <= 0 || before.Size() > statusBannerMax {
		return nil
	}
	f, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		return nil
	}
	defer f.Close()
	fi, err := f.Stat()
	if err != nil || !os.SameFile(before, fi) || before.Mode() != fi.Mode() || before.Size() != fi.Size() {
		return nil
	}
	st, ok := fi.Sys().(*syscall.Stat_t)
	if !ok || st.Nlink != 1 || st.Uid != 0 && int(st.Uid) != os.Geteuid() {
		return nil
	}
	raw := make([]byte, fi.Size())
	if _, err := io.ReadFull(f, raw); err != nil {
		return nil
	}
	after, err := f.Stat()
	if err != nil || after.Size() != fi.Size() || after.Mode() != fi.Mode() || !after.ModTime().Equal(fi.ModTime()) {
		return nil
	}
	return raw
}
