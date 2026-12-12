//go:build linux

package seedpublic

import (
	"bytes"
	"io"
	"os"
	"path/filepath"
	"syscall"
)

const (
	registryName = "registry.json"
	liveName     = "published.json"
	headName     = "authority.head"
	fenceName    = ".updating"
)

// Root-managed local disk only. The service account can traverse a 0750
// directory and read the 0640 live projection, never a 0600 review ledger.
func checkDir(dir string) error {
	if dir == "/" || !filepath.IsAbs(dir) || filepath.Clean(dir) != dir {
		return refused
	}
	for p := dir; ; p = filepath.Dir(p) {
		fi, err := os.Lstat(p)
		if err != nil || !fi.IsDir() || fi.Sys().(*syscall.Stat_t).Uid != 0 || fi.Mode().Perm()&0022 != 0 {
			return refused
		}
		if p == dir && fi.Mode().Perm() != 0700 && fi.Mode().Perm() != 0750 {
			return refused
		}
		if p == "/" {
			return nil
		}
	}
}

func readFile(path string, mode os.FileMode, cap int64) ([]byte, error) {
	if !filepath.IsAbs(path) || filepath.Clean(path) != path {
		return nil, refused
	}
	f, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil || !st.Mode().IsRegular() || st.Size() < 1 || st.Size() > cap {
		return nil, refused
	}
	if mode != 0 {
		info := st.Sys().(*syscall.Stat_t)
		if info.Uid != 0 || info.Nlink != 1 || st.Mode() != mode {
			return nil, refused
		}
	}
	b, err := io.ReadAll(io.LimitReader(f, cap+1))
	if err != nil || int64(len(b)) != st.Size() {
		return nil, refused
	}
	return b, nil
}

func missing(dir, name string) bool {
	_, err := os.Lstat(filepath.Join(dir, name))
	return os.IsNotExist(err)
}

func seal(reg, live []byte) []byte {
	return []byte(sha(reg) + " " + sha(live) + "\n")
}

func readHead(dir string) ([]byte, error) {
	h, e := readFile(filepath.Join(dir, headName), 0640, 130)
	if e != nil || len(h) != 130 || h[64] != ' ' || h[129] != '\n' || !validHash(string(h[:64]), 64) || !validHash(string(h[65:129]), 64) {
		return nil, refused
	}
	return h, nil
}

func readPublished(dir string) ([]byte, error) {
	if checkDir(dir) != nil || !missing(dir, fenceName) {
		return nil, refused
	}
	head, err := readHead(dir)
	if err != nil {
		return nil, err
	}
	b, err := readFile(filepath.Join(dir, liveName), 0640, maxBundle)
	if err != nil || sha(b) != string(head[65:129]) {
		return nil, refused
	}
	end, err := readHead(dir)
	if err != nil || !bytes.Equal(head, end) || !missing(dir, fenceName) {
		return nil, refused
	}
	return b, nil
}
