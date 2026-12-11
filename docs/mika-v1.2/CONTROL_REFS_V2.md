# B02.3 — 控制协议 v2.0 引用、连续事件 ACK 与兼容迁移
日期：2026-12-11；父提交 853814d63dddf1f9ed3a222167131d366d8e5917。补充 CONTROL_ICD_V2.md、CONTROL_WIRE_V2.md。
状态 MINIMAL_CONTRACT_CANDIDATE：B02 最小端云契约候选完成。不是生产 ICD 全面冻结或发布许可。本批扩展隔离 Kotlin/Go 模块，未改 /api/v1、未注册 /api/v2、未接入真实派发、未迁移数据库、未部署。B01 的完整审计/SBOM/签名/构建阻塞仍保留。部署由用户另安排。

## 1. 版本、能力与迁移
保持 B02.2 受限 ASCII JSON、16 KiB、精确字段、严格数值与规范化 SHA-256 规则。B02.3 新增已知能力 refs_v1，不增加依赖；这是尚未发布的 v2.0 草案扩展，不声称生产兼容。
- HELLO 可 offered refs_v1；required 可含 refs_v1，但必需项必须也 offered。既有 fence_v1/stop_v1/unknown_v1 基础能力和未知必需能力拒绝规则保留。旧 B02.1 Compatible 仍是基础候选检查，不单独用于新版 wire 会话准入。
- HELLO_ACK selected 只允许基础三项或基础+refs_v1；语法通过不表示协商成功。negotiateProfile/NegotiateProfile 由双方已通过严格 HELLO 校验的 offer/required 计算共同能力；BASE_ONLY、REFS_SELECTED、INCOMPATIBLE。必须检查两端 required 均被实际选中，ACK 的 selected 精确等于计算值，且 HELLO ID/hash、boot、连接与身份绑定。selectRefs 仅求是否共同提供，不是协商结果。
- allowsDirection/AllowsDirection：HELLO/HELLO_ACK/ERROR 双向；LEASE_REQUEST/COMMAND_ACK/ACTION_RECEIPT 设备→云；LEASE_GRANT/COMMAND 云→设备；新 OBSERVATION_REF 设备→云、新 STEP_PROPOSAL/REVISION_REF/EVENT_ACK 云→设备，均须已协商 refs_v1。方向仅基于可信已鉴权角色，不从消息自报派生；不是权限检查。未协商连接只能进入未来明确授权的握手/升级/诊断入口，不执行。现有独立方向函数允许基础消息的正确方向，不代表 BASE_ONLY 可派发。
| 客户端 / 云端 | 候选兼容结果 | 迁移策略 |
|---|---|---|
| 旧 /api/v1 与旧服务器 | 现存历史行为，未经新版安全验收 | B03/B05/B07/B08 关闭未经审核的旧执行入口；不得当作新版安全实现 |
| 旧 /api/v1 与未来 /api/v2 | 不自动互译 | 仅保留单独审计过的只读/升级能力，或明确拒绝；不为失败自动回退到旧执行 |
| B02.2 基础候选与 B02.3 | 基础握手语法可以兼容；要求 refs_v1 的会话不兼容 | BASE_ONLY 不开放新版自主执行；提示升级 |
| 双方 B02.3、共同选择 refs_v1 | 最小协议形状可协商 | 还需真实认证、会话绑定、安全内核、权限、账本与端云联调验收；当前不能执行 |
| 未知必需能力、主版本不兼容、ACK 不匹配 | 拒绝 | E_CAPABILITY/E_VERSION；不得降级放行 |
版本/能力检查不是密码学握手，真实会话重放、证书、设备身份及安全代次由 B07/B08 实现。

