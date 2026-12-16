package main

import (
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	_ "embed"
	"encoding/json"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"strings"

	_ "modernc.org/sqlite"
)

const (
	controlAPIVersion = 80
)

// Quota columns and invite rows are retained only for schema compatibility.
const controlSchema = `
CREATE TABLE IF NOT EXISTS control_users (
	id TEXT PRIMARY KEY, tier TEXT NOT NULL DEFAULT 'free', daily_quota INTEGER NOT NULL DEFAULT 10
);
CREATE TABLE IF NOT EXISTS control_devices (
	id TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES control_users(id), fingerprint_hash TEXT NOT NULL UNIQUE,
	token_hash TEXT NOT NULL UNIQUE, revoked INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS control_invites (
	code_hash TEXT PRIMARY KEY, expires_at INTEGER NOT NULL, redeemed_device TEXT, daily_quota INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS control_workflows (
	id TEXT NOT NULL, version INTEGER NOT NULL, contract BLOB NOT NULL, active INTEGER NOT NULL DEFAULT 0,
	candidate_id TEXT, previous_version INTEGER, activated_at INTEGER, PRIMARY KEY (id, version)
);
CREATE UNIQUE INDEX IF NOT EXISTS control_active_workflow ON control_workflows(id) WHERE active = 1;
CREATE TABLE IF NOT EXISTS control_tasks (
	id TEXT PRIMARY KEY, device_id TEXT NOT NULL REFERENCES control_devices(id), request_id TEXT NOT NULL,
	request_hash TEXT NOT NULL, workflow_id TEXT NOT NULL, workflow_version INTEGER NOT NULL,
	input TEXT NOT NULL, status TEXT NOT NULL, created_at INTEGER NOT NULL, claimed_at INTEGER, claim_id TEXT,
	quota_day TEXT NOT NULL, step_count INTEGER NOT NULL DEFAULT 0,
	FOREIGN KEY (workflow_id, workflow_version) REFERENCES control_workflows(id, version),
	UNIQUE (device_id, request_id)
);
CREATE UNIQUE INDEX IF NOT EXISTS control_device_task_mutex ON control_tasks(device_id)
	WHERE status IN ('QUEUED','RUNNING','PAUSED_FOR_HUMAN');
CREATE INDEX IF NOT EXISTS control_quota_lookup ON control_tasks(device_id, quota_day);
CREATE TABLE IF NOT EXISTS control_steps (
	task_id TEXT NOT NULL REFERENCES control_tasks(id), step_id TEXT NOT NULL, request_hash TEXT NOT NULL,
	response BLOB, started_at INTEGER NOT NULL, finished INTEGER NOT NULL DEFAULT 0,
	PRIMARY KEY (task_id, step_id)
);
CREATE TABLE IF NOT EXISTS control_feedback (
	task_id TEXT PRIMARY KEY REFERENCES control_tasks(id), status TEXT NOT NULL, package_name TEXT NOT NULL,
	target_app_version TEXT NOT NULL, error_code TEXT NOT NULL, report TEXT NOT NULL, stored_at INTEGER NOT NULL,
	worker_status TEXT NOT NULL DEFAULT 'pending', retry_at INTEGER NOT NULL DEFAULT 0, attempts INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS control_feedback_cluster ON control_feedback(package_name,target_app_version,error_code);
CREATE TABLE IF NOT EXISTS control_candidates (
	id TEXT PRIMARY KEY, workflow_id TEXT NOT NULL, base_version INTEGER NOT NULL, kind TEXT NOT NULL,
	payload TEXT NOT NULL, signature TEXT NOT NULL, status TEXT NOT NULL, created_at INTEGER NOT NULL, source_task TEXT NOT NULL,
	UNIQUE (source_task, kind)
);
CREATE TABLE IF NOT EXISTS control_general_routes (
 task_id TEXT PRIMARY KEY REFERENCES control_tasks(id), task_key TEXT NOT NULL, app_package TEXT NOT NULL,
 anchor TEXT NOT NULL, action TEXT NOT NULL, forbid_json TEXT NOT NULL, reviewed_asset_id TEXT NOT NULL DEFAULT '',
 guard_violations INTEGER NOT NULL DEFAULT 0, human_holds INTEGER NOT NULL DEFAULT 0, resume_read INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS control_general_task_key ON control_general_routes(task_key,app_package,anchor);
CREATE TABLE IF NOT EXISTS control_intent_aliases (
 workflow_id TEXT NOT NULL, version INTEGER NOT NULL, alias_hash TEXT NOT NULL,
 PRIMARY KEY(workflow_id,version,alias_hash), FOREIGN KEY (workflow_id,version) REFERENCES control_workflows(id,version)
);
CREATE INDEX IF NOT EXISTS control_intent_alias_hash ON control_intent_aliases(alias_hash);
CREATE TABLE IF NOT EXISTS control_settings (key TEXT PRIMARY KEY, value TEXT NOT NULL);
-- Legacy stores had no dispatch_paused row until the first explicit
-- change. Bootstrap that default exactly once, atomically with a durable
-- schema marker. Never reset an existing value or heal later row loss.
INSERT INTO control_settings(key,value) SELECT 'dispatch_paused','0'
 WHERE NOT EXISTS (SELECT 1 FROM sqlite_master WHERE lower(name)='control_dispatch_gate_v1')
 ON CONFLICT(key) DO NOTHING;
CREATE TABLE IF NOT EXISTS control_dispatch_gate_v1(singleton INTEGER PRIMARY KEY CHECK(singleton=1));
`

