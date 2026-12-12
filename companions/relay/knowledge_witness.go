package main

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"runtime"
	"strings"

	"modernc.org/sqlite"
)

// A separate *existing* operator-provisioned, service-private directory on
// the VPS, NEVER part of a control.db snapshot. Do not create/repair the
// head from the DB: a missing head and a restored old DB are indistinguishable.
// No paths are taken from SQL. No receipt, task or personal data in the file.
var knowledgeHeadPath = os.Getenv("MIKA_KNOWLEDGE_WITNESS")

const knowledgeHeadOK = `EXISTS(SELECT 1 FROM control_knowledge_head
 WHERE singleton=1 AND frozen=0 AND mika_knowledge_match(generation,marker)=1)`

func (s *controlStore) knowledgeCurrentTx(ctx context.Context, tx *sql.Tx) bool {
	var ok bool
	return s != nil && tx != nil && tx.QueryRowContext(ctx, "SELECT "+knowledgeHeadOK).Scan(&ok) == nil && ok
}

// These are non-deterministic by design: stale SQLite snapshots cannot rely on
// a once-per-process check. Register before opening the first connection.
// Only the sequencer trigger advances the sidecar; failed matches return 0.
func init() {
	sqlite.MustRegisterScalarFunction("mika_knowledge_match", 2, func(_ *sqlite.FunctionContext, a []driver.Value) (driver.Value, error) {
		n, valid := a[0].(int64)
		h, _ := a[1].(string)
		if valid && currentKnowledgeHead(n, h) {
			return int64(1), nil
		}
		return int64(0), nil
	})
	sqlite.MustRegisterScalarFunction("mika_knowledge_rotate", 3, func(_ *sqlite.FunctionContext, a []driver.Value) (driver.Value, error) {
		n, valid := a[0].(int64)
		h, _ := a[1].(string)
		next, _ := a[2].(string)
		if valid && advanceKnowledgeHead(n, h, next) {
			return int64(1), nil
		}
		return int64(0), nil
	})
}

const maxKnowledgeGeneration = 9007199254740991

func currentKnowledgeHead(n int64, marker string) bool {
	if knowledgeHeadPath == "" {
		return false
	}
	tmp := knowledgeHeadPath + ".next"
	if _, err := os.Lstat(tmp); !os.IsNotExist(err) || !sameKnowledgeHead(n, marker) {
		return false
	}
	_, err := os.Lstat(tmp)
	return os.IsNotExist(err)
}

func knowledgeHeadLine(n int64, marker string) string {
	return fmt.Sprintf("MKW1 %d %s\n", n, marker)
}

func sameKnowledgeHead(n int64, marker string) bool {
	p := knowledgeHeadPath
	if runtime.GOOS != "linux" || n < 0 || n > maxKnowledgeGeneration || !validDigest(marker) || marker == strings.Repeat("0", 64) || !filepath.IsAbs(p) ||
		filepath.Clean(p) != p || filepath.Base(p) != "knowledge.head" {
		return false
	}
	if canonical, e := filepath.EvalSymlinks(p); e != nil || canonical != p {
		return false
	}
	dir, e := os.Lstat(filepath.Dir(p))
	if e != nil || !dir.IsDir() || dir.Mode().Perm() != 0700 || !knowledgeHeadOwner(dir) {
		return false
	}
	fi, e := os.Lstat(p)
	if e != nil || !fi.Mode().IsRegular() || fi.Mode().Perm() != 0600 || !knowledgeHeadOwner(fi) || fi.Size() > 96 {
		return false
	}
	f, e := openKnowledgeHead(p)
	if e != nil {
		return false
	}
	defer f.Close()
	opened, e := f.Stat()
	if e != nil || !os.SameFile(fi, opened) || !knowledgeHeadOwner(opened) || opened.Mode().Perm() != 0600 {
		return false
	}
	b, e := io.ReadAll(io.LimitReader(f, 97))
	if e != nil || string(b) != knowledgeHeadLine(n, marker) {
		return false
	}
	final, err := os.Lstat(p)
	finalDir, dirErr := os.Lstat(filepath.Dir(p))
	return err == nil && dirErr == nil && os.SameFile(fi, final) && os.SameFile(dir, finalDir) &&
		knowledgeHeadOwner(final) && knowledgeHeadOwner(finalDir) && final.Mode().Perm() == 0600 && finalDir.Mode().Perm() == 0700
}

// Single-writer CAS across Relay and the local review utilities. The exclusive
// temporary file doubles as a crash fence. Publish before the DB commit; any
// surviving .next, failed commit or torn restore disables every knowledge read.
// Never repair a stale lock or copy back an older head automatically.
func advanceKnowledgeHead(n int64, marker, next string) bool {
	if n >= maxKnowledgeGeneration || !validDigest(next) || next == strings.Repeat("0", 64) || next == marker || !currentKnowledgeHead(n, marker) {
		return false
	}
	p := knowledgeHeadPath
	tmp := p + ".next"
	f, e := os.OpenFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if e != nil {
		return false
	}
	if !sameKnowledgeHead(n, marker) {
		_ = f.Close()
		return false
	}
	_, e = f.WriteString(knowledgeHeadLine(n+1, next))
	if e == nil {
		e = f.Sync()
	}
	closeErr := f.Close()
	if e != nil || closeErr != nil || os.Rename(tmp, p) != nil {
		return false
	}
	dir, e := os.Open(filepath.Dir(p))
	if e != nil {
		return false
	}
	defer dir.Close()
	return dir.Sync() == nil && currentKnowledgeHead(n+1, next)
}
