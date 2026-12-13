# 03. 双端逐字段锁死协议规范（v4.4）

> **硬性纪律**：所有新增字段必须先部署向后兼容 Relay，且**仅当客户端携带对应协商头/能力位时**才启用新字段。旧端未声明能力时，Relay 保持原响应格式不变。

## 1. 保留的既有 Plan V2 路由与头（严禁破坏）

- `GET /api/v1/auth/device`：`Authorization: Bearer <token>`, `X-Mika-Device-Fingerprint`, `X-Mika-Version-Code`, `X-Mika-Capabilities`
- `POST /api/v1/agent/step`：`X-Mika-Plan: v2`；对话用 `X-Mika-Conversation: 1`；问屏用 `X-Mika-Screen-Question: 1`；视觉 L2 用 `X-Mika-Perception: L2`；流式用 `Accept: text/event-stream`
- `POST /api/v1/tasks/state`：不带 `action_id` 为查询；带 `action_id` 为一次性消费预检；停止发 `CANCELLED`
- `GET /api/v1/app/latest` 与 `GET /api/v1/app/apk/{filename}`：OTA 清单与包下载
- `/api/v1/trainer/{trajectories,metrics,knowledge,strategies,evaluations}`：仅回环 + `mktr_`/`mkdr_`/`mkrv_`

## 2. 设备锁状态协商协议（`X-Mika-Lock: v1`｜对应 C03）

### 2.1 `GET /api/v1/auth/device`
- **请求头**：`X-Mika-Lock: v1`
- **响应头**：`X-Mika-Lock: v1`（缺失该头时，新客户端必须将锁状态视为 `UNKNOWN`，绝不视为空闲）
- **响应 JSON 增量字段**（保留既有 `device_id`, `unlimited`, `vision_available`, `experience_enabled`, `privacy_back_limit`, `rebind_enabled`, `rebind_limit`, `knowledge_capability`, `stop_capability`）：

```json
{
  "device_id": "dev_01...",
  "unlimited": true,
  "lock_state": "BUSY",
  "lock_epoch": 12,
  "active_task": {
    "task_id": "tsk_01...",
    "status": "PAUSED_FOR_HUMAN",
    "side_effect_state": "UNKNOWN"
  }
}
```

- **精确枚举与状态映射（基于真实 `control_tasks`）**：
  - `lock_state`：`FREE`（`sql.ErrNoRows` 确认无活跃行）| `BUSY`（存在 `status IN ('QUEUED','RUNNING','PAUSED_FOR_HUMAN')` 的行）| `UNKNOWN`（数据库异常；此时优先返回 HTTP `503` + `CONTROL_STORAGE_UNAVAILABLE`）。
  - `active_task.status`：直接使用数据库真实值 `QUEUED` | `RUNNING` | `PAUSED_FOR_HUMAN`。
  - `active_task.side_effect_state`：`NOT_ISSUED` | `NO_CHANGE` | `UNKNOWN` | `VERIFIED`。

### 2.2 `POST /api/v1/tasks/state` 原子取消与 `409 Conflict`
- 请求 JSON（当 `X-Mika-Lock: v1` 协商生效时必填 `expected_lock_epoch` 与 `cancel_idempotency_key`）：

```json
{
  "task_id": "tsk_01...",
  "status": "CANCELLED",
  "expected_lock_epoch": 12,
  "cancel_idempotency_key": "cnl_8f3a1c2d9e0b4a55"
}
```

- **Go 原子更新条件**（对应真实 `control_tasks.id` 与活跃状态）：
  - `UPDATE control_tasks SET status='CANCELLED', terminal_source='device_cancel', terminal_at=?, lock_epoch=lock_epoch+1 WHERE id=? AND device_id=? AND tenant_id=? AND status IN ('QUEUED','RUNNING','PAUSED_FOR_HUMAN') AND lock_epoch=?`
- **409 冲突响应**（当 `RowsAffected == 0` 且当前设备存在其他活跃任务或代次已变）：

```json
{
  "error": "LOCK_EPOCH_MISMATCH",
  "lock_state": "BUSY",
  "lock_epoch": 13,
  "active_task": {
    "task_id": "tsk_02...",
    "status": "RUNNING",
    "side_effect_state": "NO_CHANGE"
  }
}
```

