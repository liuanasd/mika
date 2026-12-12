# B02.1 — Mika 端云 ICD v2.0 候选：核心状态与围栏

> **适用范围：**以下是固定提交的旧候选/审计记录。新版授予本次目标所需的普通读写，不沿用第三方普通写整体禁用，也不允许旧调用口自行解锁。详见[用户目标协议](V2_USER_GOAL_CONTRACT.md)。永久禁项、隐私、停机和防重放不变。
日期：2026-12-11。父提交 e5c999540e9e87f2408ebf0f581fd2cf03911109；依据 V1.2 工程解决方案 §5/§6、IMPLEMENTATION_PLAN.md、HIGH_RISK_ENTRY_AUDIT.md。状态 CORE_CONTRACT_CANDIDATE（仅独立纯逻辑，不是已启用通信协议、生产安全边界或详细设计整体冻结）。
本批实现 Kotlin 与 Go 同语义类型、校验与状态迁移、共享56条fixture；不修改现有 /api/v1、TaskService、MCP、Relay、SQLite schema、权限、UI、配置或部署。不新增依赖。B02.2完成严格wire codec、完整消息体/错误响应与契约负例后，B03/B05/B06/B07/B08等接入可信运行时。部署由用户另行安排的AI负责。

## 1. 权威、信任与冲突裁决
| 域 | 唯一事实权威/约束 |
|---|---|
| 身份、租户、设备配对、任务目标、任务修订、云端租约及服务代次 | 云端经认证且事务持久化的记录；tenant/device从认证主体派生，绝不相信请求body或模型的自报身份。用户本地修改立即收紧，离线只允许冻结，重新联网完成云端修订后才能重新准入。 |
| 本地实际权限、设备接管、STOP、捕获隐私状态、是否真的派发OS动作 | 可信手机内核及持久账本；云端不能代替手机报告其实际状态。用户本地停止/撤权优先于网络与模型。 |
| 动作效果与业务完成 | 独立证据与固定验收谓词；工具回调、HTTP成功、模型文字、任务状态猜测均不能证明业务完成。云端保存经过验真的投影，不伪造设备事实。 |
| 模型与知识 | 不可信建议；不能构造认证主体、改变目标/验收、授予权限、解除财产/隐私硬闸或自行声明证据。 |
| UI、监督者与管理员 | 仅经认证、按角色/范围发控制请求或显示真实状态；不能覆盖手机安全判断。STOP、撤权、手动接管高优先级，不因学习或动效延迟。 |
遇到冲突、未知版本、无法确认恢复水位、权限不明或时钟/网络异常，默认不新增动作；不能靠回退、重试或旧接口降低安全要求。永久财产操作、验证秘密、自动解锁、未经授权写操作始终不允许；本期第三方写能力关闭。新协议不赋予任何新权限。

## 2. 版本与兼容（候选值）
- 拟用独立 major=2/minor=0 profile（未来 /api/v2，当前没有注册路由）。旧 /api/v1 仍为历史实现，不自动转成新版或降级执行；B03–B08接入前完整隔离未审旧路径，不能对用户宣称旧路径已安全。正式迁移同时验证客户端/云端兼容矩阵；旧客户端不具备新必需能力时只允许明确审核的只读/升级入口或拒绝。
- 协商字段 protocol_major:uint16、min_minor:uint16、max_minor:uint16、offered_capabilities、required_capabilities（字符串集合；wire长度/重复规则B02.2）。本地实现仅支持2.0，peer范围必须覆盖0；必须提供 fence_v1、stop_v1、unknown_v1；未知可选能力不启用，未知必需能力拒绝。双方都需协商，绑定认证会话、真实实现及能力摘要；不信仅凭版本号/声称capability。0.6.3不得因为此库存在就自动宣告支持。
- 兼容函数只校验形状/交集，不负责鉴权、TLS、实际能力探测或wire解析。真正生产协商/路由/认证见B02.2/B07。
- 所有ID为1–96 ASCII，首位字母/数字，其余字母数字及 . _ : -。新版租户拒绝保留旧名 default/global，历史数据来源不明进入隔离迁移，不默认公开。ID格式不是授权。
- 所有epoch/revision为正整数 1..9007199254740991（JSON安全整数上限），Kotlin Long / Go int64；零、溢出、负值拒绝。每个权威域持久化单调递增、不得回绕/回退；将耗尽时拒绝新任务并重新授权新的身份空间。禁止将不同代次混用为一个排序值。
- Wire将使用snake_case规范名及严格类型，必填字段缺失、重复键、额外安全字段、未知枚举、浮点/溢出拒绝；B02.1不实现JSON codec、不使用Kotlin/Go字段默认名直接发网络。B02.2再定义具体schema、解析上限、规范化及哈希。所有传输必须受现有安全通道与权限保护。

