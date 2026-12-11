# B01.1 — 0.6.3 源码基线审计与迁移清单
日期 2026-12-11 | 状态 AUDIT_RECORDED（本子批完成静态盘点，B01 整体未关闭）
依据：固定原始快照 0a6c8d77580945da497fa43308f9a59312000abf；Git tree d5b6d3187fe032297ae49bd2067fa8bd58d1bbdf；开发父提交 9b43948838539a3407b9c7ec4eee002ea0575040；此前 OTA 业务候选 2ad3265a106649b53181449576e09d2a769776d2。
范围：仓库完整树枚举、选择性正文检查（构建、许可证、入口及风险样本），不是逐行审查全部文件、实际依赖解析、二进制验证或运行测试。文档记录不改变安全门禁、代码、签名、生产配置或公开发行权限。所有路径均相对于固定快照，除显式 B00 例外；可用 git show <SHA>:<path> 复查。仓库公开，本文不复制实际秘密、内部端点、设备序号、证书指纹或用户日志。

## 1. 基线及架构
GitHub recursive tree 返回 truncated=false、6046 entries，其中 5323 blobs、无 gitlink (160000)。app 3020、core 1643、companions 146、sandbox-server 14、plugins 31、eval 129、docs 173、openspec 109、tools 30；其余为根目录文件与构建/CI/许可。此为文件对象数量，不是功能、代码行数或测试数。主 Kotlin 源目录 app 1040 blobs、core 685 blobs；含非 Kotlin 文件可能性，不能等同类数量。

| 组件 | 已读证据 | 职责与处理 |
|---|---|---|
| :app Android | settings.gradle.kts; app/build.gradle.kts; AndroidManifest.xml | 原生 Compose、系统适配、权限、设备执行、持久本地状态；唯一现有 APK，保留 applicationId，逐步收敛旧入口 |
| :core JVM | core/build.gradle.kts | Kotlin 代理、工具、模型/网络、证据、学习、远程、工作区，独立 JVM 测试；不强行另起全新 core |
| companions/relay | go.mod; README.md; control_store.go; tenant_schema.sql; tenant_migrate.go | Go 网关、控制存储、调度及知识原型；已有 SQLite，不再造并行权威 DB；详细事务/隔离见 B07/B08 |
| companions/mika | pyproject.toml | Python CLI，>=3.10，无声明第三方运行依赖；远程入口必须与核心权限统一 |
| companions/mika-feishu | 目录及 workflow 文件 | 可选渠道连接器；保留源码但迁移前禁用非必要渠道，实际功能和依赖未详审 |
| companions/monitor | 目录 server.py、mika_audit_monitor.py、runbook | 监督诊断候选；生产身份、监听、实际部署未证实，不执行安装 |
| companions/vps-updates | publish_guarded_release.py | 签名/版本/摘要发布检查和原子 latest 指针；保留，B09 验证兼容；不执行 |
| sandbox-server | go.mod; README.md | Go 1.22 声明，独立 BYO-VPS 沙箱候选；不得把它当 Relay 或新增部署；B03 审计 shell/文件权限，默认禁用不满足硬闸的路径 |
| plugins / tools / eval / openspec | 目录树 | 插件、构建、测试、历史规格；现有测试与要求资产保留，动态执行入口纳入 B03/B26；未授权插件不自动加载 |

## 2. 构建与签名
settings.gradle.kts 仅 include(":core", ":app")；app implementation(project(":core"))。
- Gradle Wrapper 8.11.1；AGP 8.7.3；Kotlin 2.1.20；JVM toolchain 17；Compose BOM 2024.12.01。
- namespace/applicationId com.wangzan101.mika；compileSdk=36、targetSdk=35、minSdk=29、versionName=0.6.3、versionCode=83。源码事实不等于设备 APK 身份。
- app/build.gradle.kts 104–152 定义条件 release 签名与 debug/perf/logs 构建类型；release 需要正确的既有密钥；perf 使用 debug 签名，不能拿来覆盖不同签名正式 APK。release/perf 按 ABI 拆 universal/arm64；非 arm64 沙箱能力需另测。禁止复制密钥到仓库，禁止以改包名/降级/卸载旧版绕过迁移。
- CI 文件 .github/workflows/ci.yml：JDK17、SDK36，JVM/Android、CLI、Relay、设备测试编译；完整 CI 手动或 release 调用。另有手动 mika-test-apk.yml、test-apk.yml、feishu-connector.yml；PR policy 监听 pull_request。release-apk.yml 有版本标签、特殊 release 分支和手动入口，读取完整发布条件前不得触发。签名指纹变量和校验步骤存在，不代表当前密钥已配置或正确。此次仅开发分支文档提交，不打标签、不 dispatch、不执行发布脚本。
- AGENTS.md 要求 Windows 精准 --tests，完整回归交 Linux CI，不把 JVM 单测当真机成功。本文不复制其中设备标识、个人路径，不使用其 ADB 示例执行真实设备操作。
- 尚需核实 SDK/AGP 实际兼容、所有依赖解析/下载、二进制内容与 hash、构建来源、APK 证书、旧版升级数据；不能标 PASS。

