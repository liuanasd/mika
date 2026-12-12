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
		n, _ := a[0].(int64)
		h, _ := a[1].(string)
		if knowledgeHeadPath == "" {
			return int64(0), nil
		}
		if _, err := os.Lstat(knowledgeHeadPath + ".next"); os.IsNotExist(err) && sameKnowledgeHead(n, h) {
			return int64(1), nil
		}
		return int64(0), nil
	})
	sqlite.MustRegisterScalarFunction("mika_knowledge_rotate", 3, func(_ *sqlite.FunctionContext, a []driver.Value) (driver.Value, error) {
		n, _ := a[0].(int64)
		h, _ := a[1].(string)
		next, _ := a[2].(string)
		if advanceKnowledgeHead(n, h, next) {
			return int64(1), nil
		}
		return int64(0), nil
	})
}

func knowledgeHeadLine(n int64, marker string) string {
	return fmt.Sprintf("MKW1 %d %s\n", n, marker)
}

func sameKnowledgeHead(n int64, marker string) bool {
	p := knowledgeHeadPath
	if runtime.GOOS != "linux" || n < 0 || !validDigest(marker) || !filepath.IsAbs(p) ||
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
	f, e := os.Open(p)
	if e != nil {
		return false
	}
	defer f.Close()
	opened, e := f.Stat()
	if e != nil || !os.SameFile(fi, opened) {
		return false
	}
	b, e := io.ReadAll(io.LimitReader(f, 97))
	return e == nil && string(b) == knowledgeHeadLine(n, marker)
}

// Single-writer CAS across Relay and the local review utilities. The exclusive
// temporary file doubles as a crash fence. Publish before the DB commit; any
// surviving .next, failed commit or torn restore disables every knowledge read.
// Never repair a stale lock or copy back an older head automatically.
func advanceKnowledgeHead(n int64, marker, next string) bool {
	if !validDigest(next) || next == marker || !sameKnowledgeHead(n, marker) {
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
	return dir.Sync() == nil
}
