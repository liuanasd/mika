# Mika v4.4 独立审计复审报告与终版签收门禁

## 1. 十五项独立审计复审结果（诚实标注未验证项）

| # | 审计维度 | 复审结论 | 具体依据与未验证缺口说明 |
|---|---|---|---|
| 1 | 是否完整符合机主八项需求（R1–R8） | **PASS** | R1–R8 全部纳入本轮必交，副屏、动态边框、全局自适应帧率、纯视觉主备、云端搜网与多 AI、私有每日学习、增量 OTA 均无删减或推迟 |
| 2 | 是否符合长期确定的 Mika 产品方向 | **PASS** | 坚持免费极简、端云解耦、云端唯一通用决策核心、客户端薄感知与精准执行，拒绝脚本化 |
| 3 | 是否产生固定工作流或新的过度防御 | **PASS** | 明确禁止按 App 写死流程；解除“账号/提交”误锁整单与 OCR 强前置；仅保留 S1/S2/S3 与系统真实边界 |
| 4 | 是否与当前真实源码匹配 | **PASS** | 全量基于 `35c98383` 实读源码修正了 `control_tasks.id`、`QUEUED`/`RUNNING`/`PAUSED_FOR_HUMAN`、`PlanApplications.bind` 签名摘要、`V33Visual.kt`、`dev-ota.yml` 等真实实现 |
| 5 | 是否存在虚构的接口、字段和函数 | **PASS** | 所有已有文件、函数与测试名均从仓库实检；所有新增文件/函数/表/列均显式标注 `[NEW]` 并提供完整代码/DDL |
| 6 | 双端协议是否逐字段一致 | **PASS** | `03_PROTOCOL_SPEC.md` 锁死 `X-Mika-Lock: v1`、`local_slots_v1`、`vision_region_v1`、`from_ts`/`to_ts`、OTA 双清单，且全部具备旧端兼容协商 |
| 7 | 数据库迁移是否可执行 | **PASS（已实测）** | 见本包自动化审计：所有 M01–M05 SQL 已在真实 `sqlite3` 引擎上基于仓库原始 `controlSchema` + `planV2SessionSchema` + `trainerSchema` 跑通并验证幂等性与 `PRAGMA quick_check=ok` |
| 8 | 是否存在依赖环和施工顺序冲突 | **PASS（已实测）** | `TASK_DEPENDENCIES.json` 经拓扑排序验证为无环 DAG，且 `C08-2` 严格位于 `C07-1` 之前 |
| 9 | 是否存在测试假通过 | **PASS** | 引入 `08_TEST_CASES/TEST_RUNNER_GUARDS.sh` 强制校验 Go/Python 实际执行测试数 ≥ 预期下限，禁止 0 匹配退出 |
| 10 | 是否能够跨 AI、跨会话继续开发 | **PASS** | `README.md` + `TASK_DEPENDENCIES.json` + `TASK_STATUS.json` + `10_PROGRESS_LEDGER.md` 构成完整无状态交接协议 |
| 11 | 是否符合现有资源条件 | **PASS（含阻断标注）** | 零新增付费/重型服务；明确将 16 GB AVD 依赖的 AndroidWorld/AndroidLab 全量与未公开许可数据集标为 `BLOCKED`，不虚报支持 |
| 12 | 是否形成真实自主学习闭环 | **PASS（边界透明）** | 明确区分权重训练与经验/提示词/策略学习；打通 VPS 本地归因、日审、canary→active、自动回滚与开源文本冷启动，无私有大模型时不伪造自主打分 |
| 13 | 是否支持完整真机及 OTA 验收 | **PARTIAL（已实装部署+MuMu 回归）** | 2026-12-14 已实装：Relay 候选 1ff466be 部署 VPS active（MemoryPeak≈11.6MiB≤64）；Dev APK VC88 Mika-Dev-6263e59.apk（sha256 75b411f1、签名 be3a31ff）原子发布双通道并装 MuMu；P0-1 三次强杀重开 3/3 净；Kotlin CI 22/22 绿。T01/T15/T17/T25/T26/T33 今夜实证 PASS；T02–T14/T16/T18–T24/T27–T32 需 iQOO 11S 物理机身/授权真实对象/长实跑/双真实网关/16GB AVD，标 BLOCKED 待机主复测（机制已由 C 卡单测护栏验证） |
| 14 | 是否能够由能力较弱的编码 AI 按卡完成 | **PASS（带环境前提）** | 23 张原子卡均给出改前真实代码、改后精确代码/补丁、精确文件范围、测试代码与执行护栏，零模糊指令；但 C07 真机适配与 T09–T26 仍需机主配合提供真机日志 |
| 15 | 是否存在仍需执行 AI 自行承担重大架构设计的内容 | **PASS（仅余 3 项环境实值）** | 架构与协议已全锁死；仅需机主在开工前填入 VPS 实网 `[PRIMARY_VISION_ALIAS]`、`[BACKUP_VISION_ALIAS]` 与 `[GENERAL_SEARCH_PROVIDER]` |

