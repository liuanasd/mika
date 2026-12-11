# Mika 项目唯一恢复索引 / PROJECT_INDEX
更新：2026-12-12。本文是入口，不代替真实 HEAD 或 PROGRESS.md。
## 1. 恢复顺序
1. 读取本索引、[IMPLEMENTATION_PLAN.md](IMPLEMENTATION_PLAN.md)、[PROGRESS.md](PROGRESS.md)。
2. 查询 GitHub 权威分支 dev/mika-v1.2-ota-p0 的真实 HEAD；核对上次业务提交、文件及并行变更。
3. 按 PROGRESS 的 NEXT 继续最早未完成且未阻塞的小批；读取真实源码、调用链、测试及对应固定设计。
4. 修改源码、测试、实际证据、进度后原子提交；读回 SHA/文件，禁止强推。对话只用于交互，不是权威工程状态。
## 2. 固定设计与源码基线
- [V1.2 architecture](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/architecture-v1.2.md)
- [V1.2 engineering](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/engineering-v1.2.md)
- [HANDOFF](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/HANDOFF.md)：仅保留审计与安全约束；自动 Codex/Dot 接力已取消。
- [原始源码快照 0.6.3/83](https://github.com/liuanasd/mika/tree/0a6c8d77580945da497fa43308f9a59312000abf)，不可覆盖。
- 设计源文件/UI ZIP/音效的 GitHub 完整归档尚未核验；附录 E 全文缺失，完整源码 ZIP 未确认归档。不得用摘记冒充全文。
## 3. 开发索引
| 批次 | 文档 |
|---|---|
| B01 | [BASELINE_AUDIT](BASELINE_AUDIT.md)、[DEPENDENCY_BASELINE](DEPENDENCY_BASELINE.md)、[HIGH_RISK_ENTRY_AUDIT](HIGH_RISK_ENTRY_AUDIT.md) |
| B02 | [CONTROL_ICD_V2](CONTROL_ICD_V2.md)、[CONTROL_WIRE_V2](CONTROL_WIRE_V2.md)、[CONTROL_REFS_V2](CONTROL_REFS_V2.md)、[共享 fixtures](fixtures/) |
| B03 | [SAFETY_POLICY_V1](SAFETY_POLICY_V1.md)、[LEGACY_ENTRY_HARDENING](LEGACY_ENTRY_HARDENING.md)、[LEGACY_CREDENTIAL_CLEANUP](LEGACY_CREDENTIAL_CLEANUP.md)、[NATIVE_BINDING_B033A](NATIVE_BINDING_B033A.md) |
| B14 | [MODEL_GATEWAY_REQUIREMENTS](MODEL_GATEWAY_REQUIREMENTS.md)，仅需求输入 |
## 4. 当前已核验断点
- 最新业务提交 [646b102](https://github.com/liuanasd/mika/commit/646b102f4df5b45be75c9d27947002d6788985e8)：B03.3a 原生实例身份比较与受限参数候选，未接入统一派发。
- 本次复核：实际 Kotlin 源码与测试的 git blob 校验一致，Kotlin 1.9.0/JRE 21 独立编译运行 66 cases PASS。见 PROGRESS 最新记录。旧记录的测试结论此前未提供实际执行证据，本次独立实测补齐，不倒填历史。
- 下一批 B03.3b：结构化 Prompt Compiler 信任域与拒绝默认入口骨架；B03.3c 逐入口接线及失败闭锁。随后按依赖进入 B04，不跨越未验收安全门禁。
- 其余 28 个主批次的实时状态以 PROGRESS 与计划为准；不把批次序号当完成率。
## 5. 约束与发布
用户授权逐批开发、提交，不授权生产部署、发布、真实压力测试或训练。完整工程编译后续由用户集中进行；每批仍执行可用隔离测试。禁止改生产 Caddy/443/Funnel、购买资源、新增辅助 APK、触发未获授权的发布流程。永久财产禁令、客户端先隐私判断、STOP/撤权优先、未知副作用对账、第三方写本期关闭。任何模型、提示词、管理员配置和热更新不可解除永久边界。B01/B02 及完整工程、真机、120项联合验收仍未关闭，不得宣称可发布。
