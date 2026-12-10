-- Additive tenant + L3 isolation. Idempotent via openControlStore ensureTenantColumns.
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
