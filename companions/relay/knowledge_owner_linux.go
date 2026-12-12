//go:build linux

package main

import (
	"os"
	"syscall"
)

func knowledgeHeadOwner(fi os.FileInfo) bool {
	st, ok := fi.Sys().(*syscall.Stat_t)
	return ok && int(st.Uid) == os.Geteuid() && (fi.IsDir() || st.Nlink == 1) &&
		fi.Mode()&(os.ModeSetuid|os.ModeSetgid|os.ModeSticky) == 0
}

func openKnowledgeHead(path string) (*os.File, error) {
	return os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
}
