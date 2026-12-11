# Mika 开发进度与会话恢复入口
更新：2026-12-11。权威分支：dev/mika-v1.2-ota-p0。
计划：IMPLEMENTATION_PLAN.md。自动 AI 接力已取消；用户自行编译。

## 当前检查点
- 原始快照：0a6c8d77580945da497fa43308f9a59312000abf（0.6.3/83），保持不变。
- 最近已核实业务代码提交：2ad3265a106649b53181449576e09d2a769776d2。
- B00：CODE_COMMITTED / ANDROID_BUILD_NOT_RUN / DEVICE_NOT_RUN。7文件：ApkIntegrity、ApkUpdater、AutomaticUpdates、UpdateDownloadControls、两个语言资源、ApkReleaseIdentityTest。之前聊天报告独立 Kotlin 核心逻辑15项测试通过，本轮未重跑、未取得原始输出，不计正式 Android/QA 验收。缺少真实编译、升级迁移、在途任务停止、签名/版本和元数据新鲜性等验证；归 B09。
- B01.1：AUDIT_RECORDED。固定快照完整树 6046 entries / 5323 blobs，选择性正文审计；BASELINE_AUDIT.md 与 DEPENDENCY_BASELINE.md 已登记。发现10项风险、22项迁移条目；此为静态审计而非实现、完整 SBOM 或安全验收。B01 整体仍 OPEN。
- B01.2：AUDIT_RECORDED，HIGH_RISK_ENTRY_AUDIT.md 已登记 MIG-23–35、B01-R11–18 和 B02 契约输入。静态准备完成；B01 整体验收仍 OPEN/BLOCKED，未核验入口/SBOM/签名/构建不得启用或发布。
- B02.1：CONTRACT_CODE_COMMITTED（本次提交，未接入运行时）。新增 Kotlin/Go 纯合同类型、共享fixture、ICD文档；两端各56项独立样例PASS（Go子包实测、Kotlin独立编译与直接运行fixture体，未跑完整Gradle/JUnit）。B02整体未冻结。
- B02.2：WIRE_CANDIDATE_CODE_COMMITTED，新增两端严格 wire 校验、8种消息、ACK/Phase 转移、共享135条用例；两端各135新增+56回归实际通过。未接入生产、完整工程未测。
- B02.3：REFS_CONTRACT_CODE_COMMITTED，新增四种引用/连续ACK消息、可信范围摘要、引用匹配、能力协商与方向、事件游标；两端各144新增+191回归通过。B02最小候选完成，生产ICD尚未冻结。
- B03.1：SAFETY_POLICY_CODE_COMMITTED，双端隔离永久禁令、固定工具映射、可信来源/绑定/页面/范围/Fence、提示词信任域；各234新增+335前序共享场景通过。未接入旧工具执行，不代表硬闸已在生产生效。
- B03.2–B27：NOT_STARTED（正式执行功能须过门禁）。
- B14 用户追加需求：MODEL_GATEWAY_REQUIREMENTS.md 已登记动态反代 API 注册/增删/停用/能力与密钥管理、热生效及管理接口交付；仅设计输入，未实现，不改变 B03.2 顺序。
- NEXT：B03.2 旧版实际自动解锁与敏感确认入口只收紧改造；先核对真实调用者/测试，关闭已定位的AI自主解锁及永久敏感动作普通确认放行，保持手动解锁恢复，不新增权限。B03.3再补可信工具适配器/Prompt Compiler及全入口强制门禁；保留B01阻塞，不重复B03.1。
- 阻塞：E原文缺失；0.6.3 已有远端源码但尚未完成全量源码审计、许可证、签名和构建关联；真实反代/资源及OEM矩阵未测；完整 Google Drive 源码 ZIP 尚未保存（原设计与 UI 已归档）；当前会话没有可验证的完整 Android 编译环境和真机。
- 120项联合验收：本轮未执行；不把历史网页原型验证或纯逻辑测试混入通过统计。
- 本次新增隔离端云合同代码/测试/文档；不改既有运行时、VPS、APK或 CI 配置。部署由用户另安排AI，当前负责端云源码和交付。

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
