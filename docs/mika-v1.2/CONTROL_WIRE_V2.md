# B02.2 — Mika 控制协议 v2.0 严格 Wire 候选
日期 2026-12-11；父提交 4168fab43f07a493a830dfed9bd6d17527eea02d。补充 CONTROL_ICD_V2.md，承接 B02.1 围栏与状态权威。仍是隔离协议候选，不注册生产 /api/v2，不改变 /api/v1、现有执行器、数据库、权限或部署。两端现阶段只支持 2.0。此文不是生产协议整体冻结或上线许可。

## 1. 编码及资源边界
- 一条消息只允许一个 JSON object，根精确字段 protocol_major、protocol_minor、kind、message_id、payload。major/minor 为 0..65535 无符号整数，当前根值必须为 2/0；消息 ID 为已有 ICD 的 1–96 ASCII 标识。
- 这是特意缩窄的控制消息 JSON profile，而不是任意 RFC 8259 文档的通用解析器：字节只允许 ASCII 可打印字符和空格/Tab/CR/LF；不接受 BOM、非 ASCII、反斜线/字符串转义、null、布尔、负号、指数、小数、带前导零整数。所有字符串≤96 ASCII 字节，不含控制字符；只在符合各字段 ID/enum/digest 语法时接受。后续任务正文、自由文本、媒体另走受控结构/引用，绝不把真实凭据放入此控制消息。
- 上限 16,384 bytes，空输入拒绝；对象、数组各≤32项，根深度为0，最大深度5；数字为0..9007199254740991，安全计数器通常≥1。违反字节/语法上限拒绝；重复键（任意层）、多根、尾随垃圾、未知字段、字段类型错误及未知枚举都拒绝。不为将来版本默默忽略未知安全字段。
- Go 使用标准库 token decoder（UseNumber、重复键检测、边界约束）；Kotlin 无新增依赖的受限解析器，明确不是任意 JSON parser。两端仅产出通过形状校验的 kind/messageId/canonical/contentHash；未导出任意工具调用，也不把它当身份或权限。解析器仍需差分/fuzz、安全审计和实际传输层先限流/限长，不能以此宣称无漏洞。
- 规范化：递归按 ASCII 字典序排序 object keys、数组原顺序不变、无空白、十进制最短整数、固定已验证 ASCII 字符串；SHA-256 lowercase hex 对规范化字节计算。字段换序/合法空白不改变内容 hash；能力数组换序虽集合语义相同但 hash 不同，重试须保持原数组顺序和内容。摘要不是认证、签名或加密。完整 scope_digest 是可信授权范围的独立引用，B03 定义其可信结构与规范化生成；此批只验证64 lowercase hex形状，不计算或信任对方自报范围。
- 先经过认证主体、会话、方向和授权校验才可分派消息；在未授权情况下返回不泄露对象存在性的统一错误。严禁从该 wire 提供或构造可信 LocalState、Proof、状态转移事实等。

## 2. 消息类型（所有 payload 字段均必需，除按类型明确列出的条件字段）
| kind | payload | 语义/关联 |
|---|---|---|
| HELLO | boot_id, min_minor, max_minor, offered[], required[] | 版本范围与能力；双端各自 offer，支持2.0须覆盖0，必需 fence_v1、stop_v1、unknown_v1。未知可选不启用，未知必需拒绝；能力字符串[a-z][a-z0-9_]{0,63}且不重复 |
| HELLO_ACK | hello_id, hello_digest, selected[], boot_id | 引用 HELLO 的 message_id/hash，当前 selected 精确为三个基础能力；运行时仍须绑定实际 HELLO、双方认证、连接/boot 与真实能力，不能仅凭自报决定授权 |
| LEASE_REQUEST | scope, mode | CLAIM 或 RENEW；CLAIM 的 lease_epoch=0，RENEW 必须正数 |
| LEASE_GRANT | scope, request_id, request_digest, ttl_ms | scope 含实际正租约代次，TTL 1..30000；匹配原请求 hash 和发送时单调时钟，旧回复绝不延长租约；云端唯一事务权威 |
| COMMAND | scope, command | STOP/PAUSE/REVISE/RESUME；STOP 额外 change_to（大于 scope.stop_epoch）；REVISE 额外 change_to（大于 scope.task_revision）及 revision_ref；其余不得夹带额外字段。权威事务负责确定精确下一代、引用内容与权限；命令不包含动作许可 |
| COMMAND_ACK | scope, command, command_id, command_digest, device_seq, stage | scope 对应原命令作用域，引用原 command message_id/hash；device_seq 为正数，STOP 阶段 RECEIVED_DURABLE/FENCED/CONFIRMED，其他命令仅 RECEIVED_DURABLE/APPLIED |
| ACTION_RECEIPT | fence, action_id, device_seq, state, record_ref | 对应持久动作记录。NOT_DISPATCHED / VERIFIED_EFFECT / VERIFIED_NO_EFFECT 必须额外 evidence_ref；其余状态不允许 evidence_ref。引用本身不证明事实，证据服务/账本须独立验证 |
| ERROR | related_id, code | 只含关联ID和闭集错误码；不回显原始内容、个人信息、秘密或内部异常。不能把错误当业务结果或触发自动重做 |

