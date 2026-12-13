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
