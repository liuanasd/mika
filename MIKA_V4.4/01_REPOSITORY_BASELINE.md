# 01. 仓库真实源码基线审计（`35c98383`）

本文件完全基于对 `https://github.com/liuanasd/mika` 分支 `review/mika-v2-rectification-20261212` 实际克隆源码的逐行核验生成，**零猜测**。

## 1. Git 基线与提交链

- **最新 HEAD**：`35c9838360b38d8242bfed525a9ae2c25533c159`（`dev-ota: raise Kotlin daemon heap to 8g (fix app codegen OOM); cache NDK .cxx`）
- **业务源码基线**：`147c8b0c3b7137d52735e4868f048f80fe58501a`（`Fix dev-ota startup failure: remove secrets context from step if`）
- **不可覆盖的前序修复链**：
  - `3349273`：Bound human holds and close claims whose device stopped reporting
  - `feb2999`：relay: tighten silent-claim window to 10m; expose device's own lock holder
  - `915d263`：P0-1 client startup sync + one-tap residual unlock; P0-2 S1/S2-only hold, BACK-continue for other protected pages, bounded stale rebind
  - `457f234`：Build/release pipeline + cloud-tunable P0-2 navigation params
  - `147c8b0` / `35c9838`：Dev OTA workflow fixes & Kotlin 8g heap + `.cxx` cache

## 2. Relay 真实数据库表结构与状态常量核验

### 2.1 `control_tasks`（`companions/relay/control_store.go:42-52`）
- 主键列名为 **`id`**（不是 `task_id`！v4.3 曾误写为 `task_id`，v4.4 已修正）。
- 实际列：`id`, `device_id`, `request_id`, `request_hash`, `workflow_id`, `workflow_version`, `input`, `status`, `created_at`, `claimed_at`, `claim_id`, `quota_day`, `step_count`（另由 `tenant_migrate.go` / 迁移补齐 `tenant_id`, `terminal_source`, `terminal_at`）。
- 唯一互斥索引：`control_device_task_mutex ON control_tasks(device_id) WHERE status IN ('QUEUED','RUNNING','PAUSED_FOR_HUMAN')`。
- 实际状态常量（`companions/relay/control_tasks.go:13-22`）：
  - 活跃锁态：`stateQueued = "QUEUED"`、`stateRunning = "RUNNING"`、`stateHuman = "PAUSED_FOR_HUMAN"`（不是 `NEED_USER`/`HELD`！）。
  - 终态：`stateFailed = "FAILED"`、`stateCancelled = "CANCELLED"`，以及 Plan V2 终态常量（`stateVerified` 等）。

### 2.2 `control_plan_v2` 与会话表（`control_plan_v2_store.go:18-48` & `plan_v2_session.go:20-69`）
- `control_plan_v2`：主键 `task_id REFERENCES control_tasks(id)`，含 `trace_json`, `state`, `step_no CHECK(step_no BETWEEN 0 AND 15)`, `pending_json`, `binding_hash`, `invalidated`。
- `control_plan_v2_checkpoint`：`task_id`, `checkpoint_id UNIQUE`, `goal_revision_id CHECK(1..32)`, `step_no CHECK(1..2048)`, `page_mac`, `expires_at`, `replans`, `goal_tree BLOB (<=32768)`。
- 配套表：`control_plan_v2_frames`、`control_plan_v2_ledger`、`control_plan_v2_guards`、`control_plan_v2_stages`、`control_plan_v2_facts`。
- 现有硬编码常量（`plan_v2_session.go:20-26`）：`planV2SessionSteps = 2048`、`planV2SessionLifetime = 8 * time.Hour`、`planV2MaxReplans = 8`、`planV2MaxRevisions = 32`、`planV2StageLength = 12`。

### 2.3 Trainer 表（`companions/relay/trainer_store.go:18-46`）
- `control_trainer_assets`：`(asset_id, version)` 复合主键，含 `kind, package_name, rom_family, android_api, app_version, scope, intent, hint, route, status DEFAULT 'canary', confidence DEFAULT 60, created_at`。
- `control_trainer_runs`：`(task_id, kind)` 主键，含 `asset_id, version, package_name, rom_family, android_api, app_version, hit, outcome, burst_executed, burst_broken, regression, tenant_id, device_id, signing_digest`。
- `control_trainer_events`：审批与状态变更审计日志表。
- 现有权限前缀（`trainer_api.go:50-95`）：`mktr_`（operator）、`mkdr_`（submitter）、`mkrv_`（reviewer），经 HMAC-SHA256 派生，仅允许回环且禁止代理转发头。

## 3. 已定位的真实代码缺陷清单（对应 C01–C12）

