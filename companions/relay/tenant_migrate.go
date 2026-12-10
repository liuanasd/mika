package main

import (
	"context"
	"database/sql"
	"fmt"
	"strings"
)

const tenantSchema = `-- Additive tenant + L3 isolation. Idempotent via openControlStore ensureTenantColumns.
CREATE TABLE IF NOT EXISTS control_tenants (
 id TEXT PRIMARY KEY NOT NULL CHECK(length(id)>0 AND length(id)<=64),
 display_name TEXT NOT NULL DEFAULT '',
 created_at INTEGER NOT NULL DEFAULT (CAST(strftime('%s','now') AS INTEGER))
);
INSERT OR IGNORE INTO control_tenants(id, display_name) VALUES('default','Default tenant');
CREATE TABLE IF NOT EXISTS l3_tenant_memories (
 id TEXT PRIMARY KEY NOT NULL,
 tenant_id TEXT NOT NULL,
 memory_key TEXT NOT NULL CHECK(length(memory_key) BETWEEN 1 AND 64),
 memory_value TEXT NOT NULL CHECK(json_valid(memory_value) AND json_type(memory_value)='object'),
 created_at INTEGER NOT NULL DEFAULT (CAST(strftime('%s','now') AS INTEGER)),
 updated_at INTEGER NOT NULL DEFAULT (CAST(strftime('%s','now') AS INTEGER)),
 CHECK(length(tenant_id)>0 AND tenant_id != 'global'),
 UNIQUE(tenant_id, memory_key)
);
CREATE INDEX IF NOT EXISTS l3_tenant_memories_tenant ON l3_tenant_memories(tenant_id, updated_at DESC);
`

func tableHasColumn(ctx context.Context, db *sql.DB, table, column string) (bool, error) {
	rows, err := db.QueryContext(ctx, "PRAGMA table_info("+table+")")
	if err != nil {
		return false, err
	}
	defer rows.Close()
	for rows.Next() {
		var cid int
		var name, ctype string
		var notnull, pk int
		var dflt sql.NullString
		if err = rows.Scan(&cid, &name, &ctype, &notnull, &dflt, &pk); err != nil {
			return false, err
		}
		if name == column {
			return true, nil
		}
	}
	return false, rows.Err()
}

func ensureColumn(ctx context.Context, db *sql.DB, table, column, decl string) error {
	ok, err := tableHasColumn(ctx, db, table, column)
	if err != nil || ok {
		return err
	}
	_, err = db.ExecContext(ctx, fmt.Sprintf("ALTER TABLE %s ADD COLUMN %s %s", table, column, decl))
	return err
}

func ensureTenantSchema(ctx context.Context, db *sql.DB) error {
	if _, err := db.ExecContext(ctx, tenantSchema); err != nil {
		return err
	}
	userCols := []struct{ table, col, decl string }{
		{"control_users", "tenant_id", "TEXT NOT NULL DEFAULT 'default'"},
		{"control_devices", "tenant_id", "TEXT NOT NULL DEFAULT 'default'"},
		{"control_invites", "tenant_id", "TEXT NOT NULL DEFAULT 'default'"},
		{"control_tasks", "tenant_id", "TEXT NOT NULL DEFAULT 'default'"},
		{"control_parent_tasks", "tenant_id", "TEXT NOT NULL DEFAULT 'default'"},
		{"golden_trajectories", "tenant_id", "TEXT NOT NULL DEFAULT 'global'"},
		{"completion_specs", "tenant_id", "TEXT NOT NULL DEFAULT 'global'"},
		{"error_taxonomy", "tenant_id", "TEXT NOT NULL DEFAULT 'global'"},
		{"exception_playbooks", "tenant_id", "TEXT NOT NULL DEFAULT 'global'"},
	}
	for _, c := range userCols {
		if err := ensureColumn(ctx, db, c.table, c.col, c.decl); err != nil {
			return fmt.Errorf("%s.%s: %w", c.table, c.col, err)
		}
	}
	backfills := []string{
		`UPDATE control_users SET tenant_id='default' WHERE tenant_id IS NULL OR tenant_id=''`,
		`UPDATE control_devices SET tenant_id='default' WHERE tenant_id IS NULL OR tenant_id=''`,
		`UPDATE control_invites SET tenant_id='default' WHERE tenant_id IS NULL OR tenant_id=''`,
		`UPDATE control_tasks SET tenant_id='default' WHERE tenant_id IS NULL OR tenant_id=''`,
		`UPDATE control_parent_tasks SET tenant_id='default' WHERE tenant_id IS NULL OR tenant_id=''`,
		`UPDATE golden_trajectories SET tenant_id='global' WHERE tenant_id IS NULL OR tenant_id=''`,
		`UPDATE completion_specs SET tenant_id='global' WHERE tenant_id IS NULL OR tenant_id=''`,
		`UPDATE error_taxonomy SET tenant_id='global' WHERE tenant_id IS NULL OR tenant_id=''`,
		`UPDATE exception_playbooks SET tenant_id='global' WHERE tenant_id IS NULL OR tenant_id=''`,
	}
	for _, q := range backfills {
		if _, err := db.ExecContext(ctx, q); err != nil {
			return err
		}
	}
	indexes := []string{
		`CREATE INDEX IF NOT EXISTS control_users_tenant ON control_users(tenant_id)`,
		`CREATE INDEX IF NOT EXISTS control_tasks_tenant ON control_tasks(tenant_id, device_id)`,
		`CREATE INDEX IF NOT EXISTS control_parent_tasks_tenant ON control_parent_tasks(tenant_id, device_id)`,
		`CREATE INDEX IF NOT EXISTS golden_trajectories_tenant ON golden_trajectories(tenant_id, workflow_id, app_package, page_anchor, status)`,
		`CREATE INDEX IF NOT EXISTS completion_specs_tenant ON completion_specs(tenant_id, workflow_id, app_package, page_anchor, status)`,
		`CREATE INDEX IF NOT EXISTS error_taxonomy_tenant ON error_taxonomy(tenant_id, workflow_id, app_package, page_anchor, status)`,
		`CREATE INDEX IF NOT EXISTS exception_playbooks_tenant ON exception_playbooks(tenant_id, workflow_id, app_package, page_anchor, status)`,
	}
	for _, q := range indexes {
		if _, err := db.ExecContext(ctx, q); err != nil {
			return err
		}
	}
	return nil
}

func validTenantID(id string) bool {
	id = strings.TrimSpace(id)
	if id == "" || len(id) > 64 || id == "global" {
		return false
	}
	return workflowIDPattern.MatchString(id)
}

func assetTenantFilter(tenantID string) (clause string, args []any) {
	if tenantID == "" {
		tenantID = "default"
	}
	return `tenant_id IN ('global', ?)`, []any{tenantID}
}
