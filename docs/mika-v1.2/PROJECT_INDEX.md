# Mika 项目唯一恢复索引 / PROJECT_INDEX
更新：2026-12-12。本文是入口，不代替真实 HEAD 或 PROGRESS.md。
**完整文档入口：[交付总索引](DOCUMENTATION_CLOSEOUT.md)。** 新 [附录 E-v2](APPENDIX_E_V2_CLOUD_REDESIGN.md) 已按用户指示重编，原 E 仍是历史缺件；[120 项执行登记](QA_EXECUTION_REGISTER.tsv)与[25 项新增现场规程](APPENDIX_E_V2_QA.md)均未执行。

最新整合设计：[Mika 端云重设计](MIKA_END_TO_END_REDESIGN.md)，为后续 P0 开发依据，非运行验收。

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
| B03 | [SAFETY_POLICY_V1](SAFETY_POLICY_V1.md)、[LEGACY_ENTRY_HARDENING](LEGACY_ENTRY_HARDENING.md)、[LEGACY_CREDENTIAL_CLEANUP](LEGACY_CREDENTIAL_CLEANUP.md)、[NATIVE_BINDING_B033A](NATIVE_BINDING_B033A.md)、[PROMPT_TRUST_B033B](PROMPT_TRUST_B033B.md) |
| B14 | [MODEL_GATEWAY_REQUIREMENTS](MODEL_GATEWAY_REQUIREMENTS.md)，仅需求输入；另见 [能力投影候选](B14_CAPABILITY_PROJECTION.md)，未接运行时 |
## 4. 当前已核验断点
- 本轮最新交接见 [BUILD_DEPLOY_AI_HANDOFF](BUILD_DEPLOY_AI_HANDOFF.md)；完整构建集中到最终源码签收后，不自动发布。新增 [AUDIT-02A](AUDIT_FINDINGS_02A.md) 已完成两份主文档逐行对齐及入口审计增量；有源码文案整改，实际执行仲裁仍未接通。可同时核对 [AUDIT-02 需求与验收对照](AUDIT_02_TRACE_AND_QA.md)。
- 当前进入需求基线审计 AUDIT-01（文档批次），B03.3c1暂缓。恢复先读 [AUDIT_FINDINGS_01](AUDIT_FINDINGS_01.md)、[REQUIREMENTS_TRACEABILITY](REQUIREMENTS_TRACEABILITY.md)、[QA_BASELINE](QA_BASELINE.md)、[DOC_REVIEW_REGISTER](DOC_REVIEW_REGISTER.md)。下一批 AUDIT-02；两份主文档差异已由 AUDIT-02A 核对，全量 Markdown/原 E 未齐，120 项未执行。
- 当前业务批次 B03.3b（真实 SHA 读取当前 HEAD）；前序 [646b102](https://github.com/liuanasd/mika/commit/646b102f4df5b45be75c9d27947002d6788985e8) B03.3a 的66项独立测试已在 [3d1baa5](https://github.com/liuanasd/mika/commit/3d1baa532f56f198f93fca8d943365ae33f26acd) 实测补齐证据。
- 本批新增纯 Kotlin 结构化提示词和关闭式门禁骨架，144项实际独立检查PASS；SafetyPolicy 适配与运行时未验证、未接入统一派发。详见 PROGRESS 和本批文档。
- 审计完成涉及B03的P0追踪后，恢复 B03.3c1：统一入口拒绝默认、核对所有前置副作用及真实调用/事实；之后 c2 迁移旧提示词、MCP/复合/间接动作、Relay，必要时继续拆分。B04/B05/B06/B12 验收前不得启用新版。
- 其余 28 个主批次的实时状态以 PROGRESS 与计划为准；不把批次序号当完成率。
## 5. 约束与发布
用户授权逐批开发、提交，不授权生产部署、发布、真实压力测试或训练。完整工程编译后续由用户集中进行；每批仍执行可用隔离测试。禁止改生产 Caddy/443/Funnel、购买资源、新增辅助 APK、触发未获授权的发布流程。永久财产禁令、客户端先隐私判断、STOP/撤权优先、未知副作用对账、第三方写本期关闭。任何模型、提示词、管理员配置和热更新不可解除永久边界。B01/B02 及完整工程、真机、120项联合验收仍未关闭，不得宣称可发布。