| 缺陷编号 | 真实源码位置 | 真实问题现象 | 修复任务卡 |
|---|---|---|---|
| B01 | `.github/workflows/dev-ota.yml:6,119-150` | 仅手动触发；使用 `sshpass`、`root` 默认、`StrictHostKeyChecking=no`、直接 `scp` 覆写线上 APK 与 shell 拼接 JSON；`83 + run_number` 无并发防碰撞 | C01-1, C01-2, C12-1 |
| B02 | `A/cloud/MikaCloudRuntime.kt:94` | `devicePlanner = app.packageName == "com.wangzan101.mika.dev"` 硬编码包名决定核心入口 | C02-1 |
| B03 | `R/control_api.go:141-143` | `/api/v1/auth/register` 直接返回 403 `REGISTRATION_CLOSED`，无零门槛首装可信登记路径 | C02-2 |
| B04 | `R/control_api.go:370-386` & `A/cloud/MikaCloudRuntime.kt:439-463` | `deviceActiveTask` 无行与 DB 错误均省略 `active_task`；`forceEndResidualTask` 吞异常且刷新失败/换任务时误判解锁成功；`reapDeviceLocks` 忽略收口错误 | C03-1, C03-2 |
| B05 | `A/cloud/V2PlanScreen.kt:591,1165-1172` | `ref = "e" + (items.size + 1)` 帧内顺序号；`reboundTarget` 按旧 `targetRef` 查新帧，插行/重排或同名按钮必失配或误点 | C04-1 |
| B06 | `A/cloud/V2PlanEngine.kt:197-209` | `backPastProtected` 直接调 `GLOBAL_ACTION_BACK` + `delay(700)`，不按 `displayId` 路由，副屏执行会误伤主屏 | C04-2 |
| B07 | `R/plan_v2_session.go:20-34` | `control_plan_v2_checkpoint` 把会话步数(2048)/时长(8h)/修订(32)硬编码为任务终结上限，缺跨会话续接 | C05-1 |
| B08 | `A/capsule/IslandFrameRate.kt:21-65` | 仅 `IslandVote` 独立请求刷新率，主界面/抽屉/设置/边框/副屏预览未接入统一负载源 | C06-2 |
| B09 | `A/cloud/V33Visual.kt:181-266` & `R/control_plan_v2_model.go:559-565` | 必须先执行 `PhoneOcr.read` 且 `refs` 非空才构造重排图；云端 `checkPlanV2Action` 强制 `groundVisiblePoint` 命中已有 `bounds_1000` 候选，无法在无 OCR 表面做纯视觉点击 | C08-1, C08-2 |
| B10 | `A/cloud/SecondarySession.kt` & `SecondaryPreviewPanel.kt` | 副屏尚未接入 C08 独立视觉帧与完整迁移/零拷贝折叠验证闭环 | C07-1, C07-2 |
| B11 | `R/plan_v2_web.go` & `R/plan_v36_research.go` | 仅限技术词表/帮助页，缺通用搜索后端接口；未强制校验模型 B 与模型 A 后端独立性及 64 KiB 解码上限 | C09-1, C09-2 |
| B12 | `R/trainer_read.go:22-71` & `R/ops/mika_teacher_cron.py:78-96` | `validTrainerRead` 拒绝 `from_ts`/`to_ts`；每日脚本无时间窗、无幂等作业表、仅 3 条硬编码枚举假设，缺失败归因与开源经验冷启动流式导入 | C10-1, C10-2 |

## 4. 现有可复用测试基线（已核实精确函数名）

- **Go (`companions/relay/`)**：
  - `device_lock_expiry_test.go`：`TestSilentClaimReleasesDeviceAfterWindow`, `TestHumanHoldEndsWithReviewWindow`, `TestDeviceStatusNamesOnlyOwnActiveTask`
  - `control_tuning_test.go`：`TestTuningIntBounds`, `TestTuningBool`
  - `plan_v2_s2_test.go`：`TestPlanV2S2PreEffect`
  - `plan_v33_vision_test.go`：`TestV33QuestionOnlyImage`, `TestV33OCRContract`, `TestV33Routes`
  - `plan_v36_vision_test.go`：`TestV36GroundingNeverUsesRawCoordinates`, `TestV36UnlabeledFrameAfterVisionWithdrawal`, `TestV36StreamImageAndFailover`
  - `plan_v36_research_test.go`：`TestV36ResearchSharesTwoInferenceSlots`, `TestV36TypedWebAndChatOnly`, `TestV36ResearchDeadlines`, `TestV36ResearchMeterAndProgress`
  - `trainer_review_test.go`：`TestV36CompetingReviewTransactions`, `TestV36ReviewedTrialNeedsDistinctDeviceReceipts`, `TestV36PrivateReviewQueue`
  - `trainer_rom_integration_test.go`：`TestTrainerROMIsolationSQLite`
  - `plan_v2_burst_exact_test.go`：`TestBurstExactNavigationBindsVisibleLabelAndRejectsAmbiguity`
- **Python (`companions/relay/ops/`)**：
  - `test_mika_teacher_cron.py`（4 tests）、`test_mika_teacher_review.py`（5 tests）
- **Kotlin (`app/src/test/...` & `core/src/test/...`)**：
  - `InputModeTest`, `IslandTaskQueueTest`, `IslandDockTest`, `SecondaryPolicyTest`, `V2PlanS2GuardTest`, `V33ReadFenceTest`, `V36LoadingTest`, `V36VisualContractTest`, `PlanStreamResearchTest`, `CloudReceiptApiTest`, `LicensesTest`, `SettingsSearchIndexTest`, `ToolLabelsTest`
