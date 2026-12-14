package main

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"fmt"
	"strings"
)

// The first device_cancel migration renamed the parent before replacing it.
// Modern SQLite rewrote REFERENCES even with foreign_keys=OFF. Recreating
// triggers alone left the original children pointing at the dropped parent.
const legacyTaskParent = "control_tasks_v43_pre_cancel"

func repairLegacyTaskForeignKeys(ctx context.Context, db *sql.DB) (err error) {
	var affected bool
	if err = db.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM sqlite_schema
 WHERE type='table' AND instr(sql,?)>0)`, legacyTaskParent).Scan(&affected); err != nil || !affected {
		return err
	}

	// foreign_keys is connection-local and cannot be changed in a transaction.
	// Discard the physical connection if enforcement cannot be verified afterward.
	conn, err := db.Conn(ctx)
	if err != nil {
		return err
	}
	defer conn.Close()
	setFK := func(ctx context.Context, on bool) error {
		pragma := "PRAGMA foreign_keys=OFF"
		if on {
			pragma = "PRAGMA foreign_keys=ON"
		}
		if _, e := conn.ExecContext(ctx, pragma); e != nil {
			return e
		}
		var enabled bool
		if e := conn.QueryRowContext(ctx, "PRAGMA foreign_keys").Scan(&enabled); e != nil {
			return e
		}
		if enabled != on {
			return errors.New("unexpected task migration foreign_keys setting")
		}
		return nil
	}
	defer func() {
		if e := setFK(context.Background(), true); e != nil {
			_ = conn.Raw(func(any) error { return driver.ErrBadConn })
			err = errors.Join(err, e)
		}
	}()
	if err = setFK(ctx, false); err != nil {
		return err
	}
	tx, err := conn.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()

	var oldExists bool
	if err = tx.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM sqlite_schema WHERE name=? COLLATE NOCASE)", legacyTaskParent).Scan(&oldExists); err != nil {
		return err
	}
	if oldExists {
		return errors.New("refusing to replace an existing legacy task parent")
	}
	for _, table := range []string{
		"control_steps", "control_feedback", "control_general_routes", "control_general_dispatch_entries",
		"control_task_user_ratings", "control_general_scope_pins", "control_v1_claim_receipts", "control_plan_v2",
	} {
		if err = repairTaskChild(ctx, tx, table); err != nil {
			return fmt.Errorf("repair task foreign key in %s: %w", table, err)
		}
	}
	// foreign_key_check alone misses an empty table referencing a missing parent.
	var broken bool
	if err = tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM sqlite_schema s,
 pragma_foreign_key_list(s.name) f WHERE s.type='table' AND f."table"=? COLLATE NOCASE)
 OR EXISTS(SELECT 1 FROM pragma_foreign_key_check)`, legacyTaskParent).Scan(&broken); err != nil {
		return err
	}
	if broken {
		return errors.New("task foreign key repair failed integrity check")
	}
	var check string
	if err = tx.QueryRowContext(ctx, "PRAGMA quick_check(1)").Scan(&check); err != nil {
		return err
	}
	if check != "ok" {
		return errors.New("task foreign key repair failed quick_check")
	}
	return tx.Commit()
}

