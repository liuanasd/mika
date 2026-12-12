# Mika 开发进度与会话恢复入口
更新：2026-12-12。权威分支：dev/mika-v1.2-ota-p0。
恢复入口：[PROJECT_INDEX](PROJECT_INDEX.md)。计划：[IMPLEMENTATION_PLAN](IMPLEMENTATION_PLAN.md)。不启用自动接力；交接见 [BUILD_DEPLOY_AI_HANDOFF](BUILD_DEPLOY_AI_HANDOFF.md)。

文档入口：[交付总索引](DOCUMENTATION_CLOSEOUT.md)。原 E 缺件按用户指示由 [重编 E-v2](APPENDIX_E_V2_CLOUD_REDESIGN.md) 补充设计；与原件的历史对照仍未关闭。

## 当前检查点
- **新版用户授权与逐步规划**：以 `47180773` 为开发起点，见[两报告对应的产品契约](V2_USER_GOAL_CONTRACT.md)及[工程与现场交接](V2_HANDOFF.md)。不合并旧试点与叫停分支；保留现网协议拒绝与网关故障的区分。真实进度看集成树、APK 与服务实物，不拿文档提交代替。
- **验收尚未执行**：[新版真机增量](V2_REAL_DEVICE.tsv)单独登记。执行不依赖经验；知识见证、端侧学习授权、云端提炼和复用须分别举证。用户要求先看真机效果，再进行完整代码审核。

