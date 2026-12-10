-- Additive, idempotent migration. Each rule is local, versioned and manually approved.
CREATE TABLE IF NOT EXISTS completion_specs (
 id TEXT PRIMARY KEY NOT NULL, workflow_id TEXT NOT NULL, app_package TEXT NOT NULL,
 page_anchor TEXT NOT NULL, version INTEGER NOT NULL CHECK(version > 0),
 status TEXT NOT NULL DEFAULT 'candidate' CHECK(status IN ('candidate','canary','active','deprecated','stale')),
 spec_json TEXT NOT NULL CHECK(json_valid(spec_json) AND json_type(spec_json)='object'),
 source_cand_id TEXT, created_at INTEGER NOT NULL DEFAULT (CAST(strftime('%s','now') AS INTEGER)), approved_at INTEGER,
 CHECK(length(workflow_id)>0 AND length(app_package)>0 AND length(page_anchor)>0),
 CHECK(status NOT IN ('canary','active') OR approved_at IS NOT NULL),
 UNIQUE(workflow_id,app_package,page_anchor,version)
);
CREATE INDEX IF NOT EXISTS completion_specs_scope ON completion_specs(workflow_id,app_package,page_anchor,status,version DESC);
CREATE UNIQUE INDEX IF NOT EXISTS completion_specs_active ON completion_specs(workflow_id,app_package,page_anchor) WHERE status='active';
CREATE TABLE IF NOT EXISTS error_taxonomy (
 id TEXT PRIMARY KEY NOT NULL, workflow_id TEXT NOT NULL, app_package TEXT NOT NULL, page_anchor TEXT NOT NULL,
 error_code TEXT NOT NULL, category TEXT NOT NULL CHECK(category IN ('business','execution','contract')),
 fingerprint_json TEXT NOT NULL CHECK(json_valid(fingerprint_json) AND json_type(fingerprint_json)='object'),
 action_policy TEXT NOT NULL CHECK(action_policy IN ('stop_report','retry_local','fallback_slow','block_negative')),
 hint_text TEXT NOT NULL CHECK(length(hint_text) BETWEEN 1 AND 450), version INTEGER NOT NULL CHECK(version>0),
 status TEXT NOT NULL DEFAULT 'candidate' CHECK(status IN ('candidate','canary','active','deprecated','stale')),
 source_cand_id TEXT, created_at INTEGER NOT NULL DEFAULT (CAST(strftime('%s','now') AS INTEGER)), approved_at INTEGER,
 CHECK(length(workflow_id)>0 AND length(app_package)>0 AND length(page_anchor)>0 AND length(error_code)>0),
 CHECK(status NOT IN ('canary','active') OR approved_at IS NOT NULL),
 UNIQUE(workflow_id,app_package,page_anchor,error_code,version)
);
CREATE INDEX IF NOT EXISTS error_taxonomy_scope ON error_taxonomy(workflow_id,app_package,page_anchor,status,error_code,version DESC);
CREATE UNIQUE INDEX IF NOT EXISTS error_taxonomy_active ON error_taxonomy(workflow_id,app_package,page_anchor,error_code) WHERE status='active';
CREATE TABLE IF NOT EXISTS exception_playbooks (
 id TEXT PRIMARY KEY NOT NULL, workflow_id TEXT NOT NULL, app_package TEXT NOT NULL, page_anchor TEXT NOT NULL,
 exception_type TEXT NOT NULL CHECK(exception_type IN ('popup','ad','captcha','login_expired','risk_control','network')),
 fingerprint_json TEXT NOT NULL CHECK(json_valid(fingerprint_json) AND json_type(fingerprint_json)='object'),
 recovery_action TEXT NOT NULL CHECK(recovery_action IN ('dismiss_tap','back_retry','need_human','abort')),
 recovery_hint TEXT NOT NULL CHECK(length(recovery_hint) BETWEEN 1 AND 450), priority INTEGER NOT NULL DEFAULT 0,
 version INTEGER NOT NULL CHECK(version>0),
 status TEXT NOT NULL DEFAULT 'candidate' CHECK(status IN ('candidate','canary','active','deprecated','stale')),
 source_cand_id TEXT, created_at INTEGER NOT NULL DEFAULT (CAST(strftime('%s','now') AS INTEGER)), approved_at INTEGER,
 CHECK(length(workflow_id)>0 AND length(app_package)>0 AND length(page_anchor)>0),
 CHECK(status NOT IN ('canary','active') OR approved_at IS NOT NULL),
 CHECK(exception_type NOT IN ('captcha','risk_control','login_expired') OR recovery_action IN ('need_human','abort')),
 UNIQUE(workflow_id,app_package,page_anchor,exception_type,version)
);
CREATE INDEX IF NOT EXISTS exception_playbooks_scope ON exception_playbooks(workflow_id,app_package,page_anchor,status,priority DESC);
CREATE UNIQUE INDEX IF NOT EXISTS exception_playbooks_active ON exception_playbooks(workflow_id,app_package,page_anchor,exception_type) WHERE status='active';
CREATE TABLE IF NOT EXISTS golden_trajectories (
 id TEXT PRIMARY KEY NOT NULL, workflow_id TEXT NOT NULL, app_package TEXT NOT NULL,
 page_anchor TEXT NOT NULL, version INTEGER NOT NULL CHECK(version > 0),
 status TEXT NOT NULL DEFAULT 'candidate' CHECK(status IN ('candidate','canary','active','deprecated','stale')),
 trajectory_json TEXT NOT NULL CHECK(json_valid(trajectory_json) AND json_type(trajectory_json)='object'),
 source_cand_id TEXT, created_at INTEGER NOT NULL DEFAULT (CAST(strftime('%s','now') AS INTEGER)), approved_at INTEGER,
 CHECK(length(workflow_id)>0 AND length(app_package)>0 AND length(page_anchor)>0),
 CHECK(status NOT IN ('canary','active') OR approved_at IS NOT NULL),
 UNIQUE(workflow_id,app_package,page_anchor,version)
);
CREATE INDEX IF NOT EXISTS golden_trajectories_scope ON golden_trajectories(workflow_id,app_package,page_anchor,status,version DESC);
CREATE UNIQUE INDEX IF NOT EXISTS golden_trajectories_active ON golden_trajectories(workflow_id,app_package,page_anchor) WHERE status='active';
CREATE UNIQUE INDEX IF NOT EXISTS golden_trajectories_source ON golden_trajectories(source_cand_id) WHERE source_cand_id IS NOT NULL AND length(source_cand_id)>0;
CREATE UNIQUE INDEX IF NOT EXISTS completion_specs_source ON completion_specs(source_cand_id) WHERE source_cand_id IS NOT NULL AND length(source_cand_id)>0;
CREATE UNIQUE INDEX IF NOT EXISTS error_taxonomy_source ON error_taxonomy(source_cand_id) WHERE source_cand_id IS NOT NULL AND length(source_cand_id)>0;
CREATE UNIQUE INDEX IF NOT EXISTS exception_playbooks_source ON exception_playbooks(source_cand_id) WHERE source_cand_id IS NOT NULL AND length(source_cand_id)>0;
