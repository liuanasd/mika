//go:build linux

package main

import (
	"os"
	"syscall"
)

func knowledgeHeadOwner(fi os.FileInfo) bool {
	st, ok := fi.Sys().(*syscall.Stat_t)
	return ok && int(st.Uid) == os.Geteuid() && (fi.IsDir() || st.Nlink == 1)
}