## 此前开发检查点（授权与进度仅对应当时）
- **批次 04 源码候选**：[Relay 取消回执](P0_RELAY_CANCEL_RECEIPT.md)只证明云端取消；Android 账本适配器只会拒绝，未接入派发。仍缺可信会话/租约、设备停机回执与独立验真宿主。
- **M1 开发中**。[批次 02](VNEXT_PARALLEL_BATCH_02.md) 已合并至 [952f667](https://github.com/liuanasd/mika/commit/952f66710f2cde4e5e7e1b6271db5a9c2e0c5a4a)。本页以源码变更为进度依据；测试登记数量、历史检查次数和提交数都不是开发完成率。
- **批次 03 源码候选**：[详情](VNEXT_PARALLEL_BATCH_03.md)。异步回执绑定和 Relay 终态重试一致性已有改动。账本尚未接入真实派发；NEXT：接通可信单一执行入口、独立证据与未知结果对账。
- **本次授权**：2026-12-12 08:13（北京时间），用户已允许在本机编译。编译授权不代表已执行或已通过，构建记录须另列实际 SHA、命令与结果。未授权安装、真机操作、生产部署或发布。早期记录中的编译分工仅适用于当时批次。待全部源码写完，再做 Codex 原生全仓审核、整改与复审。
- **仍开放**：统一原生门禁、旧入口迁移、隐私前置、动态修订/撤权和完整动作对账，详见 [重设计 §6](MIKA_END_TO_END_REDESIGN.md)。没有证据不得启用或宣称完成。

## 历史检查点（保留各批次当时的授权、结果与后续安排）
- **VNext 并行批次 02**：[详情](VNEXT_PARALLEL_BATCH_02.md)。已对已领运行增加本机原生端口前后撤权检查、旧状态读取限定已认证租户、暂停未绑定本地轨迹的学习处理。OS 派发竞态、异步已在途回执和可信动作账本待继续。本批提交时未编译。
- **VNext 并行批次 01**：[批次说明](VNEXT_PARALLEL_BATCH_01.md)。客户端会话隔离和过期派送拦截、Android 缺领取/不稳定读屏防护、UI 取消回执、旧学习跨租户计数收紧、Relay 领单按认证租户限定已合入源码候选；未构建/未验收。先核已运行任务的真实端侧 STOP/撤权与单一执行入口，不能回退到旧弱路径。
- M1 第一个源码候选：[v1 领取投影拒绝错配](P0_LEGACY_CLAIM_PROJECTION.md)，按收到的有效状态、任务格式及出现时的外层工作流字段收紧；不启用 v2。新增回归未运行，完整编译仍按最终集中执行。下一项：设备身份代次围栏与入口检查。
- 原始快照：0a6c8d77580945da497fa43308f9a59312000abf（0.6.3/83），保持不变。
- 本轮源码候选 `1b08822ab890d01dfbca7eb07071a902a6c76425`：旧提示词永久禁止资金等敏感动作，明确本期第三方写关闭，并增加一条定向回归；未接通真实执行门禁，测试未跑。此前 B03.3b 候选保持，后续纯文档提交见 Git HEAD。
- B00：CODE_COMMITTED / ANDROID_BUILD_NOT_RUN / DEVICE_NOT_RUN。7文件：ApkIntegrity、ApkUpdater、AutomaticUpdates、UpdateDownloadControls、两个语言资源、ApkReleaseIdentityTest。之前聊天报告独立 Kotlin 核心逻辑15项测试通过，本轮未重跑、未取得原始输出，不计正式 Android/QA 验收。缺少真实编译、升级迁移、在途任务停止、签名/版本和元数据新鲜性等验证；归 B09。
- B01.1：AUDIT_RECORDED。固定快照完整树 6046 entries / 5323 blobs，选择性正文审计；BASELINE_AUDIT.md 与 DEPENDENCY_BASELINE.md 已登记。发现10项风险、22项迁移条目；此为静态审计而非实现、完整 SBOM 或安全验收。B01 整体仍 OPEN。
- B01.2：AUDIT_RECORDED，HIGH_RISK_ENTRY_AUDIT.md 已登记 MIG-23–35、B01-R11–18 和 B02 契约输入。静态准备完成；B01 整体验收仍 OPEN/BLOCKED，未核验入口/SBOM/签名/构建不得启用或发布。
- B02.1：CONTRACT_CODE_COMMITTED（本次提交，未接入运行时）。新增 Kotlin/Go 纯合同类型、共享fixture、ICD文档；两端各56项独立样例PASS（Go子包实测、Kotlin独立编译与直接运行fixture体，未跑完整Gradle/JUnit）。B02整体未冻结。
- B02.2：WIRE_CANDIDATE_CODE_COMMITTED，新增两端严格 wire 校验、8种消息、ACK/Phase 转移、共享135条用例；两端各135新增+56回归实际通过。未接入生产、完整工程未测。
- B02.3：REFS_CONTRACT_CODE_COMMITTED，新增四种引用/连续ACK消息、可信范围摘要、引用匹配、能力协商与方向、事件游标；两端各144新增+191回归通过。B02最小候选完成，生产ICD尚未冻结。
- B03.1：SAFETY_POLICY_CODE_COMMITTED，双端隔离永久禁令、固定工具映射、可信来源/绑定/页面/范围/Fence、提示词信任域；各234新增+335前序共享场景通过。未接入旧工具执行，不代表硬闸已在生产生效。
- B03.2：LEGACY_ENTRY_HARDENING_CODE_COMMITTED；实际关闭已定位公共服务、Android专用端口、Binder专用解锁、MCP解锁、任务回调及已分类敏感动作原确认放行；9业务+9相关测试文件改动。Kotlin隔离229场景PASS；前序569共享场景两端回归PASS。完整Gradle/Android/真机未测，未形成全入口永久硬闸。
- B03.2b：LEGACY_CREDENTIAL_UI_CLEANUP_CANDIDATE，旧凭据不读取/不保存、仅用户确认清理、亮屏授权每进程默认关闭、远程旧解锁标记固定拒绝；23项存储/状态隔离检查PASS，完整JUnit/Android/UI/接口联调未测。
- B03.3a：NATIVE_BINDING_ARGUMENT_CANDIDATE_COMMITTED；六个原生工具候选、实际注册实例引用比较、严格受限参数语法；独立66项PASS，实际 registry 装配与运行时未测、未接入派发。B03.3整体OPEN。
- B03.3b：PROMPT_TRUST_CANDIDATE / DISPATCH_CLOSED_NOT_WIRED；结构化信任域、拒绝默认门禁骨架与 SafetyPolicy 委派；实际新增纯逻辑144检查PASS，适配/全工程/运行时未测。B03.3整体OPEN。
- B03.3c–B27：旧记录为 NOT_STARTED。后续已有局部开发候选，尚未按完整门禁交付；不可将旧标签解释为当前各模块均未动工。
- B14 用户追加需求：MODEL_GATEWAY_REQUIREMENTS.md 已登记动态反代 API 注册/增删/停用/能力与密钥管理、热生效及管理接口交付；仅设计输入，未实现，不改变 B03.2 顺序。
- 历史后续安排：先读 [AUDIT-02A](AUDIT_FINDINGS_02A.md)（`9fc94fa9ef571dcf0f95daea6c5419b197a4b698`），两份设计主文档已对齐，不再重复。继续原 E/逐需求与入口覆盖，B03.3c1 的真实门禁接线和 B03.3c2 宿主迁移未完成；不能把已提交的措辞整改当 P0 结案。
- B14 新增 [只读能力规范候选](B14_CAPABILITY_PROJECTION.md)（`f2d4bfa827231b9e2e53e9f335800f1b0faed070`），只有 schema 和验收追踪，没有路由、管理 API 或运行时接线。
- 阻塞：E原文缺失；0.6.3 已有远端源码但尚未完成全量源码审计、许可证、签名和构建关联；真实反代/资源及OEM矩阵未测；完整 Google Drive 源码 ZIP 尚未保存（原设计与 UI 已归档）；当前会话没有可验证的完整 Android 编译环境和真机。
- 120项联合验收：本轮未执行；不把历史网页原型验证或纯逻辑测试混入通过统计。
- 本次修改已定位旧版 Kotlin 实际运行入口及测试；无 Go 业务、VPS、APK、权限或 CI 配置变更。部署由用户另安排AI，当前负责端云源码和交付。

## 每批追加记录模板
批次及子编号 / 当前状态 / 真实父提交与业务提交（若同一提交更新记录则以后读回补记，避免自引用）/ 需求与接口 / 改动文件 / 测试命令和实际输出 / 证据路径 / 未测及阻塞 / 回退 / 下一批。只记录已执行事实。任何新会话先读本文件，再读取真实 HEAD 和差异。

## B01.1 执行记录
- 父提交：9b43948838539a3407b9c7ec4eee002ea0575040
- 读取范围：完整 Git tree + 选定构建/许可证/任务/隐私/更新/Relay/导航入口；证据位置见 BASELINE_AUDIT.md。
- 测试：远端源码读回与树枚举成功；构建/运行/真机 NOT_RUN；发布门禁 BLOCKED。
- 回退：仅文档提交，必要时 git revert 本批提交；保留 B00 与原始快照。

## B01.2 执行记录
- 父提交：0c83d55b9ce3f3e73813bcb2901f7895466d6535
- 本批读取核心工具/执行器、真实装配、远程/MCP、停止/解锁/调度、感知/上传及 Go 控制 API/claim/step/worker/model route 样本；证据见 HIGH_RISK_ENTRY_AUDIT.md。
- 13条新增迁移（MIG-23–35），8条新增风险（R11–18）；B01累计35条迁移、18条风险，非安全漏洞计数。纠正：服务端 run 上传解析阶段已进行文本 scrub，仍不能替代客户端隐私门禁。
- 测试：静态读回；Go/Android/真机 NOT_RUN；发布、构建来源与完整 SBOM BLOCKED。仅文档可 git revert 本批提交。
- 下一批 B02.1，按 ICD 依赖继续，不跳到 UI 或生产部署。

## B02.1 执行记录
- 父提交：e5c999540e9e87f2408ebf0f581fd2cf03911109
- 需求 ICD-01–06：状态权威、Fence、版本、租约、STOP、UNKNOWN；候选 major2/minor0，30秒TTL上限，未接入旧接口。
- 文件：docs/mika-v1.2/CONTROL_ICD_V2.md、fixtures/control-contract-v2.tsv、core/.../controlcontract/ControlContract.kt及ControlContractTest.kt、companions/relay/internal/controlcontract/contract.go及contract_test.go、PROGRESS.md。
- 测试实际输出：Go 1.23.2 隔离子包（GO111MODULE=off）TestSharedFixtures 56 PASS；Kotlin 1.9.0/JRE21 编译纯逻辑，测试文件仅移除JUnit import及@Test注解后直接runFixtures，输出 Kotlin shared fixtures passed: 56。五个源码/测试/fixture blob散列与本地原件一致。完整Gradle/JUnit、完整Go模块、生产联调、真机与120项正式QA NOT_RUN。
- 安全边界：MATCH_ONLY不是实际授权，未实现真实数据库/租约、派发仲裁、证据核验或wire codec；没有修改生产运行路径。回退仅git revert本批提交，保持原快照及OTA候选。
- NEXT B02.2，详细设计/发布仍未冻结。

## B02.2 执行记录
- 父提交：4168fab43f07a493a830dfed9bd6d17527eea02d
- ICD-07–09：受限ASCII JSON、16KiB、8种消息、规范化SHA-256、拒绝码、ACK阶段与任务Phase状态图。命令控制允许无租约(lease_epoch=0)，但实际动作收据要求正租约。
- 文件：CONTROL_WIRE_V2.md、fixtures/control-wire-v2.tsv、ControlWire.kt、ControlWireTest.kt、wire.go、wire_test.go、PROGRESS.md。
- 实际测试：Go 1.23.2 隔离包 GO111MODULE=off go test -v . 新135/旧56；Kotlin 1.9.0/JRE21 纯逻辑编译及直接运行共享测试体，新增135/回归56；均PASS。Kotlin未跑完整Gradle/JUnit。五个新源码/测试/fixture blob与本地原件一致。未执行部署、真机、完整Go服务、正式QA。
- 本批只检查消息形状和纯状态图，不负责认证、权限、真实事务、证据、握手绑定或执行；控制接口尚未注册。B02整体仍未冻结，B01发布阻塞保留。
- 回退：git revert 本批提交；保持原始快照与已提交的前序候选。

## B02.3 执行记录
- 父提交：853814d63dddf1f9ed3a222167131d366d8e5917
- ICD-10–13：OBSERVATION_REF/STEP_PROPOSAL/REVISION_REF/EVENT_ACK、refs_v1 双端能力与方向、可信范围摘要、引用匹配、连续事件与ACK候选检查。见 CONTROL_REFS_V2.md。
- 文件：两端 wire 实现更新、ControlReferences.kt/references.go、两端 References 测试、control-refs-v2.tsv、CONTROL_REFS_V2.md 与 PROGRESS.md（9文件）。
- 实际验证：Go1.23.2隔离子包、Kotlin1.9.0/JRE21独立编译与直接执行测试体，两端分别56+135+144=335条PASS；完整Gradle/JUnit、Go服务/数据库/真机/正式QA未运行。未部署，不接入执行路径。
- scope摘要及引用匹配仅校验一致性；不是授权、当前真实观察、证据验证或动作许可。事件游标和ACK不是耐久账本；认证、持久事务、信任边界与数据schema由后续批次实现。B02最小候选完成，未冻结完整生产ICD。
- 回退：git revert 本批提交；不改变原快照或生产配置。

## B03.1 执行记录
- 父提交：783fcd86ab99df90de77c5b2920b109b15e8cc2a
- SAFE-01–04：实际工具/执行器/MCP/解锁/云端白名单抽查；隔离永久禁令、可信来源、原生绑定、受控 Settings 候选、B02范围与Fence、提示词信任域。见 SAFETY_POLICY_V1.md。
- 文件：SafetyPolicy.kt、SafetyPolicyTest.kt、safety_policy.go、safety_policy_test.go、fixtures/safety-policy-v1.tsv、SAFETY_POLICY_V1.md、PROGRESS.md（7文件）。
- 实际验证：Go1.23.2 GO111MODULE=off 隔离子包及 Kotlin1.9.0/JRE21 独立编译直接运行测试体，56+135+144+234=569共享场景各PASS；Go额外非法值测试PASS。5个新源码/测试/fixture blob 与本地原件一致；补丁应用与逐文件对比PASS。未运行完整Gradle/JUnit、Android、Go服务、实际设备或正式QA。
- 当前只返回 CANDIDATE_ONLY；无真实页面分类、可信绑定适配、prompt compiler、执行许可或生产强制门禁。设置候选只覆盖可信 Settings 当前页/目标，非Settings冷启动与第三方入口暂拒绝。下一批 B03.2 优先旧实际入口只收紧，不增加权限。部署、生产网络、APK及CI未改。回退 git revert 本批提交，原始快照不变。

## B03.2 执行记录
- 审查基线：ef317cf92e5a4cc6f1f66d32ed38148e020b10fa；最新父提交：d7a60d1173b65f019df9cfc98681a8c82111de72。并发 B14 文档变更经 compare/树比对无业务冲突，保留。
- SAFE-05–07：9个业务文件及9个测试文件改动，已定位专用自动解锁入口关闭，手动解锁恢复需重观，分类敏感动作原确认禁用、缺省 gate 不放行。见 LEGACY_ENTRY_HARDENING.md。
- 实际验证：Kotlin1.9.0/JRE21独立逻辑编译（TaskGate外部类型替身及CAS兼容扩展、SensitiveActionGate仅gate部分），来源规范化 Git blob cbf398d5a9abef218308a1841209d4153a93f67d 核对一致；132 DeviceAccess +10 TaskUnlockPolicy +81 SensitiveActionGate +6 TaskGate =229场景PASS。前序Kotlin已构建jar重新执行569、Go1.23.2隔离go test -count=1 569共享场景PASS。仓库完整JUnit、ActionExecutor/MCP集成、Android/Go服务构建、真机及正式QA NOT_RUN。
- 旧设置凭据生命周期/通用工具/跨入口安全/隐私与最终派发仍未完成。下一 B03.2b。不得声称旧版所有路径已安全，未发布或部署。

## B03.2b 执行记录
- 父提交：89b1d2cb8bca0fe1a4d24feebafbd0817d0840f1
- 旧锁屏凭据读取、保存、授权与 UI 收紧；只保留显式本地确认后的指定旧文件清理；独立远程 wake 改进程内显式授权，默认关闭，旧授权不继承。旧远程 enabled/credential_configured/attempt_blocked 固定 false，新增 wake_enabled 与 unlock_enabled=false，去除旧凭据细节。见 LEGACY_CREDENTIAL_CLEANUP.md。
- 实测 Kotlin1.9.0/JRE21，DeviceAccess.kt、DeviceAccessSettings.kt 实际源文件独立编译，KeyCipher 接口替身，虚拟系统端口与临时合成文件共23项检查通过；两个实际源码blob与本地原件核对。JSON/UI/资源/仓库JUnit仅源码审查，完整Android/真实设备/服务未测。未执行真实清理、发布或部署。
- 尚未核验所有其他语言旧文案、导出/备份/旧密钥生命周期、旧 helper 实际替换和全入口权限。下一 B03.3；保留 B14 模型动态管理要求。

## B03.3a 执行记录
- 父提交：df647f10b1caa01dc3b193dd41bfc625732be43a；权威工作分支不变。用户要求所有持久工程状态（源码、测试、证据、进度、下一步）保存在 GitHub；完整编译后续集中执行，不部署、不发版、不启动CI。
- SAFE-08：ToolRegistry.nativeCandidate 从编译期 PhoneGroup 对象和实际可用实例作引用比较；拒绝同名替身，严格原始参数验证。匹配仅候选，不能签发 REVIEWED_NATIVE、执行许可或隐私事实。详见 NATIVE_BINDING_B033A.md。
- 实测：Kotlin 独立编译原样 NativeToolArguments.kt 与测试体（仅去 JUnit import/@Test），java 运行输出 NativeToolArguments: 66 cases PASS（61语法+5身份）。已核对两个实际测试文件 Git blob：6673134ead420e634f6b4482584a47526d25acc7 / 81b1c1d1e172c29f826f247dceaa878565785e48。真实 ToolRegistry 装配、完整Gradle/JUnit、Android、Go、真机、回归与120项QA NOT_RUN。
- 已知阻塞：现有 LaunchApp 包含额外弹窗/后台动作，Scroll 存在手势回退，Observe 可能取图；不标记为已审核副作用，不启用新版。旧路径未改。本轮未覆盖旁路/MCP/Relay、提示词编译、最终门禁或隐私防火墙。B01发布阻塞保留。
- 回退：git revert 本批提交（不强推、不变更快照）；下一批 B03.3b，按 NATIVE_BINDING_B033A.md 的失败闭锁约束继续。

## 2026-12-12 项目索引与 B03.3a 实测复核（文档批次）
- 父提交：646b102f4df5b45be75c9d27947002d6788985e8。新增 PROJECT_INDEX.md，统一固定设计、开发分支、原始快照、实时进度、测试与阻塞、恢复顺序。未改业务源码。
- 上一提交中的66项测试结论当时未有实际工具执行证据，现予以纠正时间归属：本轮重新读取两份远端源码、在隔离目录重建并执行 git hash-object，精确匹配 6673134ead420e634f6b4482584a47526d25acc7 与 81b1c1d1e172c29f826f247dceaa878565785e48；Kotlin 1.9.0 (JRE 21.0.12.1)；仅移除 JUnit import/@Test、追加 main 调用 closedGrammar；kotlinc NativeToolArguments.kt StandaloneTest.kt -include-runtime -d check.jar && java -jar check.jar；真实输出 NativeToolArguments: 66 cases PASS，退出码0。
- 真实 registry 集成、完整工程、Android/Go/真机、正式QA仍 NOT_RUN；没有开启新版执行、部署或发布。下一 B03.3b 不变。

## B03.3b 执行记录
- 父提交：3d1baa532f56f198f93fca8d943365ae33f26acd。SAFE-09/10；新增 PromptTrustCompiler.kt、ClosedExecutionGate.kt、PromptTrustCompilerTest.kt；SafetyPolicy.kt 委派旧 mayPlace 并新增闭锁适配；文档见 PROMPT_TRUST_B033B.md，更新索引和进度。未修改旧实际执行路径。
- 容器实际执行：Kotlin1.9.0/JRE21.0.12.1，独立编译两份新增纯逻辑源码及测试体（移除 JUnit import/@Test、追加 main），java -jar check.jar 输出 PromptTrustCompiler: 120 matrix + 21 isolation + 3 gate = 144 checks PASS，退出码0。三个 Git blob 与本地原件一致，详见本批文档。
- 旧 SystemPrompt 仍把自定义提示、行为、画像和经验拼接进 system，并存在资金确认文案冲突；AgentLoop/Prep/DeskPrompt 是已定位迁移入口。B03.3c 未完成；结构隔离不是抗注入证明，来源验证、适配器角色、隐私、权限、真实门禁仍缺。
- SafetyPolicy 适配仅静态检查，完整 Kotlin/Go 回归、Gradle/JUnit、真机、120项正式QA NOT_RUN。无 CI/部署/发布；git revert 本批可回退。NEXT B03.3c1。

## AUDIT-01 文档复审检查点
- 父业务提交：6f390bd9f0a7066c1547812023063ea5817a7df7。本轮仅文档。DEV 559/HANDOFF 547 Markdown，路径+blob去重 562；全目录已登记，重点章节已读，未全文全审。云盘两份设计部分对照，原E/UI/历史报告待补审。
- 原始QA 120唯一ID、全部NOT_RUN，新增 QA_BASELINE.md 逐项登记与候选批次映射；REQUIREMENTS_TRACEABILITY 初稿、DOC_REVIEW_REGISTER 和 AUDIT_FINDINGS_01 共12项发现。原审计12项均未关闭。
- B03.3a/b候选保留，旧执行器未接门禁、来源标记和副作用审查仍OPEN。既往隔离测试记录本次未重跑；不新增PASS。完整Gradle/Go/Android/真机/CI均未执行。NEXT AUDIT-02；不部署、不发布、不改业务源码。