## 3. 依赖清单（声明级，不是完整 SBOM）
详见 DEPENDENCY_BASELINE.md。根 LICENSE Apache-2.0，NOTICE 保留原作者声明。licenses/THIRD_PARTY_NOTICES.md 已存在，含 GPL/LGPL 组件及来源说明；不等于逐项验证了实际二进制、对应源码包或许可履约。PRoot、talloc、Alpine rootfs 必须复核实际版本、补丁、对应源与静/动态链接义务；不因修改 UI 删除原作者归属或第三方 notices。禁止引入未经许可的 Apple 专有资源。发布许可证门禁仍 BLOCKED。

## 4. 重点现有功能与迁移决策
状态说明：KEEP=保留并回归，ADAPT=沿旧实现改造，DISABLE=按新版边界关闭不合规能力（本批仅决定，未实际禁用），REPLACE=替换旧入口、兼容合法数据，VERIFY=待查真实调用/证据。存在文件或入口不代表已具备文档要求的闭环。

| 迁移ID / 功能 | 现有证据 | 决策/批次 | 验收或阻塞 |
|---|---|---|---|
| MIG-01 用户任务与队列 | app/task/TaskService.kt:555–670、TaskRunControl.kt:44–106、TaskCenterState.kt | ADAPT B05/B06；所有 start/reserved/trigger/channel/MCP/followup 入口统一仲裁，保留正常会话 | QA-B01–B10、D01–D04 |
| MIG-02 全局暂停与撤权 | app/settings/MikaPause.kt:24–40、task/MikaPauseControl.kt | ADAPT B05；已有同步偏好标记，不等于持久动作围栏；不得自动恢复用户停止 | QA-B03/B05/B09/D08 |
| MIG-03 系统权限/自检 | AndroidManifest.xml:5–86、app/setup、selfcheck、cap | ADAPT/DISABLE B03/B04/B11；SMS/通话记录/联系人写/健康写/后台位置等敏感声明与默认最小权限冲突，逐项检查调用链并关闭不必要能力；禁止静默授权、远程解锁/读取验证秘密 | QA-A01–A05/G09/G10 |
| MIG-04 受保护动作 | core/safety/gate/SensitiveActionGate.kt:8–13,55–76 | ADAPT B03；PAYMENT/CREDENTIAL/PROTECTED_SCREEN 标 humanOnly，但 ACCOUNT_SECURITY 等不全是 humanOnly，确认后可能 EXECUTE_ONCE；永久财产硬闸不能经普通确认解除；非财产写本期也关闭 | QA-G01–G03/G09；全路径证明未得 |
| MIG-05 观察/定位 | core/screen、app/cap、a11y、device | ADAPT B04/B11/B12；窗口、几何、语义及视觉证据适配；目录存在，不宣称全部路径已审核 | QA-C01–C10 |
| MIG-06 实际证据 | core/safety/verify、run、app/record、supervise | ADAPT B06/B13；动作记录不自动等于业务完成；固定验收与 UNKNOWN 对账 | QA-D03/H01–H04 |
| MIG-07 云端认证与设备 | companions/relay/README.md、tenant_migrate.go、tenant_schema.sql | ADAPT/DISABLE B07；旧 README 描述单 owner/单 phone、phone token 转发及可选远程解锁，另有新租户 schema；不得将旧远程解锁或通用远程能力接入新版；验证各入口认证主体、租户与撤权 | QA-A06/A07/I01–I06 |
| MIG-08 云端任务/事务 | relay/control_store.go:92–164、dispatch_guard.go、orchestration_schema.sql | ADAPT B08/B10；现有 WAL、NORMAL、单连接、启动事务与部分调度；不够关键事务 FULL 目标，核实安全水位、幂等/ACK/停止；保留可回滚迁移 | QA-D01–D10/K04/K05 |
| MIG-09 模型与云端默认 | core/model、cloud、remote；relay/model_route.go；app/ui/Navigation.kt:29 | ADAPT/REPLACE B14/B15/B20；现有本地模型/配置路由不能默认暴露；复用网络/能力适配器，真实反代额度与故障域未测 | QA-E01–E10/J01 |
| MIG-10 定时与通知 | TaskService.startTrigger、app/proactive、core/trigger | ADAPT B22；trigger 已有 windowKey/前台服务交接；不能据此认定息屏、锁屏、投屏可行；旧 preauthorized call 入口仍纳入硬闸 | QA-F01–F10 |
| MIG-11 远程 CLI/MCP/渠道 | companions/mika、mcp、TaskService.startMcp/startChannel | ADAPT/DISABLE B03/B05/B07；不必要工具、旧未授权入口、通用执行器关闭；兼容只读经验证入口 | QA-B01/B05/G03/I01 |
| MIG-12 首页/导航/主题 | app/ui/Navigation.kt:29,36、ui/theme/Tokens.kt:14–95、ui/components/Controls.kt | REPLACE/ADAPT B19/B20；已有 NavStack、Compose、动效及颜色 tokens，可复用，不重写整个 UI；保留合法对话数据，按四导航迁移 | QA-J01–J04/J08/J09 |
| MIG-13 胶囊与执行链 | app/capsule、task/record、about/ui/UpdateReadyCapsule.kt | ADAPT B21；统一真实状态源、独立 STOP；旧浮层/圆圈必须盘点后替换，不能因动画延迟停止 | QA-B08/J05–J07/J10 |
| MIG-14 会话/画像 | app/chat、memory、personal、core/personal | ADAPT B24；用户同意、临时会话、纠正/撤销、账户隔离；未核旧数据 schema，不盲迁移 | QA-I05/I07–I10 |
| MIG-15 学习/知识 | core/learn、app/knowledge、relay/flywheel_schema.sql、tenant_schema.sql | ADAPT B25；已存在候选模块，需同时交付检索校验/撤销/失效；公开自动晋升、黄金快栈、权重训练关闭；旧 global 数据不能自动授权或变公共 | QA-H04–H10/I09/I10 |
| MIG-16 凭据 | core/safety/gate；app/backup、settings | VERIFY/ADAPT B04/B23；未验证独立 Vault；账号密码本机受限引用，验证码/财产/验证秘密不可采集，备份/导出/日志全路径审计 | QA-G04–G10 |
| MIG-17 APK OTA | app/about/ApkUpdater.kt、ApkIntegrity.kt、UpdateChecker.kt、AutomaticUpdates.kt、UpdateDownloadControls.kt；relay/control_ota.go；vps-updates/publish_guarded_release.py | KEEP/ADAPT B09；已存在下载、校验、系统安装器及发布工具；B00 仅候选 | QA-A08/A09/L06/L07 |
| MIG-18 配置/知识热更新 | core/hotupdate/HotUpdate.kt、Ed25519Pure.kt、app/hotupdate/HotUpdateKeys.kt | ADAPT/DISABLE B26；A/B 签名槽存在但激活/回滚/信任根仍需验证；未验证远程脚本/插件不会执行前禁止启用 | QA-L06/L07 |
| MIG-19 沙箱/插件/终端/文件及旧多媒体能力 | sandbox-server、plugins、app/terminal、cap、voice、calls、browser、media | VERIFY/DISABLE B03/B04/B20/B26；不盲删源码与合法旧数据，按产品目标保留或隔离；高风险系统、第三方写、通用 shell、远程解锁及未审插件不得启用 | QA-G01/G03/G10/K06/L10；入口清单待 B01.2 |
| MIG-20 备份/恢复/删除 | app/backup、relay/control_store.go、tenant schema | ADAPT B18；allowBackup=false 不是全链路数据不外泄证明；水位/删除传播/外部保留另验 | QA-D09/I09/I10/L08/L09 |
| MIG-21 多设备/多租户/资源 | relay/tenant_migrate.go、quota_register.go、dispatch_guard.go、orchestration_schema.sql | ADAPT B07/B17；代码结构不证明生产可承载多用户；资源、调度和一致性需要隔离实测 | QA-K01–K10 |
| MIG-22 诊断和回归 | eval、tools、app/src/androidTest、core/src/test、CI | KEEP/ADAPT 各批/B27；使用隔离合成数据、定向测试；旧测试不得被删掉以掩盖行为变更 | 全部 QA；旧测试结果须独立保留 |