// M01: install only after both tenant_id and lock_epoch exist. All three
// producers (V1, parent dispatch and V2) insert one holder in a write
// transaction. The existing partial unique index admits only one winner.
// A covering index finds the previous high water mark, skipping at most
// the new row. Failed transactions, retries and same-task session rollovers
// never consume a generation. Existing rows are not renumbered.
const deviceLockEpochSchema = `
CREATE INDEX IF NOT EXISTS idx_control_tasks_device_epoch
 ON control_tasks(device_id,tenant_id,lock_epoch);
CREATE TRIGGER IF NOT EXISTS control_device_lock_epoch_v1
 AFTER INSERT ON control_tasks
 WHEN NEW.status IN ('QUEUED','RUNNING','PAUSED_FOR_HUMAN')
 BEGIN
  UPDATE control_tasks SET lock_epoch=MAX(NEW.lock_epoch,COALESCE((
   SELECT t.lock_epoch+1 FROM control_tasks t
   WHERE t.device_id=NEW.device_id AND t.tenant_id=NEW.tenant_id AND t.rowid<>NEW.rowid
   ORDER BY t.lock_epoch DESC LIMIT 1
  ),1)) WHERE rowid=NEW.rowid;
  -- Leave one exact signed integer for the guarded cancellation update.
  SELECT RAISE(ABORT,'LOCK_EPOCH_EXHAUSTED') FROM control_tasks
   WHERE rowid=NEW.rowid AND (typeof(lock_epoch)<>'integer' OR lock_epoch>=9223372036854775807);
 END;
`

//go:embed flywheel_schema.sql
var flywheelSchema string

//go:embed orchestration_schema.sql
var orchestrationSchema string

// All physical connections, including those recreated by database/sql, must
// get connection-local settings. A URI avoids interpreting a filename as DSN options.
func controlDSN(path string) (string, error) {
	abs, err := filepath.Abs(path)
	if err != nil {
		return "", err
	}
	p := filepath.ToSlash(abs)
	if !strings.HasPrefix(p, "/") {
		p = "/" + p
	}
	u := url.URL{Scheme: "file", Path: p}
	q := url.Values{}
	for _, v := range []string{"busy_timeout(5000)", "journal_mode(WAL)", "synchronous(NORMAL)", "temp_store(MEMORY)", "foreign_keys(ON)"} {
		q.Add("_pragma", v)
	}
	u.RawQuery = q.Encode()
	return u.String(), nil
}

type controlStore struct {
	db   *sql.DB
	aead cipher.AEAD
}

