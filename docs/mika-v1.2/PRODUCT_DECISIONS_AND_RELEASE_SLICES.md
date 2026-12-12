# Mika 整体重设计：产品契约、冲突裁决与阶段边界

> **本轮优先级：**以[普通读写与用户目标契约](V2_USER_GOAL_CONTRACT.md)和[新版交接](V2_HANDOFF.md)裁决与旧设计的差异。文档是要求，不是功能通过证据。

**性质：**产品与工程共同使用的候选决策稿，只描述重设计。保留 V1.2 的 24 章及附录、原工程规格、索引与证据，不把新方案写成既成源码或线上承诺。本文所称「保留」是保留需求/合格资产，不是批准某旧入口继续运行。没有执行、部署、签名、发版、调用模型、真实设备测试、审批知识或启动学习。

## 1. 用户得到什么；哪些能力并非产品承诺

- **即时任务：**用户说明目标并点一次「开始执行」即授权本次普通读写。云端不替用户预设业务范围；无历史、无模板、无种子、学习暂停时仍根据实时页面规划。不让用户选工作流，不回退到设置页。权限、控件、固有能力或可靠证据不足须具体说明。
- **执行中：**任何时候可在手机暂停、收窄、追加禁令、修订目标、接管或停止；扩大范围是新的设备授权，不是覆盖原令的「继续」。显示已验证进度、等待/未决和最后同步状态；比例没有分母就不显示。手机本地停止不依赖网络；远程按下不等于手机已停止。用户自行手动活动不会被悄悄当成 AI 成果。
- **结束后：**按独立证据给出已完成、部分、已停止或结果未知；允许结果反馈和纠错，不能由反馈替代客观证据。是否授权保留私人经验由用户另决定；默认无公共贡献，无训练、无自动发布。账号、设备解绑和数据删除各有入口；处置结果说明覆盖哪些储存及无法确认的第三方副本。
- **交互外形：**一款 Android APK、Mika · 暂时免费、首页/任务/会话/我的四个导航。首页默认云端、任务管理和最近记录皆取真实账本；状态胶囊、通知、应用内页面用同一状态投影。手机不显示模型钥匙、管理端点、工作流名称、内部提示词、学习数据库或模型隐藏推理。会话与操作手机分离；会话转任务需独立确认。本地临时离线只允许查看、收窄、撤权、停止、对账引导，不悄悄启新动作。
- **不承诺：**任意第三方可操作、后台永活、无需人工解锁、不限并发、永久免费供应、公共上架、隐私绝无风险或自动学得更快。安全门禁拒绝一次本可合法执行的动作，要报告可用性缺口；不能靠关掉门禁把演示做成功。

