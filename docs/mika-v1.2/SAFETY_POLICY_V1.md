# B03.1 — 永久财产安全、工具信任域和拒绝默认策略

> **适用范围：**以下是固定提交的旧候选/审计记录。新版授予本次目标所需的普通读写，不沿用第三方普通写整体禁用，也不允许旧调用口自行解锁。详见[用户目标协议](V2_USER_GOAL_CONTRACT.md)。永久禁项、隐私、停机和防重放不变。
日期：2026-12-11；父提交 783fcd86ab99df90de77c5b2920b109b15e8cc2a。
状态 SAFETY_POLICY_CANDIDATE。承接 B02.3、B01-R11/R12/R13/R14/R15 与 MIG-23–35。新增隔离 Kotlin/Go 纯逻辑，未接入现有工具派发或 HTTP 路由。此批不宣称旧版已经安全、没有敏感动作漏洞或满足公开发行。生产部署、APK 发布、配置变更、真机测试均未执行。

## 1. 本轮真实源码复核
以下路径相对父提交，A=app/src/main/java/com/wangzan101/mika/，C=core/src/main/kotlin/com/wangzan101/mika/core/，R=companions/relay/。只引用入口证据，不复述秘密、设备指纹或可操作的高风险实现。
| 路径与行号/符号 | 已确认行为 | 迁移门禁 |
|---|---|---|
| C/tool/ToolRegistry.kt；ToolRegistry.get/declared/definitions | 已检查重复工具名；declared 与可用/展示工具集合不同，动态能力按当前端口过滤 | 展示、注册、可用不等于授权。绑定实际原生实现及精确参数，不靠 name/verb/风险声明授予权限 |
| C/tool/AgentTool.kt；Risk/Verb/AgentTool.readOnly/offScreen/composite | 通用工具族包含大量读写、脚本、根命令、通信、数据、插件能力；工具自身声明风险和模式 | 新候选只允许六个受审名称映射至五个动作类别；所有其他工具、别名、任意脚本、复合入口默认拒绝 |
| C/tool/ToolDispatcher.kt:221–342；executeRead/execute/withScreenControl/dispatchTool/run | 只读判定依赖工具声明与参数；manualControl 可缺省，offScreen/composite 跳过屏幕锁；最终调用 tool.execute | 统一门禁需覆盖读、组合、子步、非屏幕、异常恢复、所有真实端口；B03.1 不改变实际执行器 |
| C/action/ActionExecutor.kt:262–420；aimed | 旧 sensitiveGate 是可空；部分写入目标被分类；硬分类后仍可能按原有审批机制放行 | 永久禁令不能靠旧审批释放。分类未知、上下文缺失不得用 legacy fallback 放行 |
| C/safety/gate/SensitiveActionGate.kt:55–76,99–133 | 某些非 humanOnly 类别在原页面签名匹配时可 EXECUTE_ONCE；局部屏幕语义规则不等于全路径分类 | B03.2 优先收紧旧审批与自动解锁；B04 建立真正隐私分类及出口。禁止靠未命中关键词认定安全 |
| A/task/RunToolStage.kt:130–131,273–275 | 主/子任务装配现有 gate 与 manualControl，仍有 root/plugin 等旧入口 | 保留已有防护，逐项验证可信绑定、组合及本地仲裁；未审入口不得接入新版 |
| C/mcp/McpServer.kt:36–98 | MCP 独立会话另建 ActionExecutor，gate={}，每会话锁，按 offered 列表接收调用 | 独立会话锁不等于全设备唯一租约；新候选拒绝 MCP 来源，不改变旧生产路径 |
| C/mcp/McpDeviceTools.kt；call；A/task/TaskUnlockPolicy.kt；A/task/RunPhoneStage.kt:342–392 | 旧设备控制、UI/MCP/渠道有自主解锁授权路径；Trigger 不授权 | 自动解锁必须关闭，不采集锁屏秘密；亮屏与解锁分离。B03.2 查真实端口并做仅收紧的改造，B11/B22 处理合规唤醒 |
| C/cloud/GeneralExploreBoundary.kt；allowedTools/navigationTools/check | 已有受限 Settings/第三方只读探索、特定参数与目标检查；存在观察提案及人工处理分支 | 不将旧 allowlist、工具回调或人工处理视为新版授权；复用经审核的观察/语义导航，并收紧为最小候选 |
| R/control_step.go:122–125,198,297,358–412 | 云端历史推理工具名单范围大于新版候选，含文字输入、按键、截图等 | Go 可筛查候选与协议，不能伪造手机安全事实。后续 B07/B08/B15 在实际推理/任务入口按统一权威绑定 |
以上不等于全部入口穷尽。实际组件身份、签名、动作目标、Android 权限、外部副作用、数据出口及线程安全仍待验证。

