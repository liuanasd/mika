# 10. 跨会话进度交接台账

> 每次完成一张施工卡或状态变更，**必须**同步更新 `TASK_STATUS.json` 并在下表追加一行。

| 时间 (UTC) | 执行 AI / 会话 | 任务编号 | 变更后状态 | Git SHA (40位) | 实跑测试数 / 断言 | 待机主 / 现场验证项 | 备注 |
|---|---|---|---|---|---|---|---|
| 2026-12-13T19:15:00Z | Architect-Audit | BASELINE | `NOT_STARTED` | `35c9838360b38d8242bfed525a9ae2c25533c159` | 基线克隆核验完成 | 确认 `[PRIMARY_VISION_ALIAS]` / `[BACKUP_VISION_ALIAS]` / `[GENERAL_SEARCH_PROVIDER]` | 施工包 v4.4 生成完成，待启动 C01-1 |
| 2026-12-13T20:29:43Z | MainAgent-cloudvm | C01-1 | `TEST_PASSED` | pending | 2/2 (verify_dev_ota_workflow) | Actions 实测 build_seconds 首编/增编 | 拆分 build/publish、串行 concurrency、8g 堆+缓存+计时、注入固定签名 |
| 2026-12-13T20:32:07Z | MainAgent-cloudvm | C01-1 | `PUSHED` | `0cc1a1d9525e6e33984bb0b49d4665a67adb8378` | 2/2 | Actions 首编/增编 build_seconds | 前置 P0-1 三次强杀 0 崩溃 0 残留锁 |
| 2026-12-13T20:32:07Z | MainAgent-cloudvm | C01-2 | `TEST_PASSED` | pending | 2/2 (verify_dev_ota_security) + 函数反例实测 | Actions 实跑原子发布 | deploy key+known_hosts+签名门禁+staging mv -f+.bak |
| 2026-12-13T20:36:09Z | MainAgent-cloudvm | C02-1 | `IN_PROGRESS` | pending | 待 Actions Gradle 2/2 | MuMu 覆盖安装验证 | devicePlanner=true+统一核心函数；BetaHome 死代码删除；旧邀请码/额度/底栏/悬浮球 grep 全仓零残留；补 unit-tests.yml 真实 Gradle 测试通道（guard 无 gradle 模式） |
| 2026-12-13T20:42:34Z | MainAgent-cloudvm | C02-2 | `IN_PROGRESS` | pending | 待 Actions Gradle 4/4(含C02-1回归) | MuMu 双入口同步目视 | SharedInputCoordinator 单一来源；runtime.inputCoordinator+V2PlanController 委托；dashboard 草稿接 coordinator（§15 接线需超出§9列表，按总纲补隙并记此）；composer/胶囊 4000 截断+余量提示 |
| 2026-12-13T20:48:07Z | MainAgent-cloudvm | C03-1 | `TEST_PASSED` | pending | 3/3 Go guard | Relay 部署后 /auth/device v1 实测 | 列名按 03/04 锁死协议用 lock_epoch/side_effect_state（卡内 lock_generation 与协议冲突，协议优先）；503 CONTROL_STORAGE_UNAVAILABLE；旧端两字段形状不变；C01 RunA 证据 build_seconds=493、VC87、sha 0f4f838f、原子发布+公共清单 OK |

## C03-2 — 原子取消 / 409 / M02 幂等 / 收口审计 / 客户端防假解锁（2026-12-14）
- Relay：`cancelTaskAtomicTx/cancelTaskAtomic`（终态幂等返回、代次守卫 UPDATE、`errLockEpochConflict`）；`reapDeviceLocksWithAudit` 替换 `_,_=` 静默收口并 log；`control_task_cancel_idempotency`（M02，含 response_json 附加列用于重放）；`cancelLegacyTask`/`planV2State` 接 `X-Mika-Lock: v1` + `expected_lock_epoch` + `cancel_idempotency_key`，冲突回 409 协议体（error/lock_state/lock_epoch/active_task）；`terminal_source='device_cancel'` 经 `migrateControlTasksDeviceCancel` 重建 CHECK（SQLite 不可 ALTER CHECK；rename→create→交集列拷贝→drop→重建 mutex/quota 索引，foreign_keys OFF/ON）。
- 协议优先偏差（同 C03-1 口径）：卡 §12 示例用 `lock_generation`/`user_cancel`/`control_task_idempotency`，与 03_PROTOCOL_SPEC §2 / 04_DATABASE_MIGRATIONS M02 锁死的 `lock_epoch`/`device_cancel`/`control_task_cancel_idempotency` 冲突，按总纲以协议/迁移文档为准。
- 客户端：`CloudActiveTask.sideEffectState`、`CloudDevice.lockState/lockEpoch` 解析；`cancelPlanV2/cancelTask/cancelAndInspect` 支持 v1 头与字段；`refreshAccountStrict`；`forceEndResidualTask` 按卡 §12 补丁（LOCK_STATE_UNAVAILABLE / RESIDUAL_CANCEL_FAILED / RESIDUAL_END_UNCONFIRMED）；refreshAccount 三个错误分支不再清 residualTask（503/网络失败≠自由锁）。
- 护栏：`TEST_RUNNER_GUARDS.sh go ./companions/relay '^TestCancelTaskAtomic(Idempotent|GenerationConflict)$' 2` → GUARD_OK 2/2；另含第三测试 TestCancelIdempotencyStoreAndConflictBody（3/3）。
- 基线债清理（非本卡引入，基线 35c98383 即 16 红）：修通 invites/topup 退役后的旧集成测试（seedDeviceV44）、429 单备模型恢复（R6/C09-2：cooldown 只挡新准入不挡单次契约恢复）、free-pool 轮询测试迁移为单备恢复、settings 只读 scope 夹具、observed issue/claim epoch 夹具。全量 16 红→7 红。
- 剩余 7 红归属（基线遗留，DAG 后续卡修通，禁 BLOCKED）：C04（step 重放/parent 推进语义：TestRecoveryReservationQuotaAndReplay、TestTenantL3IsolationAndParentNeedHuman）；C05/C06（R7 知识治理链 seeding：TestFlywheelSelectionAndBudget、TestGoldenTrajectoryAdvice、TestDriftGuardDemotionOnly、TestGoldenFastHitAndMiss、TestControlPlaneLifecycle 的 candidate 断言）。
- C02-1 纠偏（2026-12-14）：BetaHome.kt 并非零引用死代码——MikaTaskDashboard/SettingsScreen 仍引用 CloudAccessSettings/requiresUpgrade/cloudError（Run B 49161916397 编译断点证实）。该文件不含邀请码/额度/底栏/悬浮球残留，整文件自基线恢复；C02-1 的退役清单结论不变。
- C03-2 迁移热修（2026-12-14，现网实测暴露）：首版 `migrateControlTasksDeviceCancel` 用 `ALTER TABLE control_tasks RENAME` 触发 SQLite 中途 trigger 重校验崩（control_general_pin_scope_on_dispatch 等引用旧表名），且遗留在它表上的 trigger 指向已 drop 的临时表导致启动循环崩。改为「建新表 control_tasks_v44_new → 交集列拷贝 → DROP 旧表 → rename 新表就位」+ 按名 DROP 残留 trigger（后续幂等 schema 块重建）。在生产库副本端到端 openControlStore 验证：238 行保留、残留 trigger 清零、4 关键 trigger 重建、device_cancel 可写。部署后 Relay active、MemoryPeak≈11.9MiB、M02 落地、公共 OTA VC87 未破坏。