func openControlStore(ctx context.Context, path, key string) (*controlStore, error) {
	if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
		return nil, err
	}
	if f, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE, 0600); err != nil {
		return nil, err
	} else if err = f.Close(); err != nil {
		return nil, err
	}
	dsn, err := controlDSN(path)
	if err != nil {
		return nil, err
	}
	db, err := sql.Open("sqlite", dsn)
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1)
	db.SetMaxIdleConns(1)
	fail := func(err error) (*controlStore, error) {
		_ = db.Close()
		return nil, err
	}
	var mode string
	if err := db.QueryRowContext(ctx, "PRAGMA journal_mode").Scan(&mode); err != nil {
		return fail(err)
	}
	if mode != "wal" {
		return fail(fmt.Errorf("unexpected control database journal mode %q", mode))
	}
	// Both old and new table setup are atomic. No existing rows are rewritten.
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		return fail(err)
	}
	if _, err = tx.ExecContext(ctx, controlSchema); err == nil {
		_, err = tx.ExecContext(ctx, flywheelSchema)
	}
	if err == nil {
		_, err = tx.ExecContext(ctx, orchestrationSchema)
	}
	if err == nil {
		_, err = tx.ExecContext(ctx, runUploadSchema)
	}
	if err != nil {
		_ = tx.Rollback()
		return fail(err)
	}
	if err = tx.Commit(); err != nil {
		return fail(err)
	}
	if err = migrateControlTasksDeviceCancel(ctx, db); err != nil {
		return fail(err)
	}
	if err = repairLegacyTaskForeignKeys(ctx, db); err != nil {
		return fail(err)
	}
	if err = ensureTenantSchema(ctx, db); err != nil {
		return fail(err)
	}
	// Additive, nullable provenance: pre-upgrade terminal rows remain unknown.
	// Only Relay writes these fields on the same update as the terminal transition.
	if err = ensureColumn(ctx, db, "control_tasks", "terminal_source",
		`TEXT CHECK(terminal_source IN ('authenticated_device_state','device_terminal_feedback','relay_queue_expiry','relay_claim_expiry','relay_hold_timeout','device_cancel'))`); err != nil {
		return fail(err)
	}
	if err = ensureColumn(ctx, db, "control_tasks", "terminal_at", "INTEGER CHECK(terminal_at > 0)"); err != nil {
		return fail(err)
	}
	// M01 (v4.4): device lock generation + per-step side-effect state. Pure additive
	// columns with defaults so an old Relay binary keeps working after the upgrade.
	if err = ensureColumn(ctx, db, "control_tasks", "lock_epoch", "INTEGER NOT NULL DEFAULT 1"); err != nil {
		return fail(err)
	}
	if err = ensureColumn(ctx, db, "control_tasks", "side_effect_state", "TEXT NOT NULL DEFAULT 'NOT_ISSUED'"); err != nil {
		return fail(err)
	}
	if _, err = db.ExecContext(ctx, `CREATE INDEX IF NOT EXISTS idx_control_tasks_device_active
 ON control_tasks(device_id, tenant_id, status)`); err != nil {
		return fail(err)
	}
	// M02 (v4.4): cancel idempotency dedupe so a crashed retry can never double-issue
	// a side effect. Keyed per tenant+device+key exactly as 04_DATABASE_MIGRATIONS.
	if _, err = db.ExecContext(ctx, `CREATE TABLE IF NOT EXISTS control_task_cancel_idempotency (
    tenant_id        TEXT    NOT NULL,
    device_id        TEXT    NOT NULL,
    idempotency_key  TEXT    NOT NULL,
    task_id          TEXT    NOT NULL,
    result_status    TEXT    NOT NULL,
    lock_epoch       INTEGER NOT NULL,
    created_at       INTEGER NOT NULL,
    response_json    TEXT    NOT NULL DEFAULT '',
    PRIMARY KEY (tenant_id, device_id, idempotency_key)
) WITHOUT ROWID`); err != nil {
		return fail(err)
	}
	if err = ensureColumn(ctx, db, "control_task_cancel_idempotency", "response_json", "TEXT NOT NULL DEFAULT ''"); err != nil {
		return fail(err)
	}
	if _, err = db.ExecContext(ctx, `CREATE INDEX IF NOT EXISTS control_task_cancel_idem_time
 ON control_task_cancel_idempotency(created_at)`); err != nil {
		return fail(err)
	}
	// M03 (v4.4 C05-1): decouple the long-lived user task from a single inference
	// session. control_user_tasks tracks the user task across session rollovers;
	// control_plan_v2_handoff (04_DATABASE_MIGRATIONS M03) persists the checkpoint
	// handoff so a 2048-step / 8h session expiry never terminates a still-active task.
	if _, err = db.ExecContext(ctx, `CREATE TABLE IF NOT EXISTS control_user_tasks (
 user_task_id TEXT PRIMARY KEY, device_id TEXT NOT NULL, tenant_id TEXT NOT NULL,
 active_session_id TEXT NOT NULL, session_epoch INTEGER NOT NULL DEFAULT 1,
 user_goal_revision INTEGER NOT NULL DEFAULT 1, status TEXT NOT NULL DEFAULT 'ACTIVE',
 goal_tree_json TEXT NOT NULL DEFAULT '{}' CHECK(json_valid(goal_tree_json)),
 evidence_json TEXT NOT NULL DEFAULT '[]' CHECK(json_valid(evidence_json)),
 created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL
)`); err != nil {
		return fail(err)
	}
	if _, err = db.ExecContext(ctx, `CREATE TABLE IF NOT EXISTS control_plan_v2_handoff (
 task_id TEXT NOT NULL REFERENCES control_tasks(id) ON DELETE CASCADE,
 session_seq INTEGER NOT NULL,
 last_checkpoint_id TEXT NOT NULL,
 goal_tree_json TEXT NOT NULL CHECK(json_valid(goal_tree_json)),
 verified_facts_json TEXT NOT NULL CHECK(json_valid(verified_facts_json)),
 research_state_json TEXT NOT NULL DEFAULT '{}' CHECK(json_valid(research_state_json)),
 uncertain_writes TEXT NOT NULL DEFAULT '[]' CHECK(json_valid(uncertain_writes)),
 created_at INTEGER NOT NULL,
 PRIMARY KEY (task_id, session_seq)
) WITHOUT ROWID`); err != nil {
		return fail(err)
	}
	// v4.4 C09-2: cross-step research state (card M04 control_research_state) so a
	// step that hits its token budget yields resumable progress. Additive.
	if _, err = db.ExecContext(ctx, `CREATE TABLE IF NOT EXISTS control_research_state (
 user_task_id TEXT NOT NULL, phase_id TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'ACTIVE',
 subgoals_json TEXT NOT NULL DEFAULT '[]' CHECK(json_valid(subgoals_json)),
 findings_json TEXT NOT NULL DEFAULT '[]' CHECK(json_valid(findings_json)),
 citations_json TEXT NOT NULL DEFAULT '[]' CHECK(json_valid(citations_json)),
 tokens_used INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,
 PRIMARY KEY (user_task_id, phase_id)
) WITHOUT ROWID`); err != nil {
		return fail(err)
	}
	if err = ensureGeneralFlywheelSchema(ctx, db); err != nil {
		return fail(err)
	}
	// The authentication triggers require tenant columns, and the issued
	// answer FK requires the observed-result schema. Never adopt old claims.
	tx, err = db.BeginTx(ctx, nil)
	if err != nil {
		return fail(err)
	}
	if _, err = tx.ExecContext(ctx, deviceLockEpochSchema+generalGuardAuditSchema+scopedGeneralSchema+claimReceiptSchema+pauseReceiptSchema+observedIssueSchema+planV2Schema+researchCleanupSchema); err != nil {
		_ = tx.Rollback()
		return fail(err)
	}
	if err = tx.Commit(); err != nil {
		return fail(err)
	}
	// Keep the original 15-step CHECKs intact for rollback. Extended rows
	// record the full step separately; a v1 reader sees a saturated counter.
	for _, table := range []string{"control_plan_v2", "control_general_guard_audit"} {
		if err = ensureColumn(ctx, db, table, "step_no_v2", "INTEGER CHECK(step_no_v2 BETWEEN 16 AND 30)"); err != nil {
			return fail(err)
		}
	}
	// Strict tenant + device isolation columns on L2 memory demos (additive, zero table rebuild).
	if err = ensureColumn(ctx, db, "control_memory_demos", "tenant_id", "TEXT NOT NULL DEFAULT ''"); err != nil {
		return fail(err)
	}
	if err = ensureColumn(ctx, db, "control_memory_demos", "device_id", "TEXT NOT NULL DEFAULT ''"); err != nil {
		return fail(err)
	}
	if _, err = db.ExecContext(ctx, `CREATE INDEX IF NOT EXISTS memory_demos_scoped_recall
 ON control_memory_demos(tenant_id, device_id, package_name, intent, status, confidence DESC, updated_at DESC)`); err != nil {
		return fail(err)
	}
	if err = ensureKnowledgeSchema(ctx, db); err != nil {
		return fail(err)
	}
	if err = ensureStopEvidenceSchema(ctx, db); err != nil {
		return fail(err)
	}
	password := sha256.Sum256([]byte("mika-control-workflows-v1:" + key))
	block, err := aes.NewCipher(password[:])
	if err != nil {
		return fail(err)
	}
	aead, err := cipher.NewGCM(block)
	if err != nil {
		return fail(err)
	}
	store := &controlStore{db: db, aead: aead}
	if err := (&controlPlane{store: store}).ensureDeviceIdentitySchema(ctx); err != nil {
		return fail(err)
	}
	if err := verifySchemaForeignKeyTargets(ctx, db); err != nil {
		return fail(err)
	}
	return store, nil
}