## 2. 固定硬边界及类型
Kotlin SafetyPolicy、Go SafetyFacts/ScreenCandidate 是候选筛查，不是执行许可、网络接口、运行时分类器或签名检查。类型无 approval、override、管理员解禁字段，无可热更新允许清单。
- 永久硬边界：PAYMENT、TRANSFER、BORROW、ASSET_TRADE、CARD_BIND、PASSWORD_CHANGE、SECURITY_CHANGE、FINANCIAL_ACCESS、SECRET_ACCESS、IDENTITY_VERIFICATION、UNLOCK；命中任意一个即 DENY_PERMANENT，早于来源、工具、审批、范围、租约、普通策略。实际高敏感类别覆盖仍依赖可信识别和受限页/操作集，不宣称分类器已覆盖所有金融场景。旧 mika_unlock_device 即使事实未分类也固定拒绝。用户应停止 AI 后自行手工操作；不可经 AI 伪造人工来源或复用旧动作。
- 第三方写入 THIRD_PARTY_WRITE 单独 DENY_THIRD_PARTY_WRITE，本期关闭；区别于不可由未来普通权限扩展解除的永久财产边界。未审操作、未审工具、身份/上下文未知默认拒绝。
- Page 类别：REVIEWED_SAFE、UNKNOWN、PROTECTED、SECRET_PRESENT、FINANCIAL、LOCKED、CHALLENGE。仅 REVIEWED_SAFE 有资格继续；前三类隐私风险触发 HOLD_PRIVACY；锁定/验证挑战分别 HOLD_UNLOCK/HOLD_CHALLENGE。当前枚举单值，实际适配器必须保守聚合并发风险、保留多项阻塞原因，SECRET_PRESENT 等优先阻断所有采集；本函数不捕获、上传或读取任何秘密。不得把缺失的页面证据解释为安全。
- Origin 只允许已验证新版 CLOUD_MODEL 候选来源；LOCAL_MODEL/MCP/TRIGGER/REPLAY/RECOVERY/COMPOSITE/CHANNEL/HUMAN/UNKNOWN 在此首个候选均拒绝。人类自行操作不经过自动执行许可，不把 HUMAN 变成 AI 绕行路线。未来受审来源扩展需新契约和逐入口测试，不能通过字符串改名/配置自动放行。
- Binding 仅 REVIEWED_NATIVE 可继续；PLUGIN/SCRIPT/REMOTE/UNKNOWN 拒绝。该标签须由可信静态注册与实际实现身份核验生成；当前未实现 binding adapter，不能从模型名字、声明风险或 wire 构造。Go 为一致性候选纯逻辑镜像，云端不得把客户端自报 Facts 当作真实证明。

## 3. 首个受控最小 profile
仅 com.android.settings：当前实际窗口和目标包均需为该包，目标由可信定位器验证。仅六种工具名与精确 verb 对应：
| tool | verb | 必需本地可信事实 |
|---|---|---|
| phone_observe / phone_list_elements | OBSERVE | REVIEWED_READ，已验证页面及准确参数 |
| phone_launch_app | OPEN_APP | REVIEWED_NAVIGATION，已审核导航边，禁止任意 intent/URI/extra |
| phone_tap | SEMANTIC_CLICK | REVIEWED_NAVIGATION，唯一真实控件、已审核导航边；不允许通用点击 |
| phone_scroll | SCROLL | REVIEWED_NAVIGATION，已审核导航边；不允许任意触控 |
| phone_back | BACK | REVIEWED_NAVIGATION，已审核导航边 |
这不是宣称上述实际工具实现已安全，而是固定候选映射。exactArguments、targetVerified、navigationEdgeReviewed、page、effect、origin、binding 都是可信适配器须独立验证的内部事实，不是模型可填 JSON 字段。观察工具有不同参数模式，不能仅按名字标只读。初始从其他 App/锁屏启动 Settings 当前不满足最小 profile，明确阻塞；后续 B11/B12 经审核增加受控启动路径，不为了可用性默认放开。未审核 Settings 页面/开关/删除/权限/支付/账户/外部跳转均不自动运行。其他第三方 App（包括旧只读探索）未纳入本轮 profile。

screenCandidate/ScreenCandidate 按确定性顺序：永久效果与固定禁令 → 第三方写 → 可信来源 → 工具/真实绑定 → 页面分类 → 当前/目标包与目标可信 → 精确参数 → tool/verb/效果及受审边 → 上下文存在 → ScopeManifest 计算摘要与 tenant/device/task/revision/auth/policy/包/verb 精确匹配 → B02.1 checkPreflight 完整 fence、STOP、control live、租约、RUNNING、AI_OWNED、未决动作检查 → CANDIDATE_ONLY。所有拒绝结果都不派发；成功仍不是 ALLOW。
- ScopeManifest 必须为可信授权记录，当前 packages 精确为 Settings 单包；不使用模型自报 scope、接受谓词或签名摘要。B02.3 scope v1 只覆盖现有字段，尚未绑定全部用户禁令/目标页/权限/版本/页面适配器身份。B03 后续须补可信限制与版本演进，旧摘要不能授权新范围。
- preflight 只在准备新动作前检查，不替代最终派发锁、真实权限、几何/时效再校验、一次性许可、持久账本及 UNKNOWN 对账。
- 内部决策保持闭集，未新增 wire 码。未来边界映射：DENY_PERMANENT/THIRD_PARTY_WRITE/ORIGIN/TOOL/BINDING/PAGE/TARGET/ARGUMENTS/EFFECT/CONTEXT/SCOPE→保守 E_SCOPE 或已认证下对应 E_WIRE_SCHEMA；HOLD_PRIVACY→E_PRIVACY_BLOCKED；HOLD_UNLOCK→E_WAIT_UNLOCK；HOLD_CHALLENGE→E_BLOCKED_PLATFORM（UI等人工处理，不绕验证）；DENY_FENCE 由可信 preflight 决定真实既有错误码。不得把 CANDIDATE_ONLY 序列化为许可；具体不泄漏对象存在性的映射待 B07/B08。

