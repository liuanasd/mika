# REQUIREMENTS_TRACEABILITY — 审计批次 AUDIT-01（初始追踪，不冻结）

> **新版工程入口：**[用户目标与统一读写](V2_USER_GOAL_CONTRACT.md) · [端云配对交接](V2_HANDOFF.md) · [逐项真机登记](V2_REAL_DEVICE.tsv)。下文历史批次中“只允许查询”“第三方普通写一律关闭”和“旧端先跑”的限制不再是新版产品准则；永久安全边界、独立验真与版本证据仍有效。
基线：开发 6f390bd9f0a7066c1547812023063ea5817a7df7；固定交接 baba9ed82703808f276588b6d99214494ceabb24；总规格 blob cf193fad1c6a7457bc26587f764bf3c799490dc8，工程方案 blob 861bd50bf2ae0760381871bd58e6c2d84115710a。全文需求（含非表格及组合ID拆分）未完成；此文件仅是表格ID登记与当前P0逐条补缺。不得据本表声称完整覆盖。详见 [AUDIT_FINDINGS_01](AUDIT_FINDINGS_01.md)、[QA_BASELINE](QA_BASELINE.md)、[DOC_REVIEW_REGISTER](DOC_REVIEW_REGISTER.md)。
## 当前 B03 安全需求最小追踪（实际实现候选 vs 目标）
| 原始需求/来源 | 不变量 | 目标状态/字段 | 当前实现和差距 | 正常/故障测试登记 | 验收 |
|---|---|---|---|---|---|
| MIKA-SEC-001 / F-R09 / CL-R06 / 工程§7.1 | 永久财产/秘密/未知/第三方写拒绝，审批不放行 | effect,page,origin,binding,scope; DENY_PERMANENT/HOLD_PRIVACY | SafetyPolicy.screenCandidate；B03.2旧入口局部收紧；真实事实与实际执行门禁未接通 | QA-G01/G02/G09/G10；新增 SEC-01 安全只读候选；SEC-02 同名替身/未知效果无派发 | CANDIDATE / NOT_RUN |
| MIKA-CLOUD-G04 / 工程§4.2、7.1 | 工具真实绑定、严格原始参数、唯一目标，拒绝任意坐标与间接动作 | ActionProposal/ActionPermit；ref, snapshotId, verb, scope_digest | ToolRegistry.nativeCandidate + NativeToolArguments；未接实际入口，参数合法不能证明页面安全 | QA-G02/G10/C08；SEC-03 真实原生身份；SEC-04 重复键、替身、后台动作和手势回退拒绝 | CANDIDATE / NOT_RUN |
| MIKA-CLOUD-006/G05 / 审计11 | 可信政策与任务、限制、外部数据分离；数据不得改scope/验收/授权；预算保留硬约束 | TaskSpec, TaskRevision, Source/Use, policy_epoch | PromptTrustCompiler/ SafetyPolicy.mayPlace；可信来源由宿主提供，旧SystemPrompt/transform仍拼接，未实际序列化或联调 | QA-G03/E07/E08/H10；SEC-05 合法数据分域；SEC-06 OCR/知识/模型结果伪造角色、授权、验收失败 | CANDIDATE / NOT_RUN |
| CL-R01/CL-R09 / F-R02 / 工程§5.2–5.3、I.3 | 所有入口走唯一仲裁器，派发前最终检查，STOP优先 | action_id, task_rev, auth/lease/stop/inference/policy/observation epochs; PREPARED/POSSIBLY_DISPATCHED | ClosedExecutionGate仅返回Block；ToolDispatcher/ActionExecutor尚未接入，真实许可、原子围栏及持久账本依赖B05/06 | QA-B01/B03/B07/D01–04；SEC-07 缺事实/有效候选均不得派发；SEC-08 各旁路与STOP竞态 | CANDIDATE / NOT_RUN |
| MIKA-DATA-001/G10 / 工程§7.3 | 本地采集前分类，秘密全路径闭锁，不先上传再判断 | SECRET_PRESENT, consent_rev, redaction_version, purpose | B04/B23待做；Observe自动图、旧后台处理等仍待审 | QA-G07/G10/K10；SEC-09 合法脱敏最小采集；SEC-10 合成秘密零外发/未知页停 | NOT_STARTED / NOT_RUN |
| MIKA-CTRL-001 / F-R01/02/05 / CL-R02/12 | 动态追加和STOP/撤权P0，旧任务版本无效 | command_id, base_rev, task_rev, stop_epoch, STOP_REQUESTED/FENCED/CONFIRMED | B02候选合同，B05运行态未做；B16长任务不得提前启用 | QA-B02–B10/D08/D10；CTRL-01 修订成功；CTRL-02 迟到动作/断网停止 | CANDIDATE / NOT_RUN |
| MIKA-VAULT-001 / 工程§7.2 / 审计09 | 普通账号密码本地保存、受限一次填充、无AI原文；SECRET_PRESENT全路径拒绝 | credential_ref, signer, domain, grant, CAPTURE_SUSPENDED | B03.2b旧凭据清理不等同Vault；B04/B23待做 | QA-G04–G09/I05；VAULT-01 合法引用；VAULT-02 错目标/撤权/秘密泄露 | NOT_STARTED / NOT_RUN |
| MIKA-KNOW-001 / F-R10 / 工程§9 | 首次复用同时查时/用时验证、撤销、失效；公共晋升关闭 | KnowledgeRef, revocation_epoch, purpose, source lineage | B25/B26待做；历史golden开关等待迁移 | QA-H07/H08/H09/I09/I10；KNOW-01 合法复用；KNOW-02 撤销/过期/页面漂移 | NOT_STARTED / NOT_RUN |
## 原始架构表格 ID 行登记
以下 91 行由固定原稿表格扫描提取。组合ID仍未逐一拆分；非表格内ID及附录D/G/H/I未列出的自然语言要求仍待全文审核，不能以行数作为覆盖率。每行只登记来源，尚未建立完整唯一模块/API/测试链，状态 TRACE_OPEN。
| 原始ID或组合 | 原稿行 | 分类 | 状态 |
|---|---:|---|---|
| MIKA-CTRL-001 | 422 | 核心需求 | TRACE_OPEN |
| MIKA-SEC-001 | 423 | 核心需求 | TRACE_OPEN |
| MIKA-VAULT-001 | 424 | 核心需求 | TRACE_OPEN |
| MIKA-DATA-001 | 425 | 核心需求 | TRACE_OPEN |
| MIKA-KNOW-001 | 426 | 核心需求 | TRACE_OPEN |
| MIKA-QA-001 | 427 | 核心需求 | TRACE_OPEN |
| MIKA-KNOW-OS-001 | 428 | 核心需求 | TRACE_OPEN |
| MIKA-ARCH-001 | 429 | 核心需求 | TRACE_OPEN |
| MIKA-CLOUD-001/002 | 482 | 云端 | TRACE_OPEN |
| MIKA-CLOUD-003/004、MIKA-AGENT-001 | 483 | 云端 | TRACE_OPEN |
| MIKA-CLOUD-005、MIKA-MODEL-001/002 | 484 | 云端 | TRACE_OPEN |
| MIKA-CLOUD-006 | 485 | 云端 | TRACE_OPEN |
| MIKA-CLOUD-007/008 | 486 | 云端 | TRACE_OPEN |
| MIKA-CLOUD-009/010 | 487 | 云端 | TRACE_OPEN |
| MIKA-CLOUD-011/012 | 488 | 云端 | TRACE_OPEN |
| MIKA-AUTH-001/002 | 489 | 核心需求 | TRACE_OPEN |
| MIKA-CONTEXT-001/002/003/004/005 | 490 | 核心需求 | TRACE_OPEN |
| MIKA-AGENT-002、MIKA-DOT-001 | 491 | 核心需求 | TRACE_OPEN |
| MIKA-CLOUD-G01 | 519 | 云端 | TRACE_OPEN |
| MIKA-CLOUD-G02 | 520 | 云端 | TRACE_OPEN |
| MIKA-CLOUD-G03 | 521 | 云端 | TRACE_OPEN |
| MIKA-CLOUD-G04 | 522 | 云端 | TRACE_OPEN |
| MIKA-CLOUD-G05 | 523 | 云端 | TRACE_OPEN |
| MIKA-CLOUD-G06 | 524 | 云端 | TRACE_OPEN |
| MIKA-CLOUD-G07 | 525 | 云端 | TRACE_OPEN |
| MIKA-CLOUD-G08 | 526 | 云端 | TRACE_OPEN |
| MIKA-CLOUD-G09 | 527 | 云端 | TRACE_OPEN |
| MIKA-CLOUD-G10 | 528 | 云端 | TRACE_OPEN |
| MIKA-CLOUD-G11 | 529 | 云端 | TRACE_OPEN |
| MIKA-CLOUD-G12 | 530 | 云端 | TRACE_OPEN |
| MIKA-CLOUD-G13 | 531 | 云端 | TRACE_OPEN |
| MIKA-CLOUD-G14 | 532 | 云端 | TRACE_OPEN |
| MIKA-CLOUD-G15 | 533 | 云端 | TRACE_OPEN |
| MIKA-CLOUD-G16 | 534 | 云端 | TRACE_OPEN |
| MIKA-CLOUD-G17 | 535 | 云端 | TRACE_OPEN |
| MIKA-CLOUD-G18 | 536 | 云端 | TRACE_OPEN |
| F-R01 | 660 | 跨端不变量 | TRACE_OPEN |
| F-R02 | 661 | 跨端不变量 | TRACE_OPEN |
| F-R03 | 662 | 跨端不变量 | TRACE_OPEN |
| F-R04 | 663 | 跨端不变量 | TRACE_OPEN |
| F-R05 | 664 | 跨端不变量 | TRACE_OPEN |
| F-R06 | 665 | 跨端不变量 | TRACE_OPEN |
| F-R07 | 666 | 跨端不变量 | TRACE_OPEN |
| F-R08 | 667 | 跨端不变量 | TRACE_OPEN |
| F-R09 | 668 | 跨端不变量 | TRACE_OPEN |
| F-R10 | 669 | 跨端不变量 | TRACE_OPEN |
| F-R11 | 670 | 跨端不变量 | TRACE_OPEN |
| F-R12 | 671 | 跨端不变量 | TRACE_OPEN |
| MIKA-UI-001 | 855 | UI产品 | TRACE_OPEN |
| MIKA-UI-002 | 856 | UI产品 | TRACE_OPEN |
| MIKA-UI-003 | 857 | UI产品 | TRACE_OPEN |
| MIKA-UI-004 | 858 | UI产品 | TRACE_OPEN |
| MIKA-UI-005 | 859 | UI产品 | TRACE_OPEN |
| MIKA-UI-006 | 860 | UI产品 | TRACE_OPEN |
| MIKA-UI-007 | 861 | UI产品 | TRACE_OPEN |
| MIKA-UI-008 | 862 | UI产品 | TRACE_OPEN |
| MIKA-UI-009 | 863 | UI产品 | TRACE_OPEN |
| MIKA-UI-010 | 864 | UI产品 | TRACE_OPEN |
| MIKA-UI-011 | 865 | UI产品 | TRACE_OPEN |
| MIKA-UI-012 | 866 | UI产品 | TRACE_OPEN |
| MIKA-UI-013 | 867 | UI产品 | TRACE_OPEN |
| MIKA-UI-014 | 868 | UI产品 | TRACE_OPEN |
| MIKA-UI-015 | 869 | UI产品 | TRACE_OPEN |
| CL-R01 | 952 | 客户端健壮性 | TRACE_OPEN |
| CL-R02 | 953 | 客户端健壮性 | TRACE_OPEN |
| CL-R03 | 954 | 客户端健壮性 | TRACE_OPEN |
| CL-R04 | 955 | 客户端健壮性 | TRACE_OPEN |
| CL-R05 | 956 | 客户端健壮性 | TRACE_OPEN |
| CL-R06 | 957 | 客户端健壮性 | TRACE_OPEN |
| CL-R07 | 958 | 客户端健壮性 | TRACE_OPEN |
| CL-R08 | 959 | 客户端健壮性 | TRACE_OPEN |
| CL-R09 | 960 | 客户端健壮性 | TRACE_OPEN |
| CL-R10 | 961 | 客户端健壮性 | TRACE_OPEN |
| CL-R11 | 962 | 客户端健壮性 | TRACE_OPEN |
| CL-R12 | 963 | 客户端健壮性 | TRACE_OPEN |
| CL-R13 | 964 | 客户端健壮性 | TRACE_OPEN |
| CL-R14 | 965 | 客户端健壮性 | TRACE_OPEN |
| CL-R15 | 966 | 客户端健壮性 | TRACE_OPEN |
| CL-R16 | 967 | 客户端健壮性 | TRACE_OPEN |
| CL-R17 | 968 | 客户端健壮性 | TRACE_OPEN |
| CL-R18 | 969 | 客户端健壮性 | TRACE_OPEN |
| CL-R19 | 970 | 客户端健壮性 | TRACE_OPEN |
| CL-R20 | 971 | 客户端健壮性 | TRACE_OPEN |
| SCALE-001 | 1010 | 多租户/资源 | TRACE_OPEN |
| SCALE-002 | 1011 | 多租户/资源 | TRACE_OPEN |
| SCALE-003 | 1012 | 多租户/资源 | TRACE_OPEN |
| SCALE-004 | 1013 | 多租户/资源 | TRACE_OPEN |
| SCALE-005 | 1014 | 多租户/资源 | TRACE_OPEN |
| SCALE-006 | 1015 | 多租户/资源 | TRACE_OPEN |
| SCALE-007 | 1016 | 多租户/资源 | TRACE_OPEN |
| SCALE-008 | 1017 | 多租户/资源 | TRACE_OPEN |

新增 SEC/CTRL/VAULT/KNOW 测试ID为本次审计建议登记，未编写或执行。进入对应实施批次前需审查完整原文和既有测试、补唯一接口/状态/测试路径，不得用本文取代原设计。
