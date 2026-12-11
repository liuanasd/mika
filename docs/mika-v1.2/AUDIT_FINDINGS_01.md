# AUDIT-01 需求基线及 B03 安全复审
日期 2026-12-12；仅文档审核，冻结本轮业务修改。DEV 6f390bd9f0a7066c1547812023063ea5817a7df7，HANDOFF baba9ed82703808f276588b6d99214494ceabb24。用户授权审核并推送结果；未部署、未发版、未触发CI。
## 审核范围和裁决
- DEV 559 / HANDOFF 547 个Markdown，按路径+blob去重 562 版本，完整树未截断；全量清单见 DOC_REVIEW_REGISTER.md。只审了重点文档章节与源码，**未全文审阅所有Markdown**。不等同全量代码审计。
- 云盘 /Mika-开发与版本归档/01-基线与设计：两份 V1.2 MD及文档ZIP存在；02-开发版本为空；03-UI设计/V1.0 有 HTML、四态/总览PNG、UI ZIP。两份云盘MD读取首120行及末尾段；云盘总稿1029行，交接1032行；工程606 vs609行。对应末尾规范裁决/追踪内容一致，字节/行数不同，未做全文差异比对，不能认定完全相同。当前云盘文档和交接固定版本并列核验，未裁决冲突阻止实施。禁止将UI网页验证当Android验收。UI ZIP/历史报告及原E全文仍待补审。资源库独立审计报告关键12项与固定HANDOFF一致（已读取其前后段），历史审计是设计意见，不是本次运行证据。
- 总体架构保留；详细设计未冻结；B03.3a/b是候选，不具备运行时安全验收；正式发布 NO-GO。原始120个 QA ID 全部逐项登记，仍 NOT_RUN。新增追踪与测试登记是初稿，不是完整需求覆盖。所有旧文档保留，明确附录J.1优先及后续用户授权边界，不复活历史自动接力/自动解锁等已废弃要求。
## 高优先级发现（独立检查）
| ID | 优先级 | 事实/证据 | 修复与关闭条件 |
|---|---|---|---|
| AUD-01 | P0 | 工程§14要求逐条需求→实际字段/接口→测试，当前计划为批次级映射，附录E原文缺失 | 逐ID及自然语言分解；每个P0正反测试；缺E独立阻塞最终冻结。REQUIREMENTS_TRACEABILITY初稿 |
| AUD-02 | P0 | ClosedExecutionGate只有Block，SafetyPolicy.dispatchBlock无运行时调用；旧ToolDispatcher executeRead/execute/dispatch仍走旧链；实际统一门禁未证 | B03.3c1清点调用者、前置读屏/自动动作与端口；新版任何入口无可信许可不派发，不可fallback；B05/06持久许可后才能启用 |
| AUD-03 | P0 | PromptTrustCompiler.Entry可由宿主构造source/verified/text，编译器只检查标记而非验证实际来源；旧SystemPrompt、AgentLoop.promptTransform、DeskPrompt仍拼接 | B03.3c2限制可信构造和适配，系统政策只取编译资源，外部数据不入system，任务修订和验收独立验证；角色注入集成负例 |
| AUD-04 | P0 | 旧lockedCoreProtocol文字存在付款等高危操作经确认放行，与总稿J.1永久禁止冲突；旧敏感确认与直接端口并非已全审 | 按J.1收紧旧文案/fixture，永久禁令不得经人工确认由AI执行；全入口负例；用户停AI后本人处理 |
| AUD-05 | P0 | LaunchApp附加弹窗/后台watcher、Scroll可能手势回退、Observe可能采图；nativeCandidate仅身份及参数形状 | B03.3c/B04/B12逐项禁用未审副作用，使用可信窗口/签名/目标/观察；隐私必须在采集前判定 |
| AUD-06 | P0 | 隔离候选通过记录不能证明Android及真实设备安全；本轮未重跑既往66/144检查，未取得独立原始运行记录 | 按AGENTS.md定向Gradle、Linux CI全量、候选APK签名及真机验收另行获准；保留PASS历史报告，审计证据等级=REPORTED_NOT_REPRODUCED_THIS_AUDIT；不把其并入QA |
| AUD-07 | P0 | 计划B23实际Vault晚于B16长任务；J.1要求P0凭据安全先于长任务 | B04/B05实现全渠道秘密边界；B16前证明凭据使用全禁用或安全基本闭环，真正Vault填充仍B23验收后启用，不凭计划序号降低边界；若必须使用Vault的长任务则BLOCKED |
| AUD-08 | P0 | B20/21 UI后置，而CL-R02/12、MIKA-UI-012要求独立STOP/接管本地入口 | B05必须交付且测试最小既有UI/通知控制，未验证不能开始长任务；B21只替换展现并保持旧STOP到新验收 |
| AUD-09 | P0 | 总稿J.1图像逻辑旁路，Relay不得转发媒体；旧第4/8章描述存在历史冲突 | B04/B10禁止未批准旁路、不把图塞控制信封，64MiB限额及隔离压力实测；不改生产网络 |
| AUD-10 | P0 | AGENTS.md本地Windows禁止无过滤全量单测、UI/模型/权限须真机；旧交付记录的“完整编译后集中验收”不能省略真机门禁 | 定向测试使用 --tests；Windows不跑无过滤全量；Linux CI另授权；真机安装/脚本/截图及结果签收在发布前 |
| AUD-11 | P0 | B01源码、依赖/SBOM、许可证、签名/APK对应仍OPEN；大量历史文档未复核 | 继续读旧模块文档/接口/真实调用与迁移表；缺材料禁止宣称完整兼容及发布 |
| AUD-12 | P0 | 云盘与GitHub固定设计仅部分对照，UI资产未全文检验，云盘开发版本目录为空 | AUDIT-02 全文差异、补E、历史独立研究与UI资产审查；开发记录GitHub权威，云盘只作原始设计来源 |
## 原始独立审计12项处置（保留阻塞）
| 原审计 | 批次/约束 | 状态 |
|---|---|---|
| 01 分发独立门禁 | B02/B27，合法性重新验证 | OPEN |
| 02 定时/捕获 | B11/B22；required_capabilities/wake_mode, WAIT_CAPTURE_CONSENT/WAIT_UNLOCK/BLOCKED_PLATFORM | OPEN |
| 03 逐需求追踪 | AUDIT-01 初稿；AUDIT-02继续 | OPEN |
| 04 FULL等效持久性 | B06/B08真实写连接、掉电/满盘/WAL/恢复；性能不足降载不降安全 | OPEN |
| 05 容量 | B10/B17/B27单任务开始、控制资源优先、实测限流 | OPEN |
| 06 整机灾损 | B18；SINGLE_NODE_ACCEPTED_RISK仅候选，不代用户接受风险 | OPEN |
| 07 tenant | B07/B17复合键、索引、缓存、异步、管理隔离 | OPEN |
| 08 删除 | B18/B24/B25区分本地/第三方处理状态 | OPEN |
| 09 Vault | B04/B23 SECRET_PRESENT全渠道零泄漏，同UID非强隔离 | OPEN |
| 10 模型故障域 | B14真实维护者配置/验证、429/迟到/退化 | OPEN |
| 11 注入与权限 | B03.3c/B15/B25，独立授权、真实适配测试 | CANDIDATE/OPEN |
| 12 源码/许可/QA | B01/B27、AGENTS.md、120基线与新增用例 | OPEN |
## 恢复顺序
NEXT=AUDIT-02：优先两份V1.2云盘与固定交接全文差异、剩余章节、原E定位、历史研究及UI资产；逐条拆分需求ID、补非表格约束。然后分域阅读旧版相关AGENTS/architecture/design/specs/prompt/工具与模块README；按DOC_REVIEW_REGISTER记录覆盖。完成涉及B03的P0追踪和入口审查后才能继续B03.3c1；未关闭其他阶段的验收仍阻止实际启用/发布，不为了审查重写整个仓库。用户后续“继续”优先恢复审计，不直接跨至业务代码。未执行完整编译、真机、VPS/上游探测、正式QA、实际注入、性能或部署。