## 5. 可定位的冲突与高风险问题
B01-R01 (P0) AndroidManifest.xml:8–40 等声明高敏感权限，旧 Relay README 59 行描述可选远程 wake/unlock。仅声明不证明授予或调用；新版必须有逐权限、导出组件、实际工具入口清单；远程解锁禁止，风险入口默认关闭；B03/B04/B11，QA-A01/A02/G09/G10。
B01-R02 (P0) SensitiveActionGate.kt:55–76 对非 humanOnly 且页签名相同的确认可 CLAIMED/EXECUTE_ONCE。现有分类不是全链路永久禁令；例如账户安全类不能仅靠分类后普通确认。B03 以不可信页面/模型/知识为输入，硬闸在真实派发前复检；QA-G01–G03/G09。
B01-R03 (P0) relay/control_store.go:102–105 使用 synchronous(NORMAL)，并只在启动检查 WAL。与 V1.3 安全关键事务等效 FULL 目标冲突；不把单连接等同 fsync 证据。B08 统一连接级持久性及失败闭锁，故障/磁盘测试；QA-D10/K05。
B01-R04 (P0) tenant_migrate.go:65–73 给既有表默认 default/global；tenant_schema.sql:8–18 为内存表 UNIQUE(tenant_id,memory_key)，但无显式 tenant 外键；orchestration_schema.sql 多处旧全局键。现阶段不能证隔离或断言已发生泄漏；迁移时来源不明的历史数据隔离，不自动公开，所有对象/缓存/异步作业验证认证主体；B07/B18/B25，QA-I01–I06/I09/I10。
B01-R05 (P0) task/TaskService.kt 有多入口，TaskRunControl.cancel() 已置 stopPressed/cancel inbox 等；没有证明所有模型回调、OS动作、旧许可统一停止边界。B05/B06 逐入口持久围栏，记录在途未知；QA-B01–B10/D01–D04。
B01-R06 (P0) OTA 已有同签名、高 versionCode、严格摘要验证。B00 增强元数据/身份及确认，但仍需下载边界、来源/时效、缓存验证竞态、安装前停止/未知副作用、迁移与防降级；Releases.kt:123–142 缓存没有序列化 betaVersionCode，需评估真实 beta 路径和兼容，不能默认为稳定发布。B09，QA-L06/L07。
B01-R07 (P0 发布阻塞) HotUpdateKeys.kt 注释明确生产前替换发布公钥；并未证明当前公钥受信。HotUpdate.kt:117–168 分项校验时直接修改非活动槽，部分失败可能残留；174 行 validateLoadedSlot 默认 true，且先保存 trial 状态再校验；回滚/待确认覆盖/撤销墓碑、序列和资源上界未获证。B26 先确定可信根、允许类型/路径/总字节、原子 staging、验证必需、撤销/回滚持久性；不加载任意代码或变更硬闸。QA-L06。
B01-R08 (P0 发布阻塞) 仓库已有许可和二进制 notices，但真实 APK 证书、对应源、SBOM、合规渠道未验证。B01.2/B09/B27；QA-A08/L10；不得为测试运行发布。
B01-R09 (P1) 当前导航列出 Models/ModelSetup/VoiceModel 等大量路由，与 V1.2 默认云端、简洁四导航目标不同；先审真实可达性与设置数据，不盲删旧存储；B19/B20，QA-J01/A08。
B01-R10 (P0 规模阻塞) 单 owner/phone README 与新租户代码同时存在；须区分文档过时与真实部署，不承诺 HA/无限免费/并发数量。B07/B10/B14/B17/B18/B27，QA-K01–K10/L09。