scope：tenant_id, device_id, task_id, boot_id, service_epoch, lease_epoch, task_revision, auth_epoch, stop_epoch；身份均按 B02.1 ASCII ID，tenant 不允许旧 default/global，除明确 lease_epoch=0 例外所有代次为正。COMMAND/COMMAND_ACK 允许 lease_epoch=0，用于未领取租约的排队任务等控制，绝不能阻止本地 STOP；不能凭零代次执行。ACTION_RECEIPT 使用完整 B02.1 Fence（再加 policy_epoch/inference_epoch/privacy_epoch/observation_id/scope_digest），lease_epoch 必须正。所有请求/回执的方向、角色、作用域、命令摘要、状态与真实账本一致性由可信运行时核验；本批只有 schema/order 检查。STOP 在云端已接收、设备未确认时不可显示已停止；旧租约不允许拒绝本地用户的安全冻结。已认证但作用域/代次冲突的停止请求须保守冻结并对账，不能把它当提升权限的请求。

## 3. 错误闭集
| 分类 | code | 处理边界 |
|---|---|---|
| 输入与协商 | E_WIRE_SIZE, E_WIRE_SYNTAX, E_WIRE_SCHEMA, E_VERSION, E_CAPABILITY | 拒绝当前消息；不自动降低协议版本；格式错误不回显内容 |
| 认证与安全 | E_AUTH, E_SCOPE, E_STALE_FENCE, E_STOPPED, E_PRIVACY_BLOCKED, E_PERMISSION_LOST | 不派发；新授权/新代次需要可信事实 |
| 控制/租约 | E_CONTROL_OFFLINE, E_LEASE, E_NOT_RUNNING, E_DEVICE_CONTROL, E_ACTION_PENDING, E_ACTION_UNKNOWN | 安全等待或对账；不得重复动作；UNKNOWN 不等于未执行 |
| 存储/一致性 | E_REPLAY_CONFLICT, E_STORAGE_UNAVAILABLE | 同键异内容拒绝；无法持久化则不新增动作 |
| 资源/平台 | E_RATE_LIMITED, E_WAIT_MODEL, E_BLOCKED_PLATFORM, E_WAIT_UNLOCK, E_WAIT_CAPTURE_CONSENT | 尊重合法限制与用户授权，不绕过；重试仅可对允许的控制/推理请求且保持幂等 |

内部 MATCH_ONLY、INVALID_INPUT 不是 wire 成功或错误码；INVALID_INPUT 按可信边界转 E_WIRE_SCHEMA 或相应内部拒绝。解析错误顺序：先长度，再受限 JSON 语法，再 schema/版本/能力；具体字段验证遇错即拒绝，不承诺多个错误时提供完整诊断。错误消息本身也通过严格 schema；无法取得有效 related_id 或版本不兼容时由未来传输层返回通用拒绝，不伪造关联ID。