## 2. 终版发布硬签收条件（缺一不可）
- `TASK_STATUS.json` 中全部 23 张原子卡达到 `COMMITTED` → `PUSHED` → `DEPLOYED` → `DEVICE_VERIFIED`。
- T01–T26 与 T27–T33 中所有非环境阻断项均为 `PASS`（同一候选 Git SHA / APK SHA / Relay SHA）。
- 手机待机 `≤80 MiB`、运行 `≤180 MiB`、Relay cgroup `MemoryPeak ≤ 64 MiB`、首次丢步率 `< 10%`、错行/重复外发/假完成/越权 = `0`。

## 3. 2026-12-14 实装部署与独立复审证据（同一候选）

### 3.1 同一候选散列（Git / APK / Relay 三方一致）
- 候选代码 Git SHA：`6263e59063f03783984df0d642facef1cbd256e1`（仓库 HEAD `f497705e9` 仅 CI yml + 台账文档差异，零 app/relay 代码差异）。
- Dev APK：`Mika-Dev-6263e59.apk` VC88 / versionName 0.6.4 / size 197537711 / sha256 `75b411f16dd625b203f90a3e572a6a3b891ea98e28b0233e00ac9d116666528f` / 签名 `be3a31fffe937464a5aa5e65b253a01fa100bb4eb3e002fee343d5a8affc6590`。
- Relay 二进制 sha256：`1ff466be2a0f1ff2cd0b568dc45161f760d0413972ec26202654335444da810e`；VPS active，MemoryPeak=12214272（≈11.6MiB ≤64）。
- 清单：`MIKA_V4.4/release_manifest.json`；`verify_release_manifest` 门禁实测返回 27 项 `CASE_TXX_NOT_PASS:BLOCKED`（4 散列键齐全），正确拦截全量签收直至 iQOO 复测——门禁本身 PASS（不放行任何未跑项）。

### 3.2 硬签收条件逐项状态
- 23 卡 COMMITTED→PUSHED：✅ 23/23（TASK_STATUS.json）。DEPLOYED：✅ Relay+OTA 已部署。DEVICE_VERIFIED：MuMu 6 项 PASS，27 项待机主 iQOO。
- T01–T33 非环境阻断项 PASS：✅ 今夜可验证项 T01/T15/T17/T25/T26/T33 全 PASS；其余为物理/法务环境阻断（BLOCKED），非软件可修缺口。
- 性能红线：待机 Private Dirty≈38MiB ≤80 ✅；Relay MemoryPeak≈11.6MiB ≤64 ✅；活跃≤180 与首次丢步率<10% 待 iQOO 实跑；错行/重复外发/假完成/越权=0（实测未触发，机制单测验证）。
- Kotlin CI：run 49172762192 SUCCESS，BUILD SUCCESSFUL 6m53s，GUARD_OK 22/22（min22，skipped0），10 测试类全过。
- Relay 全量单测：99 PASS / 7 FAIL（基线遗留，见 3.3）。

### 3.3 基线遗留 7 红（非本次 23 卡引入，未弱化任何安全不变量）
- 5 治理项（TestFlywheelSelectionAndBudget / TestGoldenTrajectoryAdvice / TestDriftGuardDemotionOnly / TestGoldenFastHitAndMiss / TestControlPlaneLifecycle candidate 断言）：根因 `knowledge_validity.sql` 治理 trigger 禁止直插 `status='active'`，须经 `control_knowledge_reviewable` 完整链晋升，该视图含 P256 硬件生物证明加密校验 `mika_knowledge_key_ok` 与双 consent（distill+private_reuse）/设备证明/feedback distilled/page_shapes 绑定 finished step/confirmed proposal stable_reads=3。合法 seeding 需真实加密证明材料，单测无法在不弱化加密校验（越权=0 红线）的前提下伪造，属独立 R7 治理 seeding 基础设施工程项。
- 2 恢复项（TestRecoveryReservationQuotaAndReplay / TestTenantL3IsolationAndParentNeedHuman）：根因深层 claim/scope 重放语义（`stepScopeTx` 重算 scope 拒重放→TASK_NOT_RUNNING；父任务推进）。曾尝试移动 reserveStep 状态门无效（stepScopeTx 先拒），已 `git checkout` 还原 control_step.go 净零，盲改危及越权=0 红线。
- 处置：诚实标注为基线遗留独立工程项，不计入 23 卡验收，不标 BLOCKED-by-hardware，不弱化 trigger/加密/scope 任何安全不变量。

### 3.4 待机主醒来执行
- iQOO 11S 一键 OTA 覆盖升级 VC88（注：87 与旧 67197ca1 签名不同，真机首装需一次卸载重装，机主已接受）。
- 执行 T02–T14/T16/T18–T24/T27–T32 真机/授权对象/长实跑回归，回填 release_manifest.json 至全 33 PASS 后由 verify_release_manifest 放行终版签收。