## 6. 测试与下一步
本轮验证：固定提交与完整树读回成功；读取构建、许可证、入口、OTA/热更新、SQLite、租户及 UI 样本成功；未执行 Gradle、Go、Python 或真机测试。不是 B01 全量审计或 QA PASS。
建议用户在隔离工作区（JDK17 + SDK36，保持原签名私下验证）执行下列非发布命令；不得在 Windows 无过滤全量单测：
- Windows: .\gradlew.bat :app:testDebugUnitTest --tests "com.wangzan101.mika.about.ApkReleaseIdentityTest" --tests "com.wangzan101.mika.about.ApkIntegrityTest"
- Windows: .\gradlew.bat :app:assembleDebug （仅 debug 构建，不覆盖正式安装）
- Linux: ./gradlew :core:test -x repoTest --tests "com.wangzan101.mika.core.safety.gate.SensitiveActionGateTest"
- Relay 独立隔离目录：go test ./...（需合法依赖、无真实服务凭据；先检查测试环境配置）
- 实际 OTA 必须使用经用户授权的同签名、更高 versionCode 候选、备份/迁移/拒绝测试；验证证书时仅保留脱敏比较结果。
- QA-A08/A10/L10 均未执行，完整构建/SBOM/真机、现网/反代能力均待证。E 原文仍缺。
NEXT B01.2：针对高风险入口做第二轮静态清单（真实工具注册与派发、系统权限/导出组件/远程入口、隐私出口、停止/热更新 activation 调用）；记录 APK 证书/构建和依赖 SBOM 为需用户环境验证的阻塞，补齐迁移行与 B02 契约输入。不要重复全树或本轮构建盘点。仍以小批次执行；P0 功能未验收不得启用。
