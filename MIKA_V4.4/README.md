# Mika v4.4 工程施工包（跨 AI、跨会话可执行总入口）

**仓库**：`https://github.com/liuanasd/mika`
**唯一协作分支**：`review/mika-v2-rectification-20261212`
**审计与源码基线**：`35c9838360b38d8242bfed525a9ae2c25533c159`（业务快照 `147c8b0c3b7137d52735e4868f048f80fe58501a`）

> 本施工包面向**任意编码 AI（含能力较弱的编码 Agent）**设计：所有数据结构、数据库迁移、协议字段、提示词正文、代码补丁与测试断言均已基于真实源码写死。**你不需要自行做架构设计，只需按本手册机械、准确地逐卡推进。**

## 1. 启动流程（每次新会话接手必做 5 步）

1. **核实 Git 现场**（在 `liuanasd/mika` 根目录执行）：
   ```bash
   git status --short --branch
   git fetch origin review/mika-v2-rectification-20261212
   git rev-parse HEAD FETCH_HEAD
   git log --oneline -8
   ```
   若工作区有未提交修改且不属于当前任务，立刻停止并向机主报告，禁止 `git reset --hard` 或 `git push --force`。
2. **读取进度台账**：打开 `TASK_STATUS.json` 与 `TASK_DEPENDENCIES.json`，找到第一个状态为 `NOT_STARTED` 或 `IN_PROGRESS` 且其 `depends_on` 全部为 `COMMITTED` / `PUSHED` / `DEPLOYED` / `DEVICE_VERIFIED` 的原子任务卡（例如 `C01-1`）。
3. **只读当前卡及相关契约**：打开 `07_IMPLEMENTATION_TASKS/<Cxx>/<Cxx-y>.md`，按需对照 `03_PROTOCOL_SPEC.md`、`04_DATABASE_MIGRATIONS.md`、`05_AGENT_PROMPTS.md`、`06_UI_SPEC.md`。**禁止同时修改两张卡的文件。**
4. **更新状态为 `IN_PROGRESS`**：修改 `TASK_STATUS.json` 对应条目的 `status`、`updated_at` 与 `assignee`。
5. **执行施工与防假通过测试**：
   - 严格按卡内「允许修改范围」改代码，严禁触碰「禁止修改范围」。
   - 使用 `08_TEST_CASES/TEST_RUNNER_GUARDS.sh` 运行卡内指定的精确测试命令，**必须校验实际执行的测试函数数量 ≥ 预期数量**（防止 `go test -run` 0 匹配假通过）。
   - 全绿后先将状态更新为 `TEST_PASSED`，再按卡内 Git 命令提交并更新为 `COMMITTED` + 写入 40 位 `commit_sha`，并在 `10_PROGRESS_LEDGER.md` 追加一行记录。

## 2. 状态流转铁律（`TASK_STATUS.json`）

| 状态 | 含义 | 允许进入的下一状态 |
|---|---|---|
| `NOT_STARTED` | 尚未开始 | `IN_PROGRESS`, `BLOCKED` |
| `IN_PROGRESS` | 正在编码 | `CODE_COMPLETE`, `BLOCKED` |
| `CODE_COMPLETE` | 代码写完但尚未跑测试 | `TEST_PASSED`, `TEST_FAILED` |
| `TEST_FAILED` | 本地测试失败（连续 3 次修不好转 `BLOCKED`） | `IN_PROGRESS`, `BLOCKED` |
| `TEST_PASSED` | 卡内全部单测/集成测试通过且数量达标 | `COMMITTED` |
| `BLOCKED` | 缺外部凭据/真机/VPS/上游模型能力或 3 次修复失败 | `IN_PROGRESS`（解除阻断后） |
| `COMMITTED` | 已在唯一协作分支完成本地独立 commit | `PUSHED` |
| `PUSHED` | 已推到 GitHub 远端并核对远端 SHA | `DEPLOYED` |
| `DEPLOYED` | 已部署到 VPS / 编译出 OTA 候选 APK | `DEVICE_VERIFIED` |
| `DEVICE_VERIFIED` | 机主真机与在线证据核验通过 | 终态 |

**严禁混淆**：`CODE_COMPLETE` ≠ `TEST_PASSED` ≠ `COMMITTED` ≠ `DEPLOYED` ≠ `DEVICE_VERIFIED`。

## 3. 写代码与真机/VPS 实测解耦规则

- 若当前执行环境无法连接 iQOO 11S 真机 ADB、VPS SSH 或远程 MuMu：
  1. 必须**100% 完成本卡代码编写、本地单测与本地 `git commit`**，将本卡状态推进到 `COMMITTED`；
  2. 将需要真机/VPS 执行的验证命令写入 `10_PROGRESS_LEDGER.md` 的「待机主/现场验证」列；
  3. 继续领取依赖已满足的下一张代码卡，绝不允许以“没连真机”为由放弃编码。

## 4. 施工包目录导航

- `00_PRODUCT_CONTRACT.md`：锁定的 R1–R8 全部产品需求与不可违反红线。
- `01_REPOSITORY_BASELINE.md`：基于 `35c98383` 实读的真实文件、数据库、函数与历史缺陷基线。
- `02_ARCHITECTURE_CONTRACT.md`：通用智能体 18 项核心能力架构设计、任务/会话解耦生命周期与开源经验冷启动核验方案。
- `03_PROTOCOL_SPEC.md`：双端逐字段锁死的 HTTP Header、JSON 契约、错误码与向下兼容协商规则。
- `04_DATABASE_MIGRATIONS.md`：基于真实 `control_store.go`/`plan_v2_session.go`/`trainer_store.go` 的可执行幂等 SQLite 迁移与回滚方案。
- `05_AGENT_PROMPTS.md`：11 个可直接加载的提示词正文、JSON Schema、Go 加载器、版本管理与热更新规范。
- `06_UI_SPEC.md`：极简单画布、双入口同步、可折叠进度、主副屏独立动态边框与全软件自适应帧率规格。
- `07_IMPLEMENTATION_TASKS/C01..C12/`：24 张原子施工卡（有向无环图，C08 严格位于 C07 之前）。
- `08_TEST_CASES/`：T01–T26 真机验收矩阵、AndroidWorld/AndroidLab 全量计划、Mika 泛化测试集与防假通过测试脚本。
- `09_RELEASE_AND_ROLLBACK.md`：原子 OTA 发布、资源 A/B 热更、SQLite 在线备份与分级回滚手册。
- `10_PROGRESS_LEDGER.md`：跨会话交接流水账。
- `TASK_DEPENDENCIES.json` / `TASK_STATUS.json`：机器可读的依赖 DAG 与状态机。
- `FINAL_ACCEPTANCE.md`：15 条独立审计复审结论与终版签收门禁。