## 3. Fence 核心字段（两端已实现内部类型）
| 规范字段 | 类型 | 产生者/用途 |
|---|---|---|
| tenant_id, device_id, task_id | ID | 认证主体/云端任务；必须全相等，禁止跨租户/设备 |
| boot_id | ID | 设备执行运行时 incarnation，每次进程或设备重启产生新值；不使用硬件序号、不得复用旧执行会话 |
| service_epoch | counter | 云端服务恢复/新代，持久安全水位；恢复完整性不明则重新配对授权，禁止复用旧许可 |
| lease_epoch | counter | 云端每设备唯一有效租约代次；每次替换或重新领取递增，旧租约失效 |
| task_revision | counter | 用户目标/追加禁令的最新云端版本（V1.2 task_rev同义，迁移显式映射；不双写别名） |
| auth_epoch | counter | 授权/撤权水位（审计grant_revision含义在此统一），本地更严格权限立即生效 |
| stop_epoch | counter | 当前停止水位；本地STOP即冻结当前许可，恢复只能建立明确授权的新任务/新执行代 |
| policy_epoch | counter | 安全策略修订（policy_revision同义）；版本变化需重新验证，不可放宽永久硬闸 |
| inference_epoch | counter | 当前推理代；切换模型、重规划、用户修订使旧回复无效 |
| privacy_epoch | counter | 手机隐私状态变更代次；敏感出现/离开均废弃旧帧/许可 |
| observation_id | ID | 当前可信观察；几何/窗口/目标稳定性等后续结构化绑定，旧帧不得复用 |
| scope_digest | 64 lowercase hex | 已校验授权范围及策略引用的SHA-256摘要；不对凭据/验证码/敏感输入做可猜测摘要；规范化在B02.2定义 |
Fence只表示需相等的安全上下文，不含秘密、真实页面、模型指令；不能被视作签名、授权或一次性ActionPermit。任何字段变动使旧候选失效，旧回执仍可通过独立审计/对账入口记录真实事实，不能重新驱动动作。
真实ActionPermit（B03/B05/B06/B12）另含 action_id、命令/观察关联、目标、允许verb、geometry_revision、许可范围、过期及一次性消耗；必须源于可信运行时，独立财产/隐私/权限检查和实际派发前原子再校验。不得从模型JSON反序列化LocalState、Proof、fenceRecorded、allInFlightClassified、unresolvedAction等可信数据。MATCH_ONLY只是纯逻辑比较结果，绝不作为OS派发授权。

## 4. 设备租约、重试与时钟
拟定30,000ms最大TTL，仅为初始保守候选上限，不是测得的最优值；续期/心跳初始建议10s内，B08/B10按实测时延和平台限制收敛。云端事务保证每台物理设备至多一个有效动作租约；grant按认证的设备/任务/boot/service/lease代次、request_id、capability_hash绑定。发出新租约前确认前租约已被设备持久fence或超过安全回收期限；即使租约过期仍不能推断在途副作用完成。旧设备/旧进程不得继续派发。
手机用本机单调时钟（Android elapsedRealtime，含休眠）在发送请求前记 sent_elapsed_ms。收到已认证且对应唯一request_id的grant，候选本地截止为 sent_elapsed_ms+ttl_ms，而非接收时间+TTL；拒绝无关联/迟到/重复延长的grant、时钟异常或超上限。服务器TTL从服务器接受请求后开始计，服务器端保留更保守安全回收窗口；实际跨主机时钟漂移安全裕量、暂停/系统休眠与服务恢复机制须在B08验证，纯函数不声称物理时间绝对保证。续期必须是独立已授权grant、重新校验当前代次，缓存/重放不得延长。控制通道中断立即不领新动作，已在途仅取消/对账；心跳存活判定来自可信runtime，不信请求body，不保证网络故障瞬时检测。
lease_deadline_elapsed_ms/now_elapsed_ms是本机局部值，不跨主机传送比较；本批conservativeDeadline仅做有界算术，实际可信状态、证据与原子锁归后续批次。
请求重传复用原request_id/step_id与原始规范化内容hash。同键同内容返回存储的结果；同键不同内容E_REPLAY_CONFLICT；动作ID在持久账本中一次性且不可重派发。推理重试与实际动作执行分开，不允许因HTTP超时重做实际操作。