// Only rewrite a single proven task_id -> legacy(id) edge. Preserve the entire
// deployed DDL, including additive columns, CHECKs, other FKs and delete rules.
func repairTaskChild(ctx context.Context, tx *sql.Tx, table string) error {
	var ddl string
	err := tx.QueryRowContext(ctx, `SELECT sql FROM sqlite_schema WHERE type='table'
 AND name=? AND EXISTS(SELECT 1 FROM pragma_foreign_key_list(?)
 WHERE "table"=? AND "from"='task_id' AND "to"='id')`, table, table, legacyTaskParent).Scan(&ddl)
	if errors.Is(err, sql.ErrNoRows) {
		return nil
	}
	if err != nil {
		return err
	}
	if strings.Count(ddl, legacyTaskParent) != 1 {
		return errors.New("ambiguous task parent in child schema")
	}
	var orphan bool
	if err = tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM `+table+` c
 WHERE NOT EXISTS(SELECT 1 FROM control_tasks t WHERE t.id=c.task_id))`).Scan(&orphan); err != nil {
		return err
	}
	if orphan {
		return errors.New("orphan task child; not repairing")
	}

	// DROP removes attached triggers and explicit indexes. Restore in original
	// creation order only after copying, so historical rows cannot fire triggers.
	rows, err := tx.QueryContext(ctx, `SELECT sql FROM sqlite_schema WHERE tbl_name=?
 AND type IN ('trigger','index') AND sql IS NOT NULL ORDER BY rowid`, table)
	if err != nil {
		return err
	}
	defer rows.Close()
	var objects []string
	for rows.Next() {
		var statement string
		if err = rows.Scan(&statement); err != nil {
			return err
		}
		objects = append(objects, statement)
	}
	if err = rows.Err(); err != nil {
		return err
	}
	cols, err := columnsOf(ctx, tx, table)
	if err != nil {
		return err
	}
	differences := []string{"c.rowid IS NULL"}
	for i, col := range cols {
		cols[i] = `"` + strings.ReplaceAll(col, `"`, `""`) + `"`
		differences = append(differences, fmt.Sprintf(
			"typeof(c.%[1]s)<>typeof(s.%[1]s) OR c.%[1]s COLLATE BINARY IS NOT s.%[1]s", cols[i]))
	}
	fields := strings.Join(cols, ",")

	// Stage one child at a time in the WAL-backed main database (temp_store
	// is MEMORY). Never rename a referenced table, even transiently: grandchildren,
	// views and triggers on other tables must keep their original bindings.
	// Affinity-free staging fields preserve each value's SQLite storage class.
	if _, err = tx.ExecContext(ctx, "CREATE TABLE main.mika_task_fk_stage(saved_rowid INTEGER PRIMARY KEY,"+fields+")"); err != nil {
		return err
	}
	// Both copies are all-or-nothing. With temp_store=MEMORY, default ABORT
	// can journal a table's worth of pages just to undo one INSERT statement.
	// ROLLBACK uses the enclosing migration transaction instead.
	if _, err = tx.ExecContext(ctx, "INSERT OR ROLLBACK INTO main.mika_task_fk_stage SELECT rowid,* FROM "+table); err != nil {
		return err
	}
	if _, err = tx.ExecContext(ctx, "DROP TABLE "+table); err != nil {
		return err
	}
	if _, err = tx.ExecContext(ctx, strings.Replace(ddl, legacyTaskParent, "control_tasks", 1)); err != nil {
		return err
	}
	if _, err = tx.ExecContext(ctx, "INSERT OR ROLLBACK INTO "+table+"(rowid,"+fields+") SELECT * FROM main.mika_task_fk_stage"); err != nil {
		return err
	}
	var same bool
	if err = tx.QueryRowContext(ctx, `SELECT (SELECT count(*) FROM `+table+`)=(SELECT count(*) FROM main.mika_task_fk_stage)
 AND NOT EXISTS(SELECT 1 FROM main.mika_task_fk_stage s LEFT JOIN `+table+` c ON c.rowid=s.saved_rowid
 WHERE `+strings.Join(differences, " OR ")+")").Scan(&same); err != nil {
		return err
	}
	if !same {
		return errors.New("task child rows changed")
	}
	if _, err = tx.ExecContext(ctx, "DROP TABLE main.mika_task_fk_stage"); err != nil {
		return err
	}
	for _, statement := range objects {
		if _, err = tx.ExecContext(ctx, statement); err != nil {
			return err
		}
	}
	return nil
}

// verifySchemaForeignKeyTargets performs a millisecond-level metadata-only check
// on startup to confirm no table references a non-existent parent table. It does
// not run a full-DB PRAGMA foreign_key_check on routine startup so legacy rows
// cannot block boot or spike memory above the 64 MiB limit.
func verifySchemaForeignKeyTargets(ctx context.Context, db *sql.DB) error {
	var child, parent string
	err := db.QueryRowContext(ctx, `SELECT s.name, f."table"
 FROM sqlite_schema s, pragma_foreign_key_list(s.name) f
 WHERE s.type='table'
   AND NOT EXISTS(SELECT 1 FROM sqlite_schema p WHERE p.type='table' AND p.name=f."table" COLLATE NOCASE)
 LIMIT 1`).Scan(&child, &parent)
	if errors.Is(err, sql.ErrNoRows) {
		return nil
	}
	if err != nil {
		return err
	}
	return fmt.Errorf("dangling foreign key metadata: table %s references missing parent %s", child, parent)
}