## 2. 四个新增 wire 消息
沿用 B02.2 envelope（protocol_major/minor、kind、message_id、payload）及完整 Fence 和 scope 字段定义。所有字段均必需，不接受额外字段。
| kind | payload 精确字段 | 约束 |
|---|---|---|
| OBSERVATION_REF | fence, geometry_revision, record_ref, observation_digest | 完整 fence 含 observation_id，正租约；geometry_revision 正整数；引用已净化的观察记录，禁止原始截图/秘密/自由文本入控制包 |
| STEP_PROPOSAL | fence, geometry_revision, step_id, proposal_id, observation_digest, revision_digest, verb, target_ref | 完整 fence；仅候选 OBSERVE/OPEN_APP/SEMANTIC_CLICK/SCROLL/BACK；target_ref 为受限不透明标识，不是坐标、脚本、权限或自由文本 |
| REVISION_REF | scope, revision_ref, revision_digest, acceptance_digest | scope 允许零租约以覆盖排队任务；任务修订及固定验收的不可变记录引用。REVISE command 的 revision_ref 必须和已核验记录精确关联，先持久修订再准入 |
| EVENT_ACK | tenant_id, device_id, boot_id, service_epoch, through_seq, prefix_digest | ACK 指定设备执行世代流和云端服务代次；through_seq=0 时 prefix_digest 为64个0，正序号不能使用零前缀；不得跨流使用 |
摘要为 64 lowercase hex；ID 使用 B02.1 语法。revision_digest/acceptance_digest/observation_digest 对真实可信、已净化且规范化的独立记录计算，不对真实凭据、验证码等做可猜测摘要。具体记录 schema、内容归档、证据验真、观察几何、字段最小化在 B04/B08/B12/B13/B15 中实现。消息形状只证明字段合法。

## 3. 可信授权范围与引用一致性
ScopeManifest 是已授权的内部最小候选结构，不接受模型或 wire 自报内容作为授权。字段：tenantId/deviceId/taskId、taskRevision/authEpoch/policyEpoch、acceptanceDigest、packages（1..32 个唯一合法包名，单项≤96 ASCII）、allowedVerbs（非空且唯一，限上述5种动词）。tenant 禁止 default/global；计数器合法且正。包名和动词集合按 ASCII 排序，拒绝重复/空集合；生成 SHA-256 的输入为固定10行、无尾随换行的 ASCII：
1. mika-scope-v1
2. tenantId
3. deviceId
4. taskId
5. taskRevision（最短十进制）
6. authEpoch
7. policyEpoch
8. acceptanceDigest
9. 排序后逗号连接 packages
10. 排序后逗号连接 allowedVerbs
域分离、固定顺序、受限字符避免拼接歧义。scopeDigest/ScopeDigest 是最小绑定值，不能证明用户授权、目标安全、禁令已完整执行、版本/签名/实际页面可信或允许第三方写。B03 必须将更严格的政策、限制、拒绝列表、用户禁令及真实能力纳入可信记录和有效执行权限；如需要改变范围规范化字段，明确版本演进，不能让旧摘要继续授权。

matchesProposal/MatchesProposal 严格解码三条消息，要求 proposal 与 observation 的完整 fence、geometry_revision、observation_digest 一致；proposal revision_digest 与 revision 一致；revision scope 除 lease_epoch 外与 proposal fence 的 scope 一致（revision lease 可为0或与 proposal 相同）；任务/租户/设备/revision/auth/policy 与可信 manifest 一致，scope_digest 与可信 manifest 计算值相同，验收摘要相同，verb 和可信定位器解析的 targetPackage 属于 manifest。失败拒绝关联。
调用者必须从已验证的会话、可信持久记录与可信定位器读取当前 observation/revision/manifest/targetPackage，验证 record_ref/target_ref 实际对应对象及摘要，不能把模型内容当作这些可信参数。完整 fence 一致也可能整体过期，仍须实时对照本地状态、当前任务和实际目标。匹配不是动作许可；模型不可能通过附加 permit/坐标/其他动词获取权限。真实 ActionPermit、一次性消费、用户控制、页面风险及几何确认、最终派发锁与独立证据分别由 B03/B05/B06/B12/B13 实现。严格匹配在 inference epoch 变化时要求重新绑定可信观察，不能复制旧帧放行。

