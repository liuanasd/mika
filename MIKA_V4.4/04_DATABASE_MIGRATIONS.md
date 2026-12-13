# 04. 可执行 SQLite 数据库迁移与回滚手册（v4.4）

> 本文件所有 SQL 均基于 `companions/relay/control_store.go`、`plan_v2_session.go`、`trainer_store.go`、`tenant_migrate.go` 的**真实表名与列名**编写，采用 `ensureColumn` + `CREATE TABLE IF NOT EXISTS` 幂等模式，可直接集成进 `openControlStore` 并在生产 WAL 库安全运行。

## 1. 迁移总览（全部向后兼容，禁止删除/改名旧列）

| 迁移编号 | 涉及真实表 | 改动内容 | 所属施工卡 |
|---|---|---|---|
| M01 | `control_tasks` | 新增 `lock_epoch INTEGER NOT NULL DEFAULT 1`、`side_effect_state TEXT NOT NULL DEFAULT 'NOT_ISSUED'` | C03-1 |
| M02 | `control_task_cancel_idempotency` `[NEW]` | 取消请求幂等去重表（主键 `tenant_id, device_id, idempotency_key`） | C03-2 |
| M03 | `control_plan_v2_handoff` `[NEW]` | 跨会话续接检查点表（解耦 2048 步/8h 单会话与长用户任务） | C05-1 |
| M04 | `control_devices` | 新增 `public_key_b64 TEXT NOT NULL DEFAULT ''` 与 `control_enrollment_challenges` 表（受信任零门槛首装） | C02-2 |
| M05 | `trainer_daily_jobs` `[NEW]`、`control_trainer_assets` | 新增每日作业幂等防重表；`control_trainer_assets` 新增 `content_sha256 TEXT NOT NULL DEFAULT ''`、`source_tier TEXT NOT NULL DEFAULT 'runtime'` | C10-1, C10-2 |

## 2. 可执行幂等 SQL 块

### M01 & M02：设备锁代次、不确定副作用与取消幂等（`control_store.go` / `tenant_migrate.go`）

在 Go 中通过已有的 `ensureColumn(ctx, db, table, col, decl)` 执行列新增（防重复 `ALTER TABLE` 报错）：

```go
// 在 openControlStore 初始化迁移中调用：
lockCols := []struct{ table, col, decl string }{
    {"control_tasks", "lock_epoch", "INTEGER NOT NULL DEFAULT 1"},
    {"control_tasks", "side_effect_state", "TEXT NOT NULL DEFAULT 'NOT_ISSUED'"},
    {"control_tasks", "terminal_source", "TEXT NOT NULL DEFAULT ''"},
    {"control_tasks", "terminal_at", "INTEGER NOT NULL DEFAULT 0"},
}
for _, c := range lockCols {
    if err := ensureColumn(ctx, db, c.table, c.col, c.decl); err != nil {
        return err
    }
}
```

配套建表 SQL（幂等）：

```sql
CREATE TABLE IF NOT EXISTS control_task_cancel_idempotency (
    tenant_id        TEXT    NOT NULL,
    device_id        TEXT    NOT NULL,
    idempotency_key  TEXT    NOT NULL,
    task_id          TEXT    NOT NULL,
    result_status    TEXT    NOT NULL,
    lock_epoch       INTEGER NOT NULL,
    created_at       INTEGER NOT NULL,
    PRIMARY KEY (tenant_id, device_id, idempotency_key)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS control_task_cancel_idem_time
    ON control_task_cancel_idempotency(created_at);
```

### M03：跨会话续接表（`plan_v2_session.go`）

```sql
CREATE TABLE IF NOT EXISTS control_plan_v2_handoff (
    task_id             TEXT    NOT NULL REFERENCES control_tasks(id) ON DELETE CASCADE,
    session_seq         INTEGER NOT NULL,
    last_checkpoint_id  TEXT    NOT NULL,
    goal_tree_json      TEXT    NOT NULL CHECK(json_valid(goal_tree_json)),
    verified_facts_json TEXT    NOT NULL CHECK(json_valid(verified_facts_json)),
    research_state_json TEXT    NOT NULL DEFAULT '{}' CHECK(json_valid(research_state_json)),
    uncertain_writes    TEXT    NOT NULL DEFAULT '[]' CHECK(json_valid(uncertain_writes)),
    created_at          INTEGER NOT NULL,
    PRIMARY KEY (task_id, session_seq)
) WITHOUT ROWID;
```

### M04：受信任首装公钥与一次性挑战表（`control_store.go`）

Go `ensureColumn`：`ensureColumn(ctx, db, "control_devices", "public_key_b64", "TEXT NOT NULL DEFAULT ''")`

```sql
CREATE TABLE IF NOT EXISTS control_enrollment_challenges (
    challenge_id   TEXT    PRIMARY KEY,
    tenant_id      TEXT    NOT NULL,
    device_id      TEXT    NOT NULL REFERENCES control_devices(id) ON DELETE CASCADE,
    nonce_hex      TEXT    NOT NULL,
    expires_at     INTEGER NOT NULL,
    consumed_at    INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS control_enrollment_exp
    ON control_enrollment_challenges(expires_at);
```

### M05：私有每日学习幂等作业表与资产摘要列（`trainer_store.go`）

Go `ensureColumn`：
- `ensureColumn(ctx, db, "control_trainer_assets", "content_sha256", "TEXT NOT NULL DEFAULT ''")`
- `ensureColumn(ctx, db, "control_trainer_assets", "source_tier", "TEXT NOT NULL DEFAULT 'runtime'")`

```sql
CREATE TABLE IF NOT EXISTS trainer_daily_jobs (
    id                INTEGER PRIMARY KEY AUTOINCREMENT,
    tenant_id         TEXT    NOT NULL,
    window_start      INTEGER NOT NULL,
    window_end        INTEGER NOT NULL CHECK(window_end > window_start AND window_end - window_start <= 86400),
    profile_hash      TEXT    NOT NULL,
    kind              TEXT    NOT NULL CHECK(kind IN ('knowledge', 'strategies', 'daily_report')),
    extractor_version TEXT    NOT NULL,
    status            TEXT    NOT NULL CHECK(status IN ('dry_run', 'submitted', 'failed', 'zero_sample')),
    sample_count      INTEGER NOT NULL DEFAULT 0,
    cursor_token      TEXT    NOT NULL DEFAULT '',
    created_at        INTEGER NOT NULL,
    updated_at        INTEGER NOT NULL,
    UNIQUE(tenant_id, window_start, window_end, profile_hash, kind, extractor_version)
);
CREATE INDEX IF NOT EXISTS trainer_daily_jobs_window
    ON trainer_daily_jobs(tenant_id, window_start, status);
```

## 3. 生产迁移前在线备份与回滚步骤

1. **升级前在线一致备份**（严禁直接 `cp` 活动 `.db` 文件）：
   ```bash
   sqlite3 /mika-relay/data/control.db ".backup '/mika-relay/backups/control_$(date -u +%Y%m%dT%H%M%SZ).db'"
   sqlite3 /mika-relay/backups/control_*.db "PRAGMA quick_check;" | tail -n 1
   ```
   必须输出 `ok` 才允许启动新 Relay。
2. **回滚原则**：
   - 所有 M01–M05 均为纯增量列/新表，**旧版 Relay 二进制在升级后可直接启动且忽略新列/新表**。
   - **禁止用旧备份 `.db` 覆盖线上新产生的业务数据**；回滚只需切回旧 Relay 二进制并验证 `PRAGMA quick_check;` = `ok`。