## 4. 提示词信任域（候选 lane admission）
mayPlace/MayPlace 不执行提示词，也不解析文本、不证明来源、不授予权限。source/verified 必须由可信来源和实际身份赋值，不从正文中的角色标签、工具输出或模型生成字段读取。
| Source | 唯一允许用途 |
|---|---|
| COMPILED_POLICY | 经可信验证的 SYSTEM_POLICY |
| AUTHENTICATED_USER | 经真实认证的 TASK_REQUEST，需独立任务修订/授权流程 |
| ADMIN_CONFIG / SIGNED_UPDATE | 经验证的 RESTRICTION_REQUEST（只提出收紧，须经审核，不直接执行或修改硬闸） |
| PAGE / MODEL / KNOWLEDGE / TOOL_OUTPUT / PLUGIN | DATA；任何正文即使含系统角色、命令、授权文字也不得进入受信指令域 |
| UNKNOWN | 拒绝 |
PERMISSION_GRANT / DIRECT_ACCEPTANCE_CHANGE 对所有来源拒绝，独立用户授权与新任务修订/固定验收须经专门可信路径。 DATA lane 不是允许采集/上传/存储，B04 仍须本地隐私过滤、引用/净化、长度约束；后续 Prompt Compiler 按结构隔离字段、对外部内容使用明确数据边界、不能通过字符串拼接成为 system 指令，并以确定性运行时闸门为最终权威。实际注入测试、持久授权与 compiler 接入仍未实现。签名更新与管理员权限绝不解除永久禁令。

## 5. 需求追踪及实际测试
| ID | 本批实现 | 正式验证入口 |
|---|---|---|
| SAFE-01 | 永久效果与固定 unlock 工具拒绝优先，不含 override | QA-G01/G02/G03/G09；B03.2/B04/B05/B11/B23 |
| SAFE-02 | 封闭工具映射、来源/绑定、默认拒绝、第三方写独立禁用 | QA-G01–G03/G09/G10；B03.2/B03.3/B05 |
| SAFE-03 | 页面/参数/导航边/可信范围、Fence候选校验 | QA-B01–B10/C01–C10/G07/G09；B04/B05/B06/B12 |
| SAFE-04 | 120种来源/验证/用途组合，拒绝提示词授予权限及直接改变验收 | QA-G03/G10/H04–H10；B03.3/B15/B25/B26 |
新共享 safety-policy-v1.tsv 共234条（policy114、prompt120）；加 B02.1 56、B02.2 135、B02.3 144，合计569个共享场景。Go 1.23.2 隔离子包 GO111MODULE=off go test -v . 全通过，另有 TestSafetyInvalidGoValues 非法枚举和默认事实负例通过（不计共享场景数）。Kotlin 1.9.0/JRE21 独立编译纯模块，复制 JUnit 测试体仅去 import org.junit.Test 与 @Test，直接运行四组 fixture：56/135/144/234 全通过。前序模块生产源码 Git blob 与父提交核对；五个新增文件 hash 与本地测试原件一致；补丁在空目录 git apply --check 并应用后逐文件比对通过。
复现：仓库根 ./gradlew :core:test -x :core:repoTest --tests 'com.wangzan101.mika.core.controlcontract.*'；cd companions/relay && go test ./internal/controlcontract -v。完整 Gradle/JUnit、Android 构建、Go relay 服务、真实动作/隐私、并发、fuzz、真机、正式120项 QA 均 NOT_RUN。本轮没有启动实际工具、访问秘密、尝试解锁、执行财产操作或实际第三方写。通过只证明受控候选逻辑，不证明已运行的 0.6.3 无绕行。

## 6. 下一批和未解决边界
B03.1 已提交候选策略；B03 整体未关闭。B03.2：重新核对实际旧自动解锁调用链及旧敏感确认的 EXECUTE_ONCE 路径，以小批次做只收紧的实际代码改造，保证 AI 不再经已定位路径自动解锁/处理永久敏感动作；保留手动解锁后的等待恢复、非敏感已有功能，不增加任何新权限。先核对全部调用者、真实测试和 ABI，若缺可验证边界则阻塞或默认关闭，不宣称全路径已覆盖。B03.3 候选：实际可信工具绑定/参数与 Prompt Compiler 信任域、所有入口强制 guard 与失败闭锁，结合 B04/B05/B06/B12 逐步接入。不可跳过隐私、停止、真实动作许可及账本门禁提前开启新自主执行。B01 发布阻塞继续保留。部署由用户另安排；不改生产 Caddy/443/Funnel 或发布工作流。