## 4. 连续事件 ACK、重传与崩溃
每个事件流用已认证的 tenant/device/boot 绑定；service_epoch 绑定当前云端权威确认。现有 COMMAND_ACK 和 ACTION_RECEIPT 的 device_seq 共用该流的连续、从1开始的序号。观察引用不是持久事件序号。切换 boot 前旧流独立对账，未知副作用不清零。服务恢复必须证明持久水位，否则安全停止及重新授权，不将新 boot/服务代次当作丢弃旧 UNKNOWN 的依据。
- Cursor = seq + prefix；初始 (0, 64个0)。eventHash 为实际受控规范化消息的内容 hash。nextPrefix 仅在 seq=cursor.seq+1 时计算 SHA-256，输入四行：mika-event-v1、前一 prefix、当前 seq 最短十进制、eventHash，无尾随换行。两端同算法。前缀哈希不是签名，也不构成独立业务证据。
- classifyEvent：NEXT 允许候选下一条；DUPLICATE 仅在已持久查到同 seq 同 hash 时；CONFLICT 同 seq 异 hash 或未来序号已经存在却与当前游标冲突；GAP 拒绝跳号；LOOKUP_REQUIRED 历史记录未查到，不能假装重复成功；INVALID 输入不合法。
- acceptsAck：ACK 必须在已确认游标与已实际发出序号间，prefix 必须等于发送方可信持久前缀，重复 ACK 必须与原前缀一致。禁止回退、超发确认、错链确认。成功只表示形状/有界范围/本地前缀一致，不删除本地记录、不产生真实持久确认。
- B06/B08 将事件内容、事件 hash、唯一键(tenant/device/boot/seq)、持久 cursor 更新置于同一事务；ACK 仅在持久提交后发出。接受方必须检查当前授权/流/代次并支持独立旧流事实对账；同 key 异内容拒绝。发送端收到合法且经认证绑定的 ACK 后持久推进并根据保留策略清理已确认记录，保留未决/安全水位及必要去重信息。重启/满盘/恢复中游标未知时拒绝新动作，不跳号补齐；不得把未知外部操作当成可重试。真实连续 ACK/崩溃一致性仍待集成。
- 未来传输层映射：语法/字段 E_WIRE_SYNTAX/E_WIRE_SCHEMA→400；过大 E_WIRE_SIZE→413；版本/能力不兼容→明确升级拒绝（候选426）；认证/授权失败 E_AUTH/E_SCOPE→401/403 或一致的对象隐藏拒绝；重放冲突/旧 fence/非法顺序→409；缺失连续序号用安全对账响应指明已确认 cursor（不跳跃）；存储不可用→503；合法限流→429；禁止把 HTTP 成功当动作成功。真实 HTTP handler 与不泄露对象存在性的映射待 B07/B08/B10，本批没有注册接口或增加错误码。

## 5. 需求追踪及证据
| ID | 候选实现与样例 | 正式验证依赖 |
|---|---|---|
| ICD-10 | 四个 wire schema、引用精确匹配，拒绝旧观察/修订/授权/geometry、额外 permit/坐标/危险动词 | QA-A10/B03/B04/C01–C10/E01/E02；B03–B15 真实绑定 |
| ICD-11 | ScopeManifest、域分离摘要、包/动词集合、可信引用/目标匹配 | QA-G01–G03/G09/I01–I06/H01–H04；B03/B07/B12/B13 |
| ICD-12 | 连续 cursor、重传分类、前缀 hash、ACK 上界 | QA-D01–D10/B04/B07；B06/B08 持久事务和故障测试 |
| ICD-13 | 双方能力选择、方向、兼容拒绝及迁移 | QA-A06/A07/A10；B07/B08/B11/B27 |
本轮实际：共享 control-refs-v2.tsv 新增144条（wire33、match14、direction48、profile8、select4、scope13、event12、prefix4、ack_cursor8）；前序56+135=191条回归。Go 1.23.2 隔离子包 GO111MODULE=off go test -v . 通过全部335条。Kotlin 1.9.0/JRE21 独立编译精确源码、测试副本去除 JUnit import/@Test 后直接执行三个共享 fixture 测试体；56/135/144 全过。独立 Python hashlib/排序生成摘要期望值，真实 Kotlin/Go 同样例。335个独立场景，两端670次执行，未计为正式120项 QA。
标准复现（仓库根，需用户完整工具链）：./gradlew :core:test -x :core:repoTest --tests 'com.wangzan101.mika.core.controlcontract.*'；cd companions/relay && go test ./internal/controlcontract -v。完整 Gradle/JUnit、Go relay 模块/服务、fuzz/性能/真机、真实故障、生产联调均 NOT_RUN。无 VPS 配置、APK、签名、发布 workflow 改动。
七个源码/测试/fixture blob 以本地已测文件为唯一输入；提交前逐项核对 SHA，父分支保护。必要时 git revert 本批提交。
## 6. 下一批 B03.1
B02 核心契约候选完成，可进入隔离安全策略实现，不等于完整生产 ICD 已冻结。B03.1 先核对核心工具执行、复合/插件/旧权限入口，将永久财产保护/自动解锁禁令/第三方写关闭/不可信来源分离编成确定性最小策略和负例；未知或未审能力拒绝。不要先把新协议接入旧派发路径。B03/B05/B07/B08 继续补正式接口与强制执行，B01 签名、许可证及全量入口审计仍为发布阻塞。