## 4. 状态与回执约束
- canAdvanceAck / CanAdvanceAck 是顺序候选：STOP NONE→RECEIVED_DURABLE→FENCED→CONFIRMED；PAUSE/REVISE/RESUME NONE→RECEIVED_DURABLE→APPLIED。不允许跳级、终态重开、重复阶段作为新转移。实际同键同内容重传走耐久幂等账本而不是再次转移；同键异内容 E_REPLAY_CONFLICT。收到 ACK 不自动证明其已持久化或已围栏；设备 seq、原命令 hash、认证来源和账本须独立验证。STOP_CONFIRMED 可含已分类 UNKNOWN（未对账仍阻塞新动作）。
- canAdvancePhase / CanAdvancePhase 仅接受内部可信事务事实（Cause/PhaseCause），并非 wire 字段。终态 SUCCEEDED/FAILED/CANCELLED/BLOCKED_PLATFORM 不可重开；明确新任务须独立授权与新ID。
- QUEUED→RUNNING 需 ADMITTED；QUEUED/RUNNING→六个普通 WAIT 需 HOLD；普通等待之间不直接切换，防止 WAIT_USER 被其他等待覆盖后绕过同意。新阻塞原因可独立记录。普通等待回 RUNNING 必须重新检查全部准入条件；WAIT_USER/WAIT_PERMISSION 必须 USER_READMITTED（实际用户授权，不是网络命令）。WAIT_UNLOCK/WAIT_CAPTURE_CONSENT 需真实系统状态与用户许可，不允许自动解锁或伪造捕获同意。
- 任一非终态且 STOP=OPEN 可在未决事实下转 WAIT_RECONCILE，原因 RECONCILE_REQUIRED；存在 unresolved 时不能成功/失败、平台终结或重新运行。WAIT_RECONCILE 只有全部独立对账完成并重新准入（RECONCILED_READMITTED，包括此前尚未满足的人类同意/权限/锁屏条件）才可回 RUNNING；无未决时允许可信失败/平台终结。
- RUNNING→SUCCEEDED 需独立验收 COMPLETION_VERIFIED 且无未决；FAILED/BLOCKED_PLATFORM 需可信 TERMINAL_FAILURE/PLATFORM_BLOCKED 且无未决；STOP 非 OPEN 不允许其他普通转移，只有可信 STOP_CONFIRMED 才可标 CANCELLED（仍保留已分类 UNKNOWN 的设备级阻塞）。动作状态图与 B02.1 不变。所有布尔与原因来自本地/云端可信账本事务，不得从模型或 wire 直接反序列化。
- 只验证合法状态图，不实现数据库 CAS、持久停止、真实时间/租约、认证/权限、序列与幂等账本、握手绑定、业务证据；均由后续批次实现。未接入任何旧执行路径。

## 5. 需求、代码与测试追踪
| ID | 证据及测试 | 后续验收 |
|---|---|---|
| ICD-07 | 严格 profile、规范化/hash、尺寸/深度/重复/非法输入；wire/bytes/size fixtures | A10、I01–I06；B07/B08/B10 |
| ICD-08 | HELLO/ACK、lease/command/receipt、错误闭集，握手能力与边界负例 | A06/A07/A10、B03/B04、D04–D07；B05/B07/B08/B11 |
| ICD-09 | STOP/其他 ACK 阶段图、任务 Phase 状态图、终态及未知限制 | B01–B10、D01–D10；B05/B06/B08/B13 |
两端新增共享 fixtures/control-wire-v2.tsv：135个场景（wire92、bytes4、size2、phase25、ack12）；接受样例使用独立 Python sort_keys/compact JSON SHA-256 生成期望值，重复解析规范化文本验证一致性；非接受样例使用预期拒绝码。Go 1.23.2 GO111MODULE=off 隔离子包 go test -v . 实际135新增+56旧用例通过。Kotlin 1.9.0/JRE21 使用本地纯逻辑编译并直接调用测试体（移除 JUnit import/annotation wrapper，不修改用例逻辑），135新增、56旧用例均通过。合计191个共享场景各运行于两端；382次执行，不是382种独立场景。完整 Gradle/JUnit、Android、Go 服务模块联调、性能/模糊测试/真机/120项正式QA均 NOT_RUN。
复现（仓库根，用户在合适工具链下执行）：./gradlew :core:test -x :core:repoTest --tests 'com.wangzan101.mika.core.controlcontract.*'；Go: cd companions/relay && go test ./internal/controlcontract -v。Gradle 及完整 Go module 命令本轮未运行。
新增源码、测试及 fixture 的 Git blob 与本地测试文件逐项核对一致；原始业务路径无变更。不新增依赖，不变更生产网络、APK、发布 workflow 或实际服务配置。

## 6. 剩余 B02.3
B02.2 完成核心 wire 候选而非完整网络 API。B02.3 需补最小 StepProposal/观察、修订引用与事件连续 ACK 协议（避免把模型建议、权限、证据混淆）、scope 的可信结构/规范化约束、方向/认证/错误映射和兼容迁移表；精确的持久幂等和重启事务实现在B06/B07/B08。任务文本及证据内容不塞进此受限控制 envelope，另行定义受限引用/数据通道。若 B03 需要额外类型，可先定义 schema 与信任边界，不能提前开放执行。B02 未整体冻结；所有 B01 发布阻塞仍在。部署由用户另安排。