## 5. 状态机与停止围栏
任务状态候选：QUEUED, RUNNING, WAIT_CONTROL, WAIT_MODEL, WAIT_UNLOCK, WAIT_CAPTURE_CONSENT, WAIT_USER, WAIT_PERMISSION, WAIT_RECONCILE, BLOCKED_PLATFORM, SUCCEEDED, FAILED, CANCELLED。
设备控制：IDLE, AI_OWNED, HUMAN_OWNED, FENCED, OFFLINE。任务/设备/停止/动作结果是独立维度，不能由某一状态推导其他状态。只有RUNNING + AI_OWNED + 在线可信控制 + 有效租约 + 当前Fence全匹配 + 无未决动作才得到MATCH_ONLY；还要经过真正的本地可信授权、目标检查和派发前再校验。具体任务全状态转移、恢复原因和事件序列B02.2补齐。
停止状态单向：
- OPEN→STOP_REQUESTED：收到明确停止意图；本地立即在仲裁器关掉新增派发，停止高于普通队列与模型；写入 durable stop intent/stop_epoch。云端只收到请求时显示请求状态，不能冒充设备已停。
- STOP_REQUESTED→STOP_FENCED：可信设备持久围栏已生效，旧许可作废；云端须读到经认证且匹配当前stop/task/device代次的ACK。无法持久化时立即内存闭锁、拒绝新动作，报告E_STORAGE_UNAVAILABLE，不发确认；重启后不明状态fail closed。
- STOP_FENCED→STOP_CONFIRMED：围栏ACK有效且所有已在途动作完成分类。允许分类为UNKNOWN且尚未对账成功；只允许后续只读对账，绝不恢复执行。这与V1.2 §6的停止含义一致。
- STOP_CONFIRMED不可回OPEN。重复STOP命令按幂等账本重放相同ACK，不是重复状态跳转。显式恢复暂停与新建任务不同；用户停止的旧任务不可自动恢复，需明确新任务/授权及新代次。系统全局停止还需持久冻结未来定时/重启任务。旧任务UNKNOWN未解决时，即使新任务也不得在同一设备发出可能冲突的新动作。
竞争线性化点在本地可信仲裁器的最终OS派发边界，非云端请求返回或预校验。已交给Android/外部系统的动作可能无法撤回。STOP远端未到达时显示未确认，不承诺瞬时远程停止。B05/B06的真实实现必须验证竞态和持久事务，不能仅调用本批纯函数。

## 6. UNKNOWN 动作状态与证据
V1.2 PROPOSED/GUARDED属于准备阶段；本批只覆盖持久动作结果图，OS_RESULT/VERIFY属于后验过程而不是业务成功。
- PREPARED：持久意图，尚未跨过可能派发边界。只有可证明未跨过，才允许NOT_DISPATCHED；写入并确认耐久派发标记后进入POSSIBLY_DISPATCHED，才可能调用OS一次。
- POSSIBLY_DISPATCHED：OS可能已经收到。超时、崩溃、证据不完整→UNKNOWN；独立证据证实效果/无效果→VERIFIED_EFFECT/VERIFIED_NO_EFFECT。不得因超时、进程结束或返回失败标NOT_DISPATCHED。
- UNKNOWN：无重复执行入口；仅凭可信、独立、当前业务证据转VERIFIED_EFFECT或VERIFIED_NO_EFFECT，否则继续等待/人工。VERIFIED_NO_EFFECT不等于允许重试，若用户仍授权且重新规划，需要新动作ID及新许可。
- NOT_DISPATCHED / VERIFIED_EFFECT / VERIFIED_NO_EFFECT 为不可重新派发的终态；重复报告按账本幂等处理，不改状态。VERIFIED_EFFECT只证明本动作效果，不等于整个任务SUCCEEDED；证据等级与固定验收谓词在B13。
- allInFlightClassified是真实持久账本/ACK计算的布尔（POSSIBLY_DISPATCHED不可直接算已分类），UNKNOWN算分类但仍阻塞新增动作；unresolvedAction包括PREPARED/POSSIBLY_DISPATCHED/UNKNOWN等未决意图，作用域至少整个设备及相关任务，不局限当前任务。模型、客户端远端请求不得自报这些布尔来放行。
- canAdvanceAction/canAdvanceStop只验证状态图和证明类型；不能产生或验证真实证据，也不能替代数据库事务、CAS、顺序ACK及本地锁。

