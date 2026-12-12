# Mika 项目唯一恢复索引 / PROJECT_INDEX
更新：2026-12-12。本文是入口，不代替真实 HEAD 或 PROGRESS.md。
**完整文档入口：[交付总索引](DOCUMENTATION_CLOSEOUT.md)。** 新 [附录 E-v2](APPENDIX_E_V2_CLOUD_REDESIGN.md) 已按用户指示重编，原 E 仍是历史缺件；[120 项执行登记](QA_EXECUTION_REGISTER.tsv)与[25 项新增现场规程](APPENDIX_E_V2_QA.md)均未执行。

本轮优先读[新版产品契约与需求增量](V2_USER_GOAL_CONTRACT.md)、[工程交接](V2_HANDOFF.md)和[真机登记](V2_REAL_DEVICE.tsv)。设计原文：[统一读写与数据沉淀](V2_DESIGN_01_EXPLORATION.md)、[端云解耦](V2_DESIGN_02_DEVICE_CLOUD.md)。[早期整合设计](MIKA_END_TO_END_REDESIGN.md)中冲突的业务限制由本次裁决替换。

## 1. 恢复顺序
1. 读取本索引、[IMPLEMENTATION_PLAN.md](IMPLEMENTATION_PLAN.md)、[PROGRESS.md](PROGRESS.md)。
2. 查询 GitHub 权威分支 dev/mika-v1.2-ota-p0 的真实 HEAD；核对上次业务提交、文件及并行变更。
3. 按 [PROGRESS 的当前检查点](PROGRESS.md#当前检查点) 中的 NEXT 继续；历史批次的下一步只解释当时进度。读取真实源码、调用链和对应设计。
4. 按授权范围提交本批源码与进度，另记实际证据和未测项；读回 SHA/文件，禁止强推。对话只用于交互，不是权威工程状态。
## 2. 固定设计与源码基线
- [V1.2 architecture](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/architecture-v1.2.md)
- [V1.2 engineering](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/engineering-v1.2.md)
- [HANDOFF](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/HANDOFF.md)：仅保留审计与安全约束；自动 Codex/Dot 接力已取消。
- [原始源码快照 0.6.3/83](https://github.com/liuanasd/mika/tree/0a6c8d77580945da497fa43308f9a59312000abf)，不可覆盖。
- [原件核验记录](SOURCE_ARCHIVE_AND_APPENDIX_E_CLOSEOUT.md)：两份设计稿及 UI 归档已核对，不等于已将私有原件全部入仓。原 E 仍缺，E-v2 是重编方案；完整源码 ZIP 归档另核。
## 3. 开发索引
| 批次 | 文档 |
|---|---|
| B01 | [BASELINE_AUDIT](BASELINE_AUDIT.md)、[DEPENDENCY_BASELINE](DEPENDENCY_BASELINE.md)、[HIGH_RISK_ENTRY_AUDIT](HIGH_RISK_ENTRY_AUDIT.md) |
| B02 | [CONTROL_ICD_V2](CONTROL_ICD_V2.md)、[CONTROL_WIRE_V2](CONTROL_WIRE_V2.md)、[CONTROL_REFS_V2](CONTROL_REFS_V2.md)、[共享 fixtures](fixtures/) |
| B03 | [SAFETY_POLICY_V1](SAFETY_POLICY_V1.md)、[LEGACY_ENTRY_HARDENING](LEGACY_ENTRY_HARDENING.md)、[LEGACY_CREDENTIAL_CLEANUP](LEGACY_CREDENTIAL_CLEANUP.md)、[NATIVE_BINDING_B033A](NATIVE_BINDING_B033A.md)、[PROMPT_TRUST_B033B](PROMPT_TRUST_B033B.md) |
| B14 | [MODEL_GATEWAY_REQUIREMENTS](MODEL_GATEWAY_REQUIREMENTS.md)，仅需求输入；另见 [能力投影候选](B14_CAPABILITY_PROJECTION.md)，未接运行时 |
## 4. 当前检查点

起点 `47180773`，以当前集成树与实物身份为准。先核新版自然语言入口与配对 Relay，再核学习见证、真机验收及独立证据。历史试点和叫停分支不能作为新包输入。

### 早期检查点（按原时间保留）
- **批次 04 源码候选**：[Relay 取消回执](P0_RELAY_CANCEL_RECEIPT.md)只证明云端取消；Android 账本适配器只会拒绝，未接入派发。仍缺可信会话/租约、设备停机回执与独立验真宿主。
- **M1 开发中。** [批次 02](VNEXT_PARALLEL_BATCH_02.md) 已合并至 [952f667](https://github.com/liuanasd/mika/commit/952f66710f2cde4e5e7e1b6271db5a9c2e0c5a4a)。运行中撤权、租户回执读取和旧轨迹准入已局部收紧；不是整个 M1 完成，也不是功能验收。
- **批次 03 源码候选**：[详情](VNEXT_PARALLEL_BATCH_03.md)。终态回执绑定及去重已修改；本地动作账本尚未接入 Android 派发。
- [批次 01](VNEXT_PARALLEL_BATCH_01.md)、[v1 领取投影](P0_LEGACY_CLAIM_PROJECTION.md) 和下列审计均是前序依据，不是新的起点。

### 历史断点（不作为当前派工指令）
- [AUDIT-01](AUDIT_FINDINGS_01.md) 曾暂停 B03.3c1，先整理 [需求](REQUIREMENTS_TRACEABILITY.md)、[原 QA](QA_BASELINE.md) 和 [文档复审登记](DOC_REVIEW_REGISTER.md)。随后 [AUDIT-02](AUDIT_02_TRACE_AND_QA.md) 与 [AUDIT-02A](AUDIT_FINDINGS_02A.md) 补齐两份主文档对照与部分入口审计，不能替代真实执行门禁。
- B03.3a 的 66 项独立检查在 [3d1baa5](https://github.com/liuanasd/mika/commit/3d1baa532f56f198f93fca8d943365ae33f26acd) 补记实测证据（[历史源码](https://github.com/liuanasd/mika/commit/646b102f4df5b45be75c9d27947002d6788985e8)）；B03.3b 记录了 144 项纯 Kotlin 检查。均不计入当前版本验收。
- 原 28 个主批次仍按计划追踪。B03.3c1 统一拒绝默认与副作用复核、c2 宿主迁移仍未闭合；B04/B05/B06/B12 验收前不得启用新版。

## 5. 约束与发布
当前范围为工程集成及 Mika Dev 测试机安装。原有正式版不覆盖、不卸载，不发布 OTA。构建、安装、配对部署、真实业务与发布分别留证；由用户验收真实效果后再按要求启动全仓审核。早期交接中的授权仅说明当时批次。

禁止改生产 Caddy/443/Funnel、购买资源、新增辅助 APK、未经授权的生产压测或模型权重训练。永久财产禁令、客户端先隐私判断、STOP/撤权优先、未知副作用对账、普通修改以本次用户目标和真实副作用为界。任何模型、提示词、管理员配置和热更新不可解除永久边界。B01/B02、真实设备及完整验收门禁仍未关闭，不得宣称可发布。