依据：[产品目的与旧证据](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/architecture-v1.2.md#L17-L50)、[正式 UI 与数据权利](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/architecture-v1.2.md#L851-L875)、[十个用户闭环](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/architecture-v1.2.md#L973-L1002)、[端侧设计/能力交集](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/engineering-v1.2.md#L57-L84)、[证据和会话记忆](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/engineering-v1.2.md#L278-L288)。

## 2. 每次采用规格条款先分四类

| 类别 | 决策人/约束 | 对工程的影响 | 不能用什么证明 |
|---|---|---|---|
| 永久禁止/当前项目硬约束 | 本地主体与平台安全优先；用户界定项目资源、数据及发布边界 | 未知先停；不可由模型输出、勾选「继续」、远程配置或兼容分支解除 | 用户后验反馈、管理员普通设置、较高成功率 |
| 当前版本范围 | 明确带时间或工作范围的产品决定，如当次目标内的普通修改、云端模型、默认单设备串行 | 可设计后继议题，不得在本候选中默认开放；更改须新决策与证据 | 旧任务的个别批准、旧版已经有同名按钮 |
| 设计目标/提案参数 | 可量化的体验、资源或未来扩展目标 | 预注册统计对象、比较条件；不满足就降载或停，不降低安全 | 历史单机峰、估计、设计图 |
| 验收证据/授权 | 同一目标版本、在获准条件实际产生的独立证据；构建、验收、上线分别授权 | 证据有范围/设备/模型/时间窗；设计、静态代码和历史记录独立栏 | 代码提交、原型交互、孤立单测、模型自报、另一个 SHA 的通过 |

永久财产禁令包括支付、转账、借贷、资产交易、绑卡、改密/安全绑定；验证码、金融秘密、身份核验资料与账号密码不进模型或学习。没有安全填充条件即本人手工；普通账号凭据卡是本机独立原语，不提供 AI 可读或复制的值。未获准不采截图或树；未知/最高敏感在采前关闭所有内容通道、作废旧缓存和出站队列，仍可本地 STOP。公共自动晋升=0、黄金快栈关闭，不部署本地模型/训练、不新增服务端/付费依赖/外部对象存储，不动 Caddy/443/Funnel/注册封口；Go 软目标 44 MiB，cgroup 硬限 64 MiB。设计依靠现有获准反代并不意味着上游不留存。数据持久存放现 VPS 的说法**不包括凭据及本地安全账本**；二者不强制上传。公开仓库放脱敏设计与可核指针，不放密钥、真实屏幕、用户原文、生产内部配置或私有素材。

依据：[永久/当期/预算明确区分](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/engineering-v1.2.md#L9-L19)、[隐私与保险库](https://github.com/liuanasd/mika/blob/94b886f61e35e661827a791ba43316e70df35fbc/docs/mika-v1.2/ANDROID_EXECUTION_PRIVACY_VAULT.md#L17-L42)、[学习与恢复](https://github.com/liuanasd/mika/blob/94b886f61e35e661827a791ba43316e70df35fbc/docs/mika-v1.2/APPENDIX_E_V2_CLOUD_REDESIGN.md#L45-L80)、[分批纪律](https://github.com/liuanasd/mika/blob/94b886f61e35e661827a791ba43316e70df35fbc/docs/mika-v1.2/IMPLEMENTATION_PLAN.md#L14-L26)。

## 3. 跨文档冲突裁决表

以固定 V1.2 的 J.1、工程方案和后继显式专项裁决为规范依据。后继文档的进度仅修正有证据的具体事实，不能赋予任何执行权；安全短板未解决不由“更新日期较晚”覆盖。下表「替换」针对解释或实现选择，不删除原记录。

| 旧说法/易混点 | 当前裁决/不满足时的退出 | 定位 |
|---|---|---|
| 必须先选预设工作流，或在本地用业务词典授予导航权限 | **替换。** 自然语言默认进入通用规划；已审知识只静默辅助。每个实际动作仍按任务范围、真实包/签名、当前页面、目标控件和本地原语判定；不能证明安全则暂停或报告不支持，不以字符串或模型自称只读授权 | [总规](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/architecture-v1.2.md#L123-L140)；[工程](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/engineering-v1.2.md#L226-L243) |
| 新架构＝删除旧功能/重写主干，或可绕开新版走老通道 | **替换。** 原 package、授权与非敏感合法旧数据按受审迁移合同保留；模型、旧任务、回放、前置启动、MCP、设置和调试入口统一经过同一围栏。旧语义无法保证隐私或 STOP 就定向禁用，不为“兼容”暗开第二执行器 | [旧入口审计](https://github.com/liuanasd/mika/blob/94b886f61e35e661827a791ba43316e70df35fbc/docs/mika-v1.2/ANDROID_EXECUTION_PRIVACY_VAULT.md#L5-L15)；[迁移](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/engineering-v1.2.md#L340-L354) |
| 早期三标签、免费营销/公开免邀、整页固定截图中的业务与额度数字 | **替换。** 四导航白色原生设计、自然语言、竖屏主工作态、真实反馈，保留受控账号/设备流程；「暂时免费」不是无限配额、无排队或允许陌生注册。控件大小、动态字体、分屏/OEM 强制的窗口变化应处理或安全降级，不把旧观察坐标继续用；本稿不授权解除已要求的主界面竖屏保护 | [UI](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/architecture-v1.2.md#L851-L879)；[对照原型，不作验收](https://github.com/liuanasd/mika/blob/94b886f61e35e661827a791ba43316e70df35fbc/docs/mika-v1.2/SOURCE_ARCHIVE_AND_APPENDIX_E_CLOSEOUT.md#L16-L53) |
| 先让长自主任务跑起来，再补用户中途修改；远端收到 STOP＝撤销设备已经派发的动作 | **替换。** 收窄、任务修订 CAS、离线停止、单设备租约与持久意向先交付；云端收到／持久／设备围栏分别展示。只禁止围栏之后的新派发；可能已交 OS 的动作记 UNKNOWN 并只读对账 | [修订](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/architecture-v1.2.md#L81-L95)；[权威状态](https://github.com/liuanasd/mika/blob/94b886f61e35e661827a791ba43316e70df35fbc/docs/mika-v1.2/APPENDIX_E_V2_CLOUD_REDESIGN.md#L18-L43) |
| 观察到“点击成功”或“用户说完成”即可宣告任务达成 | **替换。** 每单固化对象、去重键、成功谓词及最低证据等级；E1 证明尝试/拦截，E2 可证有限只读页面谓词，涉业务结果需要相应独立回执（E3）。人工标签可说明体验，不填补丢失的后验；模型切源不改变分母/标准 | [证据](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/engineering-v1.2.md#L278-L286)；[E-v2](https://github.com/liuanasd/mika/blob/94b886f61e35e661827a791ba43316e70df35fbc/docs/mika-v1.2/APPENDIX_E_V2_CLOUD_REDESIGN.md#L57-L65) |
| “拟人”、自动过登录或验证码、长期许可等于自动解锁/随时启动 | **否决。** 按平台合法能力与任务授权调度，不能规避平台风控；锁屏/风控/验证码停并等待用户。停止 AI 后用户自行操作，回来须新鲜现场与新许可。启动权、数据用途与单次动作授权互不推导 | [调度](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/architecture-v1.2.md#L988-L998)；[J.1](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/architecture-v1.2.md#L1019-L1027) |
| BOSS 等普通外写收到人工确认即可发；永久禁止只是一种更高风险的可确认操作 | **否决。** 用户目标内的普通创建、编辑与保存可执行；对外发送或不可逆效果另核对象、内容及一次授权。测试场景不向真实第三方外发。财产和认证安全永不进入普通写扩展。历史 Settings/BOSS 回执不证明按钮级真实覆盖；不造危险动作取证 | [静态范围](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/engineering-v1.2.md#L9-L19)；[历史证据边界](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/architecture-v1.2.md#L25-L36) |
| 反代万能、所有模型共享权限；Dot / 第二模型必须在线才工作 | **替换。** 仅已许可云端模型，独立的管理资格与受限能力投影；新/变更路由先验证能力、共同故障域及合法额度再启用，不换身份规避 429。不兼容就 WAIT_MODEL；Dot 是可选离线审核，不在实时动作链。普通用户与工作模型不得管理密钥或直接查全库 | [B14](https://github.com/liuanasd/mika/blob/94b886f61e35e661827a791ba43316e70df35fbc/docs/mika-v1.2/MODEL_GATEWAY_REQUIREMENTS.md#L1-L25)；[云侧决策](https://github.com/liuanasd/mika/blob/94b886f61e35e661827a791ba43316e70df35fbc/docs/mika-v1.2/APPENDIX_E_V2_CLOUD_REDESIGN.md#L57-L65) |
| 图片、日志和学习资料可先过 Relay/模型再说；需要持久化就写固额 1 GiB | **替换。** 三通道 C/V/L，先本地隐私准入；控制小信封优先； V/L 使用既有已批准旁路，缺条件则不传不是回退。1 GiB 是学习总上限非预算承诺；距磁盘水位、预留 WAL/备份恢复量、队列上限任一使余额为零即停学习 | [J.1](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/architecture-v1.2.md#L1019-L1027)；[容量](https://github.com/liuanasd/mika/blob/94b886f61e35e661827a791ba43316e70df35fbc/docs/mika-v1.2/APPENDIX_E_V2_CLOUD_REDESIGN.md#L45-L55) |
| 先用私人经验再补撤销；“命中”、发送或模型 HTTP 200 就等于收益 | **替换。** 私人首次复用同时交付校验、版本兼容、缓存水位及撤销墓碑；保留入口和末页锚点的不同用途，合计 800 字符预算。分别记录符合条件/实际发送/上游响应/后验表现/真实对照；公共学习独立同意审查，不以 n=1 或数量增长宣告提速 | [知识管线](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/architecture-v1.2.md#L123-L146)；[云端](https://github.com/liuanasd/mika/blob/94b886f61e35e661827a791ba43316e70df35fbc/docs/mika-v1.2/APPENDIX_E_V2_CLOUD_REDESIGN.md#L57-L75) |
| Kotlin/Go 已有类型/JSON schema 或 E-v2 写过的接口可直接调用；源码最新即可发 OTA | **否决。** 几个设计层相互绑定但不替代接线、兼容、密钥轮换、实际验收、签名、用户安装确认。旧端不识别关键安全条件必须拒绝，不能回落。配置更新只可在编译硬闸内收窄；APK 通过同应用同证书更高版本与合法系统安装器 | [ICD 候选](https://github.com/liuanasd/mika/blob/94b886f61e35e661827a791ba43316e70df35fbc/docs/mika-v1.2/CONTROL_ICD_V2.md#L1-L22)；[构建交接](https://github.com/liuanasd/mika/blob/94b886f61e35e661827a791ba43316e70df35fbc/docs/mika-v1.2/BUILD_DEPLOY_AI_HANDOFF.md#L11-L40) |
| 原 E 缺件会永远阻塞新设计，或新 E-v2 可宣布等同旧 E；120、25、53、150 可加总为“已测” | **替换。** 历史 E 的来源缺失仍记账；后续授权的新 E-v2 能独立充当开发输入，不冒认是旧稿复原。正式 QA 120、新 E2 25、D/F 历史 25/28、150 具名需求下界各有单独分母；所有新验收未经执行。本次子代理设计评审不是最终 Codex 全仓复审 | [新 E 决议](https://github.com/liuanasd/mika/blob/94b886f61e35e661827a791ba43316e70df35fbc/docs/mika-v1.2/SOURCE_ARCHIVE_AND_APPENDIX_E_CLOSEOUT.md#L108-L112)；[母表](https://github.com/liuanasd/mika/blob/94b886f61e35e661827a791ba43316e70df35fbc/docs/mika-v1.2/FINAL_EVIDENCE_SIGNOFF.md#L5-L25) |
| 旧文允许模拟轨迹容量试验或每批全编，可代替上线真机；GitHub 权威等于放所有原件 | **否决。** 锁集成 SHA 编译，同一版本由用户真机试用，达到预期后再做原生 Codex 完整审查；隔离/桩/合成不能替代且未经当前授权不执行。实际业务用 Mika 自身、真实安卓/VPS/外部云模型、安全专用账号；缺真多机/实 429/现场验证码/时长不足均分列。Git 记录公开可审事实，保密证据留授权私域 | [旧提案](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/engineering-v1.2.md#L316-L332)；[新交接](https://github.com/liuanasd/mika/blob/94b886f61e35e661827a791ba43316e70df35fbc/docs/mika-v1.2/BUILD_DEPLOY_AI_HANDOFF.md#L33-L46)；[签收](https://github.com/liuanasd/mika/blob/94b886f61e35e661827a791ba43316e70df35fbc/docs/mika-v1.2/FINAL_EVIDENCE_SIGNOFF.md#L42-L68) |

## 4. 六个交付切片，不引入第三套计划

R0–R6 是架构里程碑；B00–B27 是开发粒度；S0–S4 是**容量成熟度**而非实施阶段。下表只把原有条目按用户可体验/可证的退出条件归并，不重排安全依赖。某阶段的基础硬闸可先做设计或实现，不等于其产品能力已开放。每个条件都待后续独立授权及实证，绝无本次 PASS。

| 产品切片 | 关联原计划 | 交付边界与最低验收 | 不满足时产品行为 |
|---|---|---|---|
| ① 可识别、可撤回的可信底座 | R0/R1；B00–B08（源码候选）、B11 前置；S0 | 版本/签名/依赖/权利/旧入口账本；唯一 ICD；本地隐私与持久动作、授权/租约/停止/修订、租户与设备隔离贯通全部实际入口；真实 STOP、生效后的零新派发以及重复/乱序应用证据 | 不开新执行链，只允许撤权、诊断、受限迁移及账本对账 |
| ② 可证明的一次普通读写任务 | R2；B09–B15（含 B11）；S0 | 初次自检→首页→受控设备任务→新鲜目标→执行前校验→独立结果；断线/拒权/缺模型有明确状态。须在无提示时完成普通创建并核实真实变化，不把完整管理控制台列为首单前提；同签名 OTA 另签收 | 可展示真实未达成；不借旧任务、模型自报或默认成功；没有可用模型不强跑 |
| ③ 可恢复、有边界的连续工作 | R3；B16–B18，依赖前两阶段；S0→经批准 S1 | 每阶段验证检查点、切模保留目标/禁令/已验集合、取消/接管与未知对账；30 分钟、2 小时、4 小时真机分别留证，8 小时进阶。多租户实际并发另报；删数据及真实备份恢复覆盖墓碑 | 不恢复旧许可/旧动作；缺独立水位先隔离；单设备通过不扩大用户容量 |
| ④ 可日用的操作、会话与安全中心 | R4；B19–B24；B19 视觉可先设计，**基础停止和零工作流首页不等 B19 才做** | 真实记录驱动四页/Island、屏幕按需识别、定时重叠及错过、临时会话、个人偏好、账户删除；Vault 仅在独立前置与全通道无泄漏达标时提供本机普通账号受限填充 | 权限/系统/供应商条件不足只降级对应功能；保留独立 STOP，凭据退人工，不损既有非敏感数据 |
| ⑤ 可撤销、可量效的知识复用 | R5；B25；依赖 B04/13/15/18/24 | 私人候选人工复审→范围匹配→现场校验→有界提示→实际结果；同条件真实 A/B，分别报告成功/失败/取消、实际步数/时延/Token、隐私/错用与分母。公共贡献单独许可，权重训练不做 | 不具备合格私人知识仍可走通用有界计划；无收益/样本小据实标明，风险即隔离或撤销 |
| ⑥ 安全更新、发布与按证据扩围 | R6；B26–B27（B09 APK 升级要求独立连续维护）；由实测决定 S1/S2，S3/S4 另批 | 热更新/回滚不复活撤销；收齐全仓 Code Review、同一最终源码与产物身份、授权真机/线上证据、真实容量/运维/许可、受控灰度停止条件后另行发布批准 | 缺签名/版本/许可/证据即不发布；不把单机备份写成跨机 HA，不借本次重设计购买服务或外推 SLA |

阶段来源：[R0–R6](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/engineering-v1.2.md#L340-L354)、[B00–B27 与依赖](https://github.com/liuanasd/mika/blob/94b886f61e35e661827a791ba43316e70df35fbc/docs/mika-v1.2/IMPLEMENTATION_PLAN.md#L28-L72)、[S0–S4](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/engineering-v1.2.md#L290-L332)、[联合验收与最终审核](https://github.com/liuanasd/mika/blob/94b886f61e35e661827a791ba43316e70df35fbc/docs/mika-v1.2/BUILD_DEPLOY_AI_HANDOFF.md#L58-L68)。指标例：44/64 MiB 属实际运行约束；历史约 74% 磁盘占用不是新测值，45/56 MiB 减载或 75%/85% 磁盘线须用真实负载校准；STOP 的本地/远程到达分计、零越界是门槛，时间 P95 是待测目标。[原始指标语义](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/architecture-v1.2.md#L214-L226) / [工程 SLO](https://github.com/liuanasd/mika/blob/baba9ed82703808f276588b6d99214494ceabb24/docs/mika-v1.2-handoff/engineering-v1.2.md#L328-L338)。

## 5. 决策记录与签收防遗漏

新发现冲突按 `decision_id / 原明确需求及适用版本 / 新要求及来源 / 在本候选保留·替换·当前禁用·永久禁止·未决 / 受影响的端、云、迁移、数据权利及失效边界 / 证据与否决条件 / 决策责任人` 登记。未知字段、授权范围、旁路留存、可信恢复水位、旧协议维持条件、真实设备兼容、供应商政策、目标平台许可未获证据，不可各实现者自行定成默认放行。保留原文和原版本，不以静默改写历史覆盖。

将每次交付分五层：**文档覆盖 → 源码接线 → 构建就绪 → 同版本真机/线上通过 → 发布获批**。只有第四层才能记实际效果，且须在同一设备/版本/任务/策略和相应分母上有独立证据。敏感泄漏、财产动作、越租户、未知重派、停止后新派动作、未经审查自动晋升均可独立否决；零观察只说明已观察窗口。若目标功能依赖未具条件的第三方/多机/跨版本，不假设成立，分记 NOT_RUN、BLOCKED 或 UNVERIFIED。整体重设计不覆盖原 150 条逐项溯源，新增/改判条目必须反向回填[追踪表](https://github.com/liuanasd/mika/blob/94b886f61e35e661827a791ba43316e70df35fbc/docs/mika-v1.2/AUDIT_02_TRACE_AND_QA.md)与[最终签收](https://github.com/liuanasd/mika/blob/94b886f61e35e661827a791ba43316e70df35fbc/docs/mika-v1.2/FINAL_EVIDENCE_SIGNOFF.md#L56-L74)；不把功能完成宣称为可上线。
