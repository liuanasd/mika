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

## 2026-12-14 续施工（C04–C09，12 卡）
- C04-1 787043d7：StableTargetIdentity（含签名摘要）+ rebindUniqueTarget 全帧唯一重绑定 + 新节点派发（dispatchRef/refOverride）；StableTargetRebindTest 3/3。revision Long→Int 修复。
- C04-2 6f133b30：performDisplayScopedBack 按屏返回（副屏绝不退化主屏 GLOBAL_BACK）+ local_slots_v1 resolve/redactForCloud；DisplayBackAndSlotTest 2/2。
- C05-1 6ff0866b：M03 control_user_tasks + control_plan_v2_handoff；rolloverInferenceSession 解耦单会话到期与用户任务终结（R5）；currentPlanV2 接线续接；TestRollover 2/2。协议优先偏差：卡表 control_user_tasks 与 04 文档 control_plan_v2_handoff 双落。
- C05-2 624fdabd：verifyTerminalEvidence 通用数量子目标独立终态核验（仅打开≠完成）+ 热更 SHA256 提示词加载器（atomic.Pointer）；TestTerminalEvidence 2/2。
- C06-1 35bd1240：LiveProgressUiState 终态自动折叠 + DisplayEdgeGlowRegistry 按屏边框隔离；ProgressAndEdgeGlowStateTest 2/2。
- C06-2 14d8ae0f：FramePacingPolicy 统一自适应帧率（IDLE 零重绘/高温 30/省电 60）+ 灵动岛委托；FramePacingCoordinatorTest 3/3。
- C08-1/C08-2 58d94d60：OCR 与多模态视觉解耦（空/不可用不再阻断）+ 80KiB 隐私安全帧（白底重排零泄漏，finally recycle）+ vision_region_v1 [0,1000] 校验/端侧 crop 逆变换；VisionOcrDecouplingTest 2/2 + TestValidateVisionRegionV1 2/2。VisualJpeg maxOf 编译修复。
- C07-1/C07-2 9fa0128a：SecondaryGuard 跨屏硬隔离 + 诚实不支持探测 + SecondaryPreviewLifecycle（折叠不停任务/停止彻底释放）；SecondaryDisplayIsolationTest 2/2 + SecondaryPreviewLifecycleTest 2/2。
- C09-1/C09-2 9fa0128a：免 Key 可配置 WebSearchBackend（DuckDuckGo/SearXNG 适配）+ 64KiB 严格解码 + 不可信网页隔离 + validateDistinctModels 禁同模型冒充 + FourTierBudget + control_research_state；TestDecodeBounded/Sanitize 2/2 + TestValidateDistinctModels/StepBudget 2/2。
- Relay 部署 9fa0128a 前候选（C05/C08/C09）：active，MemoryPeak≈11.5MiB（≤64），control_tasks 238 行保留，M03/research_state 表已建，OTA 双通道 VC87 完好。
- CI unit-tests push fallback 修为全量（原仅旧 2 类 min4 假绿）；现 min20 含全部新 Kotlin 测试类。
- 基线遗留 7 红（TestFlywheelSelectionAndBudget/TestGoldenTrajectoryAdvice/TestDriftGuardDemotionOnly/TestGoldenFastHitAndMiss/TestControlPlaneLifecycle 属 C10-2 治理链；TestTenantL3IsolationAndParentNeedHuman/TestRecoveryReservationQuotaAndReplay 属深层 claim/scope 与父任务推进）待 C10-2 配套修复。

## 2026-12-14 续施工（C10–C12，5 卡，23 卡全实现）
- C10-1 e2f8dc9a：trainer_read from_ts/to_ts 时间窗（仅 trajectories）+ 倒置区间校验 + classifyFailureCause 六类失败归因 + M05 control_learning_jobs 表/索引；trainer_read_window_v44_test go 护栏 2/2。
- C10-2 e2f8dc9a：open_seed_importer 许可证门禁（MIT/Apache-2.0/CC-BY-4.0，禁 UNKNOWN/UNVERIFIED）+ verify_approval_digest 内容摘要绑定（抗 TOCTOU）+ evaluate_canary_health（<40 自动回滚/≥75 晋升/样本<3 保持）+ mika_teacher_review.canary_review_gate 接线；test_mika_learning_loop_v44 py 护栏 3/3；既有 ops 测试 9/9 兼容保持。
- C11-1 6263e590：mumu_loop_runner fcntl.flock 单设备序列号锁（并发=1，LOCK_NB 二次抢锁 BlockingIOError）+ build_trace_record 匿名追溯（git_sha/apk_sha256/device_anon_id/case_id/passed/ts，序列号 SHA256 前 12 位）；py 护栏 2/2。
- C12-1 6263e590：isNewerOtaVersion 按 versionCode 判定（同 versionName 0.6.4 VC85>84 可升级）+ ABSlotManager 校验 SHA256 后原子切槽/坏哈希拒绝/rollbackSlot 回滚；OtaAndABSlotTest（CI min22）。
- C12-2 6263e590：verify_release_manifest 强制同一候选 git_sha/apk_sha256/apk_signer_sha256/relay_sha256 + T01–T33 全 PASS 才放行签收；py 护栏 2/2。
- 台账 TASK_STATUS.json：23/23 卡 PUSHED。
- 基线遗留 7 红根因复核：4 治理（Flywheel/GoldenTrajectory/DriftGuard/GoldenFastHit）+ ControlPlaneLifecycle candidate 断言均因 knowledge_validity.sql 治理 trigger 禁止直插 status='active'，须经 control_knowledge_reviewable 完整链（双 current_consent distill+private_reuse、设备证明、feedback distilled、page_shapes 绑定 finished step、confirmed proposal stable_reads=3）晋升；2 恢复（RecoveryReservationQuotaAndReplay/TenantL3IsolationAndParentNeedHuman）属深层 claim/scope（stepScopeTx 重算 scope 拒重放）。control_step.go 已还原净零，未弱化任何安全不变量（越权=0 红线）。此 7 项为基线 35c98383 即红、非本次 23 卡引入。