## 3. 本地私密槽位协议（`X-Mika-Capabilities: local_slots_v1`｜对应 C04）

- 客户端在 `POST /api/v1/agent/step` 请求 JSON 中增加可选字段 `local_slots`（仅包含占位符与脱敏类型，绝不传真实私密值）：

```json
{
  "local_slots": [
    {"slot": "{{slot:a1b2c3d4}}", "kind": "message_body", "max_uses": 1}
  ]
}
```

- 云端下发 `input_text` 时将 `text` 设为 `"{{slot:a1b2c3d4}}"`；客户端在派发前校验：① 仍处于同一 `task_id` 与 `goal_revision_id`；② 剩余可用次数 `> 0`；③ 目标非 S1/S2 敏感控件；校验通过后在输入前一瞬替换为本机明文，执行后扣减次数。

## 4. 纯视觉归一化区域协议（`X-Mika-Capabilities: vision_region_v1`｜对应 C08）

- 仅当客户端在 `X-Mika-Capabilities` 声明 `vision_region_v1` 且 `X-Mika-Perception: L2` 时，Relay 允许模型返回：

```json
{
  "action_type": "tap",
  "thought_summary": "点击右上角关闭图标",
  "vision_region": {
    "frame_id": "frm_9a8b7c",
    "display_id": 0,
    "window_id": 42,
    "rotation": 0,
    "crop_rect": [0, 96, 1260, 2704],
    "box_norm": [880, 40, 960, 110],
    "point_norm": [920, 75]
  }
}
```

- **双端硬校验**：
  1. `0 <= box_norm[0] < box_norm[2] <= 1000` 且 `0 <= box_norm[1] < box_norm[3] <= 1000`；
  2. `box_norm[0] <= point_norm[0] <= box_norm[2]` 且 `box_norm[1] <= point_norm[1] <= box_norm[3]`；
  3. `(box_norm[2]-box_norm[0]) * (box_norm[3]-box_norm[1]) >= 16`（防退化点框）；
  4. `frame_id`, `display_id`, `window_id`, `rotation` 与当前活动帧 100% 匹配，且目标不在保护页或遮挡掩码内。
- **像素映射公式**（逆 letterbox 与旋转后对 `crop_rect=[L,T,R,B)` 计算，严禁二次缩放）：
  - `px = L + round(point_norm[0] * (R - L - 1) / 1000.0)`
  - `py = T + round(point_norm[1] * (B - T - 1) / 1000.0)`

## 5. 云端搜索与多 AI 独立复核契约（对应 C09）

- 统一证据结构 `WebEvidenceItem`：`query_category`, `sanitized_keywords`, `source_id`, `fetched_at_utc`, `summary`, `stance` (`support`|`conflict`|`neutral`)。
- 多 AI 独立性校验字段（记录于脱敏审计事件）：`planner_backend_id`, `verifier_backend_id`, `independent_verified: bool`（仅当 `planner_backend_id != verifier_backend_id` 且模型 B 返回有效结构化 JSON 时为 `true`）。

## 6. Trainer 时间窗与审批契约（对应 C10）

- `GET /api/v1/trainer/trajectories` 与 `GET /api/v1/trainer/metrics` 新增可选参数：
  - `from_ts`（int64 UTC 秒，含）、`to_ts`（int64 UTC 秒，不含），校验 `0 < to_ts - from_ts <= 86400`。
  - `cursor`：继续使用正整数单调递减游标（关联 `terminal_at` 与不可变序列号）。
- `POST /api/v1/trainer/evaluations` 审批必须绑定 `asset_id` + `version` + `content_sha256`（新增可选兼容字段，带入时服务端强校验一致，防 TOCTOU）。

## 7. 双通道 OTA 清单契约（对应 C12）

- **Relay 本地文件 `/mika-relay/ota/latest.json`**：`versionCode`, `versionName`, `min_supported_versionCode`, `release_notes`, `filename`, `sha256`（64 位小写 hex）, `size`（真实字节数）。
- **手机端 `GET /api/v1/app/latest` 与静态公开渠道 `latest.json`**：将 `filename` 替换为完整 `apk_download_url`，其余字段完全一致。
