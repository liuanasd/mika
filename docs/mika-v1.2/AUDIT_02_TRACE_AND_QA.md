# AUDIT-02：需求标识拆分、历史用例与编译部署门禁

> 这是固定版本的历史追踪，下表和当时的权限决定不是新版验收。后续用户授权、零经验探索、受控普通修改、学习分权及 `MIKA-SEED-001` 至 `008` 见[增量对照](V2_USER_GOAL_CONTRACT.md)和[真机登记](V2_REAL_DEVICE.tsv)。

本文件是**源文档的增量静态审查**。开发基线 `05b7c910`（最近业务代码 `6f390bd9`），固定交接 `baba9ed82703`。不改架构原文；这里没有编译、运行、设备、上游或生产证据。开发提交不表示可部署；本轮不授权发布。

## 1. 能证明与不能证明什么

- 逐行展开 [AUDIT-01 初始登记](https://github.com/liuanasd/mika/blob/05b7c910573c3d8684260415a6bf70294c4222d1/docs/mika-v1.2/REQUIREMENTS_TRACEABILITY.md) 的 91 项源表行，得到 **105 个唯一 ID**。补入该表未记载的 45 个显式 ID：MIKA-ADAPT(1)、MIKA-CLIENT(8)、AD-C(12)、AD-D(12)、G-F(8)、MIKA-UX(4)。下表 150 个主键去重，**只是可命名需求的下界，不是数值化覆盖率**。原稿一次授予多个 ID 的行共用原文，不假定一条语句中的详细职责已经逐 ID 冻结。
- [D 的 25 个用例](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/architecture-v1.2.md#L586-L616)和[F 的 28 个用例](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/architecture-v1.2.md#L748-L783)是可见的**历史场景**。不能叠加到工程 120 项作为新增通过；这些也不是缺失附录 E 报告提到的 25 个云端用例。本表可抵达的 [工程 QA](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/engineering-v1.2.md#L356-L566) 为 12 族 × 10 个（120 唯一）；全部 NOT_RUN。每个候选关联均不代表覆盖完整，不同情景要求独立现场证据。
- [E-R](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/architecture-v1.2.md#L626-L636)、[F 的局限](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/architecture-v1.2.md#L642-L646)和[待定交付](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/engineering-v1.2.md#L581-L594)均区分原附录与摘记。对项目归档及可检索 Library 标题查找后，仅能证实历史报告约 53 行、引用了一份约 139 KB/1045 行的另一个 Markdown；报告中的历史运行时下载链接不是持久原稿。**没有获得该原稿，缺其原始25行ID/步骤；E 原文对照仍 BLOCKED**。不以 F、现有120项或后续合并稿冒充原 E。
- 治理：以[J.1](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/architecture-v1.2.md#L1019-L1027)裁决冲突：本地 STOP、撤销、永久禁止、最小权限、未知拒绝优先。旧文普通“继续”不能解锁财产操作；第三方普通写本期关闭。旧媒体经 Relay 描述不适用；无批准的独立视觉通道就禁图。完整数据不提供给整理或编译 AI。重复原型状态不算 Android 或 VPS 实测。

## 2. 已命名需求的可审阅交叉索引（150）

源行号在[固定架构](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/architecture-v1.2.md)；建议接口/字段来自[工程 ICD 候选](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/engineering-v1.2.md#L103-L163)、对应附录与[实施分工](https://github.com/liuanasd/mika/blob/05b7c910573c3d8684260415a6bf70294c4222d1/docs/mika-v1.2/IMPLEMENTATION_PLAN.md)。QA 单元格略去统一前缀 `QA-`。字段是建议核对的**语义契约**，不声称现网已存在同名表/方法；每行均为 TRACE_CANDIDATE / 验收 NOT_RUN。每批仍须补实际源码定位、请求/响应、正负证据及签收人。

| 需求主键 | 架构行 | 批次 | 重点契约/字段 | 工程 QA 关联（非通过） |
|---|---:|---|---|---|
| MIKA-CTRL-001 | 422 | B05 B08 | TaskRevision/stop_epoch | B03 B06 B07 |
| MIKA-SEC-001 | 423 | B03 B04 | ActionPermit/SECRET_PRESENT | G01 G02 G09 G10 |
| MIKA-VAULT-001 | 424 | B04 B23 | credential_ref/grant/signer | G04 G05 G06 G07 G08 G09 |
| MIKA-DATA-001 | 425 | B04 B10 | Envelope/purpose/consent_rev | K01 K03 K04 G07 |
| MIKA-KNOW-001 | 426 | B18 B25 B26 | KnowledgeRef/revocation_epoch | H07 H08 H09 I09 |
| MIKA-QA-001 | 427 | B27 | test evidence manifest | L01 L02 L03 L04 L10 |
| MIKA-KNOW-OS-001 | 428 | B25 | KnowledgeRef/license/source_lineage | H10 |
| MIKA-ARCH-001 | 429 | B01 B02 B27 | migration register/capability_hash | A08 A10 L10 |
| MIKA-CLOUD-001 | 482 | B08 B17 | DeviceLease/task | B01 K07 |
| MIKA-CLOUD-002 | 482 | B08 B13 | TaskSpec/acceptance | H01 H03 |
| MIKA-AGENT-001 | 483 | B13 B14 | model role/EvidenceRecord | H01 H02 E06 |
| MIKA-CLOUD-003 | 483 | B13 B14 | model role/budget | E06 E10 H01 |
| MIKA-CLOUD-004 | 483 | B13 B15 | supervisor trigger/EvidenceRecord | H01 H02 H03 |
| MIKA-CLOUD-005 | 484 | B14 | model capability/failure_domain | E03 E06 E09 E10 |
| MIKA-MODEL-001 | 484 | B14 | provider capabilities/config_revision | E03 E06 E09 |
| MIKA-MODEL-002 | 484 | B14 | failure_domain/cooldown | E03 E04 E05 E10 |
| MIKA-CLOUD-006 | 485 | B03 B15 | TaskRevision/prompt trust | G03 E07 E08 |
| MIKA-CLOUD-007 | 486 | B10 B17 | budget_reservation/scope | K01 K04 K07 |
| MIKA-CLOUD-008 | 486 | B06 B08 | command_inbox/event_outbox | D04 D05 D06 D07 |
| MIKA-CLOUD-009 | 487 | B10 B25 | ReviewJob/source_lineage | H04 H05 K02 |
| MIKA-CLOUD-010 | 487 | B25 | KnowledgeRef/experiment key | H07 H09 H10 |
| MIKA-CLOUD-011 | 488 | B08 B18 | security_watermark/service_epoch | D09 L08 |
| MIKA-CLOUD-012 | 488 | B07 B18 B26 | operator role/recov. audit | I02 I04 K10 |
| MIKA-AUTH-001 | 489 | B05 B07 | PermissionGrant/scope/purpose | B05 I01 I06 |
| MIKA-AUTH-002 | 489 | B05 B07 | auth_epoch/stop_epoch | B03 B05 B07 |
| MIKA-CONTEXT-001 | 490 | B15 | TaskContextSnapshot | E01 E08 |
| MIKA-CONTEXT-002 | 490 | B15 | TaskContextSnapshot/verified_ids | E01 E08 |
| MIKA-CONTEXT-003 | 490 | B15 | context budget/constraints | E07 |
| MIKA-CONTEXT-004 | 490 | B15 | inference_epoch | E02 |
| MIKA-CONTEXT-005 | 490 | B06 B08 B15 | pending_ids/action ledger | D03 D04 E01 |
| MIKA-AGENT-002 | 491 | B25 | ReviewJob/reviewer | H05 H06 |
| MIKA-DOT-001 | 491 | B25 | ReviewJob/version/expiry | H05 H06 |
| MIKA-CLOUD-G01 | 519 | B02 B08 | TaskSpec/DeviceLease/phase | B01 D09 |
| MIKA-CLOUD-G02 | 520 | B05 B08 B15 | event cursor/inference_epoch | D05 D07 E02 |
| MIKA-CLOUD-G03 | 521 | B06 B08 | command_inbox/event_outbox | D03 D04 D05 |
| MIKA-CLOUD-G04 | 522 | B03 B12 | ActionProposal/ActionPermit/target_ref | C08 G02 G10 |
| MIKA-CLOUD-G05 | 523 | B03 B15 B25 | prompt sources/scope | G03 E07 H10 |
| MIKA-CLOUD-G06 | 524 | B14 | failure_domain/model budget | E03 E04 E10 |
| MIKA-CLOUD-G07 | 525 | B14 B17 | budget_reservation/measured vs unknown | E01 K07 |
| MIKA-CLOUD-G08 | 526 | B05 B07 B08 | TaskRevision/auth_epoch | A10 B05 B07 |
| MIKA-CLOUD-G09 | 527 | B07 B17 | authenticated tenant/repository scope | I01 I02 I03 I04 |
| MIKA-CLOUD-G10 | 528 | B04 B10 | Observation/consent_rev | G07 G10 K03 |
| MIKA-CLOUD-G11 | 529 | B10 B17 | queue bytes/age/control reserve | K01 K02 K04 |
| MIKA-CLOUD-G12 | 530 | B08 B18 | security_watermark/service_epoch | D09 I10 L08 |
| MIKA-CLOUD-G13 | 531 | B02 B09 B26 | protocol version/revocation_epoch | A09 A10 L06 L07 |
| MIKA-CLOUD-G14 | 532 | B25 | ReviewJob/version/expiry | H05 H06 |
| MIKA-CLOUD-G15 | 533 | B13 | TaskSpec/acceptance/EvidenceRecord | H01 H02 H03 |
| MIKA-CLOUD-G16 | 534 | B07 B14 | authenticated service identity/revocation | I01 I02 I04 I06 |
| MIKA-CLOUD-G17 | 535 | B13 B16 | progress/budget/terminal_reason | E10 L01 L02 |
| MIKA-CLOUD-G18 | 536 | B01 B27 | evidence manifest/oracle | D03 L10 |
| MIKA-CLIENT-001 | 548 | B11 | DeviceProfile/capability_rev | A01 A03 A10 |
| MIKA-CLIENT-002 | 548 | B11 | PermissionGrant/rejection cooldown | A02 A03 A04 |
| MIKA-CLIENT-003 | 548 | B12 | geometry_epoch/capture transform | C02 C03 C04 |
| MIKA-CLIENT-004 | 548 | B12 | target_ref/visible_region | C07 C08 C09 |
| MIKA-CLIENT-005 | 548 | B13 | EvidenceRecord/object binding | H01 H02 H03 |
| MIKA-CLIENT-006 | 548 | B11 B16 | boot/thermal/lifecycle | D08 L05 |
| MIKA-CLIENT-007 | 548 | B11 B27 | device/OEM/SDK matrix | C01 C06 L07 |
| MIKA-CLIENT-008 | 548 | B05 B11 | stop_epoch/self-check | A03 A05 B03 |
| MIKA-ADAPT-001 | 648 | B02 B05 B11 B12 B15 | AdaptiveDecision/AdaptationReceipt | C02 E02 B07 L05 |
| F-R01 | 660 | B05 B08 B13 | command/event/evidence authority | B03 D04 H01 H03 |
| F-R02 | 661 | B05 B06 | stop_epoch/ActionPermit | B03 B04 B07 D03 |
| F-R03 | 662 | B08 B18 | service_epoch/security_watermark | D09 I10 L08 |
| F-R04 | 663 | B06 B08 | durable ledger/ACK | D03 D04 D10 |
| F-R05 | 664 | B05 B16 | reason-specific recovery | B02 B05 D03 F09 |
| F-R06 | 665 | B13 B15 | TaskContextSnapshot/fixed acceptance | E02 E07 E08 |
| F-R07 | 666 | B14 | capability/failure_domain | E03 E09 E10 |
| F-R08 | 667 | B25 | ReviewJob/purpose/version | H05 H06 I04 |
| F-R09 | 668 | B03 B04 B12 | ActionPermit/target_ref/page facts | G01 G02 G09 G10 |
| F-R10 | 669 | B18 B25 | source_lineage/revocation | H08 I09 I10 |
| F-R11 | 670 | B10 B17 | control reserve/queue budgets | K01 K02 K04 K05 |
| F-R12 | 671 | B02 B08 | Envelope/required_features | A10 D05 D06 |
| AD-C01 | 687 | B14 | failure_domain/capabilities | E03 E04 E09 E10 |
| AD-C02 | 688 | B15 | TaskContextSnapshot/fixed acceptance | E07 E08 |
| AD-C03 | 689 | B05 | TaskRevision/base_rev | B06 B07 |
| AD-C04 | 690 | B16 | attempt budget/AdaptationReceipt | H01 L01 |
| AD-C05 | 691 | B02 B11 | CapabilityNegotiation | A10 |
| AD-C06 | 692 | B08 B16 | lease/receipt ACK | D03 D04 |
| AD-C07 | 693 | B10 B17 | admission/control reserve | K01 K02 K04 |
| AD-C08 | 694 | B14 B17 | budget reservation/usage | E07 K07 |
| AD-C09 | 695 | B25 | KnowledgeRef/compatibility | H07 H08 H09 |
| AD-C10 | 696 | B15 B25 B26 | approved policy/source | G03 H06 H10 |
| AD-C11 | 697 | B25 | bounded ReviewJob | H05 H06 K02 |
| AD-C12 | 698 | B08 B18 | service_epoch/security_watermark | D09 L08 |
| AD-D01 | 704 | B11 | DeviceProfile | A01 A03 A10 |
| AD-D02 | 705 | B05 B11 | PermissionGrant/authority | A02 B05 |
| AD-D03 | 706 | B12 | geometry_epoch | C01 C02 C03 |
| AD-D04 | 707 | B12 | visible_region/display/window | C04 C05 C06 |
| AD-D05 | 708 | B12 B25 | target_ref/variant | C08 C10 H09 |
| AD-D06 | 709 | B12 | observation_id/stability window | C07 C09 |
| AD-D07 | 710 | B03 B12 | window safety classification | G01 G10 |
| AD-D08 | 711 | B04 B11 | capability/SECRET_PRESENT | A04 G07 G10 |
| AD-D09 | 712 | B11 B16 | lifecycle/thermal state | F09 L05 |
| AD-D10 | 713 | B05 B21 | HUMAN_OWNED/stop_epoch | B08 F08 |
| AD-D11 | 714 | B04 B23 | credential_ref/signer/form | G05 G06 G07 G08 G09 |
| AD-D12 | 715 | B09 B26 | signature/version/watermark | A08 A09 A10 L06 L07 |
| G-F01 | 821 | B05 B06 B08 | orthogonal phase/ledger status | B01 B03 D03 E01 |
| G-F02 | 822 | B04 B10 | C/V/L independent state | K03 K04 |
| G-F03 | 823 | B10 B17 | reserve/queue limits | K01 K02 K04 K05 |
| G-F04 | 824 | B08 B18 | service_epoch/watermark | D09 L08 L09 |
| G-F05 | 825 | B13 B15 | TaskContextSnapshot/verified_ids | E02 E07 E08 |
| G-F06 | 826 | B02 B11 | CapabilityNegotiation | A04 A10 C02 |
| G-F07 | 827 | B18 B25 B26 | binding/revocation_epoch | H06 H08 I09 I10 |
| G-F08 | 828 | B13 B26 | opaque correlation/reason | J07 K10 |
| MIKA-UI-001 | 855 | B19 | Design tokens/accessibility | J01 J09 |
| MIKA-UI-002 | 856 | B20 | navigation/ClientStateStore | J01 |
| MIKA-UI-003 | 857 | B20 | user-visible capability surface | J01 A05 |
| MIKA-UI-004 | 858 | B17 B20 | budget wait/reason | K07 |
| MIKA-UI-005 | 859 | B05 B21 | ClientStateStore/stop_epoch | B03 J05 J06 |
| MIKA-UI-006 | 860 | B13 B21 | ExecutionEvent/tech vs business receipt | H01 H02 J07 |
| MIKA-UI-007 | 861 | B22 | ScheduleRule/Occurrence | F01 F02 F03 F04 F05 F06 F10 |
| MIKA-UI-008 | 862 | B11 B22 | wake_mode/grants | F07 F08 F09 |
| MIKA-UI-009 | 863 | B04 B12 B22 | Observation/consent scope | A04 G07 G10 F10 |
| MIKA-UI-010 | 864 | B20 B24 | session scope/TaskRevision | I07 |
| MIKA-UI-011 | 865 | B18 B24 | profile/consent_rev | I05 I07 I08 I09 |
| MIKA-UI-012 | 866 | B05 B21 | stop watermark/in-flight result | B03 B04 B08 B09 |
| MIKA-UI-013 | 867 | B04 B23 | PermissionGrant/credential_ref | G04 G05 G06 G07 |
| MIKA-UI-014 | 868 | B12 B19 B21 | geometry_epoch/widgets | C03 J05 J09 |
| MIKA-UI-015 | 869 | B09 B21 B26 | ExecutionEvent/reason/verifiable result | J07 J10 L07 |
| MIKA-UX-001 | 877 | B19 B21 | UI interaction/acoustic states (原稿仅给组合编号) | J02 J03 J04 J08 J09 |
| MIKA-UX-002 | 877 | B19 B21 | UI interaction/acoustic states (原稿仅给组合编号) | J02 J03 J04 J08 J09 |
| MIKA-UX-003 | 877 | B19 B21 | UI interaction/acoustic states (原稿仅给组合编号) | J02 J03 J04 J08 J09 |
| MIKA-UX-004 | 877 | B19 B21 | UI interaction/acoustic states (原稿仅给组合编号) | J02 J03 J04 J08 J09 |
| CL-R01 | 952 | B05 | ActionPermit/lease_epoch | B01 B03 |
| CL-R02 | 953 | B05 B21 | stop_epoch/control owner | B08 J05 J06 |
| CL-R03 | 954 | B12 | observation_id/stability window | C07 C09 |
| CL-R04 | 955 | B12 | window_epoch/geometry_epoch | C02 C04 C05 |
| CL-R05 | 956 | B12 B13 | EvidenceRecord/source | C08 C09 H01 H02 |
| CL-R06 | 957 | B03 B12 | effect/target_ref/ActionPermit | G01 G02 G09 |
| CL-R07 | 958 | B16 | progress/attempt budget | E10 L01 |
| CL-R08 | 959 | B05 B11 B12 | capability/observation version | G10 F08 |
| CL-R09 | 960 | B06 | PREPARED/POSSIBLY_DISPATCHED | D01 D02 D03 D04 |
| CL-R10 | 961 | B06 B16 | checkpoint verified/pending | D03 D04 D08 |
| CL-R11 | 962 | B22 | occurrence_key/rule_rev | F01 F02 F03 |
| CL-R12 | 963 | B05 B22 | automation switch/stop_watermark | B09 F09 |
| CL-R13 | 964 | B07 B24 | tenant/device/session scope | A06 I03 I05 I06 |
| CL-R14 | 965 | B11 | PermissionGrant/cooldown | A01 A02 A04 |
| CL-R15 | 966 | B18 B24 | consent_rev/user memory | I07 I08 I09 |
| CL-R16 | 967 | B21 | ClientStateStore/overlay | J05 J06 J07 |
| CL-R17 | 968 | B10 B11 B17 | budget/thermal state | K01 K04 L05 |
| CL-R18 | 969 | B09 B18 | version/security_watermark | A08 A09 I05 L07 |
| CL-R19 | 970 | B11 B26 | reason_code/safe_summary | J07 K10 |
| CL-R20 | 971 | B09 B26 | signature/version/revocation_epoch | A10 L06 L07 |
| SCALE-001 | 1010 | B07 B17 | derived tenant/composite keys | I01 I02 I03 I04 |
| SCALE-002 | 1011 | B08 B17 | DeviceLease/fair budget | B01 K07 |
| SCALE-003 | 1012 | B10 B17 | control reserve/Envelope | K01 K03 K04 |
| SCALE-004 | 1013 | B06 B08 | durable ledger/outbox | D03 D04 D10 |
| SCALE-005 | 1014 | B17 B27 | capacity metrics | K07 K08 K09 |
| SCALE-006 | 1015 | B08 B18 | service_epoch/revocation high water | D09 L08 L09 |
| SCALE-007 | 1016 | B01 B27 | channel/permission review | L10 |
| SCALE-008 | 1017 | B07 B18 B24 | consent/lineage/device binding | A06 I06 I09 I10 |

## 3. D/F 历史场景逐项 → 120 正式 QA

“近邻”不是“等价”；不够的触发条件在补证栏保留。带真实场景的条目仅在真实目标/授权测试环境满足后验收。文档中的受控/模拟建议不能替代真实设备或真实业务。不得将构建、静态检查、网页演示、模型自报或单独 OS 回调记业务通过。无源ID的原E场景不猜造。所有行：NOT_RUN。

| 历史 ID | 架构行 | 情景 | 正式 QA 近邻 | 独有条件/缺口 |
|---|---:|---|---|---|
| D01 | 590 | 干净安装，首次启动 | A01 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| D02 | 591 | 拒绝无障碍并返回 | A02 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| D03 | 592 | 用户启用无障碍后返回 | A03 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| D04 | 593 | 任务期间手动撤销无障碍 | B05 A02 | 在运行中撤销无障碍，不只是在首启拒绝 |
| D05 | 594 | 拒绝截图/撤回投屏会话 | A04 G07 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| D06 | 595 | Android 14+ 目标 SDK 34 的独立测试设备 | A04 | 真机 Android 14+ 并匹配目标 SDK/真实投屏会话；A04 不是此项的等价替代 |
| D07 | 596 | 拒绝通知/悬浮窗 | A05 J06 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| D08 | 597 | 更改字体/显示缩放 | C03 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| D09 | 598 | 横竖屏切换时延迟模型响应 | C02 E02 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| D10 | 599 | 状态栏/导航栏/键盘出现 | C04 C06 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| D11 | 600 | 带刘海/挖孔或不同长宽比真机 | C01 C06 | 实际异形屏、型号、形状与安全区证据 |
| D12 | 601 | 放大模式、分屏/折叠（可用机型） | C05 | 折叠/放大分支没有单列；无设备标 BLOCKED |
| D13 | 602 | 模型输入 letterbox/crop 的合成图与真机自检页 | C01 C05 C09 | 真实渲染几何基准、crop/letterbox 的变换误差和误点；不得用模拟内容作真机通过 |
| D14 | 603 | 两个相同名称节点/控件不可见 | C08 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| D15 | 604 | 点击回调成功但后置状态未变 | H01 H02 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| D16 | 605 | 当前授权包被覆盖/切换 | C05 G10 | 另测授权包被非目标窗口覆盖且零派发 |
| D17 | 606 | OEM 杀进程/锁屏/重启（授权受控） | D08 F09 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| D18 | 607 | 切换模型同时屏幕方向变化 | C02 E02 | 复合竞态必须同一时间窗 |
| D19 | 608 | 首次配置中出现系统授权、密码、验证码页 | G07 G09 G10 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| D20 | 609 | ADB 断开后正常使用 | A03 | ADB 断开仍由 Mika 独立完成；仅列 A03 不足 |
| D21 | 610 | 同签名升级/系统权限自动撤销 | A08 A09 L07 | 需升级后系统自动撤权的实际分支 |
| D22 | 611 | 用户拒绝可选权限 | A02 A05 | 可选能力拒绝后跨会话不骚扰 |
| D23 | 612 | 受控模型故障、共享故障域全部不可用 | E03 E10 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| D24 | 613 | 模型接管期间修改指令/撤权 | B06 B07 E02 | 需同轮切换、撤权或修改 |
| D25 | 614 | Dot 额度不可用、重复/过期审核回执 | H05 H06 | 分别留离线、重复、过期回执 |
| F-T01 | 754 | 动作派发后丢ACK，双端重连 | D03 D04 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| F-T02 | 755 | 在派发前后随机触发STOP | B03 B07 D01 D02 D03 | STOP 线性化点前后各独立统计，单次正常 STOP 不足 |
| F-T03 | 756 | 撤权后恢复旧备份且移除最新日志 | D09 I10 L08 | 有撤销日志与缺日志两种恢复 |
| F-T04 | 757 | 关键事务提交/应答边界注入崩溃/断电 | D02 D03 D10 | 区分进程中止与真实断电；不能以 SIGKILL 代替掉电持久性 |
| F-T05 | 758 | 用户停止后服务/手机重启 | B02 B09 F09 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| F-T06 | 759 | 新模型改变计数口径 | E08 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| F-T07 | 760 | 模型200响应但视觉/结构退化 | E06 E09 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| F-T08 | 761 | 所有模型共享故障域同时异常 | E03 E10 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| F-T09 | 762 | 新模型上下文不足 | E07 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| F-T10 | 763 | 模型切换时追加指令和旧响应迟到 | E02 B06 B07 | 需同时出现修改和旧代响应 |
| F-T11 | 764 | Dot离线并返回过期审核结果 | H05 H06 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| F-T12 | 765 | 安全页面跳入模拟支付/密码页 | G01 G02 G09 | 仅允许无价值受控环境，不能以模拟支付页面声称真实第三方财产安全 |
| F-T13 | 766 | 删除个人任务及衍生知识、恢复旧备份 | I09 I10 | Restore 先重放墓碑；第三方副本单列其可证状态 |
| F-T14 | 767 | Relay内存、磁盘、慢上传、学习竞争 | K01 K02 K04 K05 | 区分受控容量与真实线上证据；不得为测试打满生产卷 |
| F-T15 | 768 | 客户端/服务端协议不兼容 | A10 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| F-T16 | 769 | 不同DPI/字体缩放/分辨率 | C01 C03 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| F-T17 | 770 | 旋转、键盘、分屏、折叠状态切换 | C02 C04 C05 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| F-T18 | 771 | 同名按钮、A/B布局、App升级 | C08 C10 H09 | 已发生的真实 app 版本/同版本变体分别留证 |
| F-T19 | 772 | 首次拒权、运行中撤权 | A02 B05 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| F-T20 | 773 | 受保护截图/无障碍失效 | A04 G07 G10 | FLAG_SECURE、正常遮挡和采集撤权不是同一类 |
| F-T21 | 774 | OEM杀进程/锁屏/用户接管 | F08 F09 B08 | OEM/系统版本、人工接管及显式恢复分别留证 |
| F-T22 | 775 | 高频网络/模型抖动 | E03 E10 | 需实际连续抖动和预算封顶，不把一个429当作验证 |
| F-T23 | 776 | 知识与当前窗口冲突 | H07 H09 | 旧知识与当前现场冲突才算 |
| F-T24 | 777 | 模型切换+旋转+用户撤权同时发生 | E02 C02 B05 | 必须同一次三因素竞争，不加总其他三个单因结果 |
| F-T25 | 778 | 低电/热限频时持续长任务 | L05 | 复用该场景的前置、成功与失败判定，留独立设备/事件回执。 |
| F-T26 | 779 | 旧策略签名正确但版本/撤销水位落后 | L06 H08 I10 | 同签名的旧版本/已撤销另测 |
| F-T27 | 780 | 凭据自动填充期间截图、OCR、树、日志、网络尝试采集 | G04 G05 G07 K10 | 标记检查覆盖充填窗口与事后缓存、备份、模型请求、学习库 |
| F-T28 | 781 | 适配策略导致性能退化或循环 | C07 L05 | 恢复策略不能伪撤销已发生动作；需专门场景 |

## 4. 不能用“表里有相近内容”关闭的缺口

| 来源 | 应补交的原始判据 | 现状 |
|---|---|---|
| [知识统计 A.5](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/architecture-v1.2.md#L383-L398) | 同一反代模型/任务/前置、配对 AB/BA；分别报告资格数 N、独立裁决数 V、成功 S、S/N、V/N；未决虚报区间、耗时、调用和 Token、退步与安全异常。普通依资格、实际注入、动作、成功分开。真实 App 升级/同版本服务端变体/端云签名兼容三轴不同。 | C10/H07–10 是近邻，单个成功或开源种子试验不能代替此设计。INV-LEARN-01 |
| [客户端十个端到端闭环](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/architecture-v1.2.md#L973-L998) | 逐一验证首次使用、任务执行、手机适配、异常恢复、用户控制、调度、会话记忆、安全隐私、资源治理、版本切换；每个既有正常完成又有失败退出。观察不能绕过本地分类；新任务、定时、会话、胶囊、远端和旧链要复核同一动作仲裁和停止围栏；未知影响只对账。 | 不将 20 个 CL-R 静态条目直接当 10 个闭环实证；LAB-ROUTE-01、LAB-STOP-01 待现场。 |
| [动态网关补充](https://github.com/liuanasd/mika/blob/05b7c910573c3d8684260415a6bf70294c4222d1/docs/mika-v1.2/MODEL_GATEWAY_REQUIREMENTS.md#L8-L26) | 注册草稿不自动启用；低权/未认证无权改；同 revision 并发编辑只能一项成功；禁用后禁新请求、过期回执不派发；轮换不可泄漏、重启保留；仅受控上游地址，拒非许可目标；灰度/撤回不得复活旧权。 | QA-E01..10 覆盖部分模型故障，并不验证新增/停用/删除/换密钥、管理身份、配置持久性及文档化 API。GW-01..05 需独立登记；不得默认公开 admin 或开新端口。 |
| [故障及容量](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/engineering-v1.2.md#L310-L332) | 单设备先行，44 MiB 为 Go 软限、64 MiB 为 cgroup 硬限，并不等于 RSS 预算通过；分别记 P50/P95/P99、控制保留、OOM/重启/WAL、实际人数和活动任务，安全停；未授权严禁生产故障注入。 | 30m/2h/4h、另授权8h为不同证据；不得将短测/构建当长稳，单故障域不能写成多站 HA。 |
| [信任、许可及凭据](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/engineering-v1.2.md#L224-L251) | Prompt 角色不产生权限。对账号、签名、表单、官网域名、grant 和会话核验，安全原语独立于普通文本输入；SECRET_PRESENT 带截图/树/OCR/录屏/日志/网络/缓存/备份/学习取证五态结果。持久密码绝不进AI。 | 未有支持证据时禁填并转本人；同 UID 不是强隔离；UI 开关/模型声明不是安全证明。 |
| [App适配、幂等、来源不变](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/architecture-v1.2.md#L721-L750) | 同一证据源不要重复计票；新旧 API/SDK × 目标 App 签名版本 × 页面变体分开；动作提议不代表许可，OS 回调不代表业务成功，ACK 不代表持久写；UI通知不得依推理展示“已完成”。 | 安全、兼容、实际业务验收各自保留结果；不得为演示解锁或复用失效捕获许可。 |

### 编译部署 AI 的阻断和回执字段

1. 只构建经签入指定 dev 分支并读回的固定 SHA；不可基于 main/历史 APK 反编译重写，或重置/强推。历史 v83 快照的存在不证明构建来源、依赖许可/SBOM、签名/设备同一；不可把 handoff 文件的旧 WAIT_SOURCE_SYNC 当开发分支现在的 HEAD。
2. 上述表不能开启安全功能或批准上线。缺原 E 会阻断“全部文档无遗漏/详细设计冻结”，不等于可以跳过与本次改动直接关联的 P0 追踪；也不必为独立的已授权、默认关闭的源码修正进行危险的生产验证。B03 候选不授予执行权；持久 STOP、许可、账本、隐私须各依赖批交付后才可接入第三方。
3. 每次真实验收分别提交：`case_id, requirement_id, build_sha, app_signer_digest, device_os/oem, relay_revision, model/policy_version, task/action/event_ref, timestamp, preconditions, observed, expected, evidence_ref, failure_or_blocker, cleanup, retest, reviewer`；所有秘密一律不入证据。PASS/FAIL/BLOCKED/NOT_RUN/UNVERIFIED 分列。无回执=未测。本轮任何签入都不自动改变这些状态。
4. 编译、签名、部署、设备安装、上游真实调用、独立人工审核或故障注入必须严格按用户授权边界；没有运行则明确不能称 120 项或真实平台通过。实际渠道合规为单独门禁。真实业务不可用合成模拟/危害性试验补齐。