func (s *controlStore) protect(contract workflowContract) ([]byte, error) {
	raw, err := json.Marshal(contract)
	if err != nil {
		return nil, err
	}
	nonce := make([]byte, s.aead.NonceSize())
	if _, err := rand.Read(nonce); err != nil {
		return nil, err
	}
	return s.aead.Seal(nonce, nonce, raw, workflowAAD(contract.ID, contract.Version)), nil
}

func (s *controlStore) unprotect(id string, version int, raw []byte) (workflowContract, error) {
	var contract workflowContract
	n := s.aead.NonceSize()
	if len(raw) < n {
		return contract, fmt.Errorf("encrypted contract is truncated")
	}
	result, err := s.aead.Open(nil, raw[:n], raw[n:], workflowAAD(id, version))
	if err != nil {
		return contract, err
	}
	err = json.Unmarshal(result, &contract)
	return contract, err
}

func workflowAAD(id string, version int) []byte {
	return []byte(fmt.Sprintf("%s/%d", id, version))
}

// columnsOf lists a table's column names in declaration order (pragma table_info).
func columnsOf(ctx context.Context, tx *sql.Tx, table string) ([]string, error) {
	rows, err := tx.QueryContext(ctx, `SELECT name FROM pragma_table_info(?) ORDER BY cid`, table)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []string
	for rows.Next() {
		var n string
		if err := rows.Scan(&n); err != nil {
			return nil, err
		}
		out = append(out, n)
	}
	return out, rows.Err()
}

