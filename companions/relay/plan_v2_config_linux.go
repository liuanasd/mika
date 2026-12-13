//go:build linux

package main

import (
	"io"
	"os"
	"path/filepath"
	"syscall"
)

// Only the VPS operator may route authenticated model traffic. The file
// and its entire parent chain must belong to root or the service UID.
func trustedPlanV2Path(fi os.FileInfo, dir bool) bool {
	st, ok := fi.Sys().(*syscall.Stat_t)
	if !ok || (st.Uid != 0 && int(st.Uid) != os.Geteuid()) || fi.Mode().Perm()&0022 != 0 {
		return false
	}
	if dir {
		return fi.IsDir()
	}
	return (fi.Mode() == 0600 || fi.Mode() == 0640) && st.Nlink == 1 &&
		fi.Size() > 0 && fi.Size() <= planV2GatewayBytes
}

func readPlanV2Gateway(path string) ([]byte, error) {
	if !filepath.IsAbs(path) || filepath.Clean(path) != path {
		return nil, os.ErrPermission
	}
	for p := filepath.Dir(path); ; p = filepath.Dir(p) {
		fi, err := os.Lstat(p)
		if err != nil {
			return nil, err
		}
		if !trustedPlanV2Path(fi, true) {
			return nil, os.ErrPermission
		}
		if p == "/" {
			break
		}
	}
	before, err := os.Lstat(path)
	if err != nil {
		return nil, err
	}
	if !trustedPlanV2Path(before, false) {
		return nil, os.ErrPermission
	}
	f, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	fi, err := f.Stat()
	if err != nil || !os.SameFile(before, fi) || !trustedPlanV2Path(fi, false) {
		return nil, os.ErrPermission
	}
	raw, err := io.ReadAll(io.LimitReader(f, planV2GatewayBytes+1))
	if err != nil || int64(len(raw)) != fi.Size() {
		return nil, os.ErrInvalid
	}
	after, err := os.Lstat(path)
	if err != nil || !os.SameFile(fi, after) || !trustedPlanV2Path(after, false) ||
		after.Size() != fi.Size() || !after.ModTime().Equal(fi.ModTime()) {
		return nil, os.ErrInvalid
	}
	return raw, nil
}