## 7. 接口边界及错误（B02.2 待补严格 wire）
| 消息/候选接口 | 最小请求/回执 | 权威 |
|---|---|---|
| Hello / capabilities | protocol_major,min_minor,max_minor,offered,required,boot_id,capability_hash | 双端协商、经认证绑定 |
| TaskRevision / Command | task_id,task_revision,command_id,auth_epoch,stop_epoch,用户意图/引用；返回持久接收与应用阶段 | 云端任务+本地强制控制 |
| Claim / Renew / FenceAck | request_id,device,boot,task,revision,service_epoch,lease_epoch,ttl_ms；ACK含精确代次与结果分类 | 云端唯一租约、手机真实围栏 |
| StepProposal / ActionPermit | step_id,inference_epoch,Fence,允许目标/verb/过期；许可仅本地生成 | 模型仅建议、设备最终校验 |
| ActionReceipt / Reconcile | action_id,device_seq,Fence,状态,证据引用,内容hash；ACK连续序列与冲突 | 设备账本与业务证据 |
本表不注册HTTP端点，不假定旧路由能兼容。B02.2定义严格JSON、重复键拒绝、消息上限、角色、schema/fixture、幂等、序列/ACK和错误响应。预校验内部结果 INVALID_INPUT、E_VERSION、E_STALE_FENCE、E_STOPPED、E_CONTROL_OFFLINE、E_LEASE、E_NOT_RUNNING、E_DEVICE_CONTROL、E_ACTION_PENDING、MATCH_ONLY（非wire成功、非授权）。对外错误映射需先经过身份验证；不可向未授权主体泄漏其他租户/对象存在性；UNKNOWN为动作状态，E_ACTION_UNKNOWN为等待对账条件，不能通用retry。其余E_AUTH/E_SCOPE/E_REPLAY_CONFLICT/E_PRIVACY_BLOCKED/E_PERMISSION_LOST/E_STORAGE_UNAVAILABLE等见B02.2。错误不回显真实秘密。

## 8. 需求→类型→测试→后续实现追踪
| ID | 不变量 | 两端纯逻辑 / 共享fixture | 正式验收与实现 |
|---|---|---|---|
| ICD-01 | 主版本/必需能力兼容，否则拒绝 | compatible / Compatible；version 6条 | QA-A10，B02.2/B11 |
| ICD-02 | 身份、修订、所有代次及观察/范围精确匹配；非法字段拒绝 | Fence.valid / Valid、checkPreflight；preflight 29条（含以下控制态） | QA-A06/A07/B03/B04/E01/E02/I01–I06，B03/B05/B07/B08/B15 |
| ICD-03 | 租约有界、发送时锚定、不接受过期 | conservativeDeadline；lease 5条，preflight expiry/offline | QA-B04/D04/E07，B08/B10；真实心跳/时钟/竞态未测 |
| ICD-04 | STOP单向、持久围栏、在途分类后确认 | canAdvanceStop；stop 7条，preflight stopped/manual | QA-B01–B10/D03/D08，B05/B06/B08 |
| ICD-05 | 未知副作用不重派发、只凭证据结单 | canAdvanceAction；action 9条、preflight pending | QA-D01–D04/H01–H04，B06/B13 |
| ICD-06 | 设备实际授权独立于模型，所有实际派发统一门禁 | 仅定义MATCH_ONLY非授权、状态权威和后续约束；尚无生产绑定 | QA-G01–G10，B03/B04/B05/B12 |
56项为独立合同样例，不是120项正式QA计数。证据：本地 Go 1.23.2 linux/amd64，隔离 stdlib 子包 GO111MODULE=off go test -count=1 -v，56个子用例PASS；Kotlin 1.9.0/JRE21 独立kotlinc编译精确生产源，测试体仅移除org.junit.Test import及@Test注解，main调用原runFixtures，56条PASS；并非Gradle/JUnit整合运行。提交的两个源码、两个测试及fixture Git blob与本地测试前原始文件逐一一致。未使用真实敏感数据/服务、未验证生产调用链、并发、SQLite、完整工程或真机。
用户在完整仓库可复查（JDK17和项目Gradle/Kotlin配置）：
- Linux：./gradlew :core:test -x repoTest --tests "com.wangzan101.mika.core.controlcontract.ControlContractTest"
- Windows：.\gradlew.bat :core:test -x repoTest --tests "com.wangzan101.mika.core.controlcontract.ControlContractTest"
- Go：cd companions/relay && go test -count=1 -v ./internal/controlcontract
上述完整仓库命令尚未运行。共享fixture位于docs/mika-v1.2/fixtures/control-contract-v2.tsv，两个测试从当前目录向父目录查找；仓库外独立发布需带对应fixture用于测试，未改变生产打包。

## 9. 开放问题与下一批
- 本批新协议major2及30秒TTL是设计候选决策，须在B02.2/B08复核，不是用户既定数值或现网配置。待定义确定性canonical scope hash、schema、严格wire decode、完整身份绑定、可信lease状态、命令序列/ACK、错误模型、真实状态转移/并发、跨版本降级门禁。
- B01整体仍OPEN/BLOCKED：实际完整源码安全审计、APK签名/构建/SBOM、附录E原文、现网配置/容量/OEM未完成。不将本批通过当成解除发布门禁。
- 下一批 B02.2：在同一候选包增加严格JSON wire envelope及兼容协商、命令/回执最小schema、共享wire正负fixture；完成核心状态/字段/错误码追踪，之后B03实现安全闸门。控制运行时接入之前不启用v2，部署AI无需执行此提交的上线操作。