// migrateControlTasksDeviceCancel widens the terminal_source CHECK to admit the
// protocol-locked 'device_cancel' provenance. SQLite cannot ALTER a CHECK, so an
// pre-v4.4 table is rebuilt once (rename / create / copy intersection / drop) with
// foreign keys off; tenant columns, triggers and indexes are (re)created by the
// later idempotent migration steps. Fresh databases get the wide CHECK directly
// from ensureColumn and never enter the rebuild path.
func migrateControlTasksDeviceCancel(ctx context.Context, db *sql.DB) error {
	var schema string
	if err := db.QueryRowContext(ctx, `SELECT COALESCE(sql,'') FROM sqlite_master
 WHERE type='table' AND name='control_tasks'`).Scan(&schema); err != nil {
		return err
	}
	// An interrupted pre-v4.4 rebuild can leave triggers on OTHER tables pointing
	// at the temporary rename target. Drop them by name; the idempotent schema
	// blocks later in openControlStore recreate them with correct bodies.
	staleRows, err := db.QueryContext(ctx, `SELECT name FROM sqlite_master
 WHERE type='trigger' AND sql LIKE '%control_tasks_v43_pre_cancel%'`)
	if err != nil {
		return err
	}
	var stale []string
	for staleRows.Next() {
		var n string
		if err := staleRows.Scan(&n); err != nil {
			staleRows.Close()
			return err
		}
		stale = append(stale, n)
	}
	staleRows.Close()
	if err := staleRows.Err(); err != nil {
		return err
	}
	for _, n := range stale {
		if _, err := db.ExecContext(ctx, `DROP TRIGGER IF EXISTS "`+n+`"`); err != nil {
			return err
		}
	}
	if schema == "" || strings.Contains(schema, "'device_cancel'") || !strings.Contains(schema, "terminal_source") {
		return nil
	}
	// Pin one connection: foreign_keys is per-connection and a no-op inside a
	// transaction, so it must be set before BeginTx on the very same conn.
	conn, err := db.Conn(ctx)
	if err != nil {
		return err
	}
	defer conn.Close()
	if _, err := conn.ExecContext(ctx, `PRAGMA foreign_keys=OFF`); err != nil {
		return err
	}
	defer func() { _, _ = conn.ExecContext(context.Background(), `PRAGMA foreign_keys=ON`) }()
	tx, err := conn.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	// Build the widened table under a temporary name, copy, drop the old table
	// (its attached triggers/indexes go with it; schema blocks recreate them),
	// then rename the temp into place. Renaming a table nothing references yet
	// avoids SQLite's mid-rename trigger revalidation entirely.
	if _, err := tx.ExecContext(ctx, `CREATE TABLE control_tasks_v44_new (
	id TEXT PRIMARY KEY, device_id TEXT NOT NULL REFERENCES control_devices(id), request_id TEXT NOT NULL,
	request_hash TEXT NOT NULL, workflow_id TEXT NOT NULL, workflow_version INTEGER NOT NULL,
	input TEXT NOT NULL, status TEXT NOT NULL, created_at INTEGER NOT NULL, claimed_at INTEGER, claim_id TEXT,
	quota_day TEXT NOT NULL, step_count INTEGER NOT NULL DEFAULT 0,
	tenant_id TEXT NOT NULL DEFAULT 'default',
	terminal_source TEXT CHECK(terminal_source IN ('authenticated_device_state','device_terminal_feedback','relay_queue_expiry','relay_claim_expiry','relay_hold_timeout','device_cancel')),
	terminal_at INTEGER CHECK(terminal_at > 0),
	lock_epoch INTEGER NOT NULL DEFAULT 1,
	side_effect_state TEXT NOT NULL DEFAULT 'NOT_ISSUED',
	FOREIGN KEY (workflow_id, workflow_version) REFERENCES control_workflows(id, version),
	UNIQUE (device_id, request_id)
)`); err != nil {
		return err
	}
	oldCols, err := columnsOf(ctx, tx, "control_tasks")
	if err != nil {
		return err
	}
	newCols, err := columnsOf(ctx, tx, "control_tasks_v44_new")
	if err != nil {
		return err
	}
	inNew := map[string]bool{}
	for _, c := range newCols {
		inNew[c] = true
	}
	var common []string
	for _, c := range oldCols {
		if inNew[c] {
			common = append(common, c)
		}
	}
	joined := strings.Join(common, ",")
	if _, err := tx.ExecContext(ctx, `INSERT INTO control_tasks_v44_new (`+joined+`) SELECT `+joined+` FROM control_tasks`); err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx, `DROP TABLE control_tasks`); err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx, `ALTER TABLE control_tasks_v44_new RENAME TO control_tasks`); err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx, `CREATE UNIQUE INDEX IF NOT EXISTS control_device_task_mutex ON control_tasks(device_id)
 WHERE status IN ('QUEUED','RUNNING','PAUSED_FOR_HUMAN')`); err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx, `CREATE INDEX IF NOT EXISTS control_quota_lookup ON control_tasks(device_id, quota_day)`); err != nil {
		return err
	}
	return tx.Commit()
}
