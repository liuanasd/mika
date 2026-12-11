# B03.2 — 旧版实际解锁与敏感确认入口收紧
日期：2026-12-11。状态 LEGACY_ENTRY_HARDENING_CANDIDATE（实际业务代码已修改，隔离验证；未上线）。
开发审查基线 ef317cf92e5a4cc6f1f66d32ed38148e020b10fa；提交父版本 d7a60d1173b65f019df9cfc98681a8c82111de72。提交前发现并发新增 B14 动态反代管理需求文档；compare 确认父版本仅领先1次、没有分叉，且新增 MODEL_GATEWAY_REQUIREMENTS.md 和更新 PROGRESS.md 与本批18个代码/测试文件无重叠。保留该需求、以最新 HEAD 作父提交，不强推、不覆盖。
本批 SAFE-05/06/07；承接 SAFE-01–04、B01-R11/R12/R13、MIG-23–27。范围仅收紧已定位旧入口；没有接入 B03.1 候选许可，未增加 Android 权限、未改 Go 业务/数据库、未部署、未发布 APK。

## 1. 实际代码变化
| 实际文件 | 变更与证据 |
|---|---|
| core/device/DeviceAccess.kt | 旧 unlock/unlockLocal 保留签名为纯状态查询。任何旧开关、来源许可均不再求值，完全删除旧自动解锁流程；返回 manual_unlock_required / already_unlocked / device_unavailable；不调用唤醒、凭据读取、尝试占位、锁屏交互。已手动解锁只报告真实 ready，performedUnlock=false。既有独立 wake 仍受原远程开关、系统状态及 helper 条件约束，不新增权限。 |
| app/device/AndroidDeviceAccess.kt | AndroidDeviceAccessPort 删除旧锁屏凭据框识别/焦点/点击/注入/专用诊断实现；专用锁屏动作直接 false，读取真实 PowerManager/KeyguardManager/UserManager 状态及既有 wake 保留。 |
| app/cap/phone/shell/DeviceUnlockInput.kt | ShellService 与 Shizuku wrapper 已定位的专用 Binder 解锁执行实现保留 ABI，但 dismiss/reveal/tap/enter 全部返回 false；enter 清空传入字节，不使用内容。保留原独立 wake；未修改任何通用 shell 或注入权限。旧 helper 是否已经实际替换须安装后验证。 |
| app/task/TaskUnlockPolicy.kt | 所有旧任务来源不再产生自动解锁许可，回调不求值。保留旧签名避免调用者迁移期间误差。 |
| app/task/RunPhoneStage.kt | 真实 assembleGate 不再装配自动解锁、旧解锁守卫/凭据回调，不会因用户自行解锁挂上 AI 自动解锁回锁义务。 |
| app/task/TaskGate.kt | 已定位的屏幕执行关卡锁屏时直接等待系统状态；resume 按钮不是解锁。首次与中途锁屏等待均返回需重新观察；RunAgentStage.kt 已有对 true 抛 ScreenRecoveryRequired，旧动作不得直接沿用。锁屏检查优先于目标恢复；恢复循环在每次尝试前刷新状态。保留人工接管、助手掉线和非手机任务既有等待语义。尚不是跨所有执行入口的原子最终派发锁。 |
| core/mcp/McpDeviceTools.kt | 不再发布 mika_unlock_device，旧直接调用拒绝；保留设备状态与现有独立亮屏功能。McpTaskTools 只分派实际发布的工具，旧名称不会重新成为授权。 |
| core/safety/gate/SensitiveActionGate.kt | 六种已分类敏感理由（支付、凭据、受保护页面、破坏性、账户安全、群发）均 humanOnly。删除普通确认产生 CLAIMED/EXECUTE_ONCE 的状态转换；原调用只可能重新观察、取消或不可用。历史 CLAIMED/EXECUTE_ONCE 枚举保留以避免数据兼容问题；新 gate 不能再次取得敏感动作 journal claim，历史 UNKNOWN 标记处理保留。 |
| core/action/ActionExecutor.kt | 已定位屏幕动作的敏感识别不再以 nullable gate 存在为前提。分类命中且无 gate 时返回兼容的 approval_unavailable 拒绝码、executed=false 与人工处理提示，记录受限类别而非匹配原文；不发起普通审批。即使收到历史 EXECUTE_ONCE 也不执行原动作。保留旧回放/批处理的拒绝协议；未审复合、offScreen、通用脚本等仍需统一门禁。 |

## 2. 安全裁决与兼容性
- 自动解锁与独立亮屏必须区分。旧 unlock 请求不再能产生任何自动动作；用户手动解锁后由真实系统状态确认。旧 UI/配置中“允许解锁”开关和旧凭据储存仍待清理，不能把旧开关视为有效授权。拒绝结果不包含真实凭据。现有 state/wake 兼容响应可能保留配置状态标记，尚待 B03.2b/B04 收敛。
- 所有现有 SensitiveReason 分类都禁止普通确认直接重放；扩大到破坏性与群发属于本期禁第三方写的保守裁决。不代表旧分类规则识别了所有金融、身份、财产或第三方写入。旧 ConfirmDecision、通用工具、复合/插件、非屏幕、MCP/远程等全入口仍需 B03.3 强制可信门禁。不能宣称现有 APK 已获永久财产安全闭环。
- 被停止任务、在途未知动作、旧动作账本及隐私出口分别依赖 B04–B08；用户自行处理敏感操作后不可凭普通确认把原冻结调用交给 AI，必须重新观察与重新授权。旧历史状态不得复活。
- 不更改原始快照、版本号、签名、权限、生产网络、Caddy/443/Funnel、CI/发布流程。无 Go 服务源码改动；云端仍不得被客户端状态自报当作真实证明。该提交不包含真实密码、财务数据、锁屏凭据、设备秘密或真实用户日志。

## 3. 测试与需求追踪
| ID | 目标 | 实际证据/后续 |
|---|---|---|
| SAFE-05 | 所有已定位专用解锁入口永久拒绝；手动状态恢复 | DeviceAccess、TaskUnlockPolicy、TaskGate 隔离实测；Android adapter/Binder/MCP 集成需 Gradle/真机；QA-G04/G09、B03/B05、A01/A04 |
| SAFE-06 | 已分类敏感动作不能经普通确认、历史记录、缺省 gate 放行 | SensitiveActionGate 隔离实测；ActionExecutor 各来源、旧回放、MCP 相关测试已修订/新增但完整构建未运行；QA-G01–G03/G09、D04/H03 |
| SAFE-07 | 恢复需真实系统解锁、首次/中途重新观察，取消与旧目标恢复 | TaskGate 使用真实协程与模拟系统状态测试；系统事件竞态与派发原子性 B05/B12 真机验收；QA-B01–B10/C01–C10 |

本轮独立 Kotlin 1.9.0/JRE21 编译执行：从候选 Git blob 读取 DeviceAccess.kt、TaskGate.kt、TaskUnlockPolicy.kt 的实际逻辑（只去注释/空白），SensitiveActionGate.kt 只截取 gate/记录/枚举/digest，未编译其 UI 分类器；本地规范化源集合 Git blob hash 与远端 cbf398d5a9abef218308a1841209d4153a93f67d 完全相同。使用本地 coroutines-core，TaskGate 采用 Android/资源/外部类型替身（未调用 preview 或真实文件）、本地旧 coroutines 的 CAS update 兼容扩展；人工状态、异常和回执均合成。独立 smoke 不是仓库完整 JUnit 测试，也不是 Android 编译或真实装置测试。实际输出：
```
DeviceAccess: 132 PASS (128 locked-state call combinations + 4 scenarios)
TaskUnlockPolicy: 10 PASS
SensitiveActionGate: 81 PASS (72 release combinations + 9 scenarios)
TaskGate: 6 PASS (coroutine/state-flow with Android and resource stubs)
TOTAL 229 isolated cases PASS
```
前序 B02/B03.1 独立协议候选模块未改：Kotlin 重新执行已有 safety.jar 的56/135/144/234 fixtures 全部通过；Go 1.23.2 GO111MODULE=off go test -count=1 -v . 重新执行，569共享场景 PASS、包测试 PASS。这里是回归执行，不是重新执行完整 Kotlin 构建。新业务安全逻辑仅 Kotlin 229个独立场景，不能称为双端229条。
九个相关仓库测试文件已更新：DeviceAccessTest、TaskUnlockPolicyTest、TaskGateTest、McpDeviceToolsTest、SensitiveActionGateTest、SensitiveActionExecutorTest、ActionExecutorOriginsTest、UnavailableApprovalTest、ReplayerDeniedApprovalTest。删除/替换旧自主解锁及普通支付确认成功的过时预期，保留未改变行为的回归。新测试的完整 Gradle/JUnit 运行、相关未枚举测试的预期兼容、Android/Go 服务构建与集成、真机及120项正式 QA 均 NOT_RUN。不能宣称全部旧测试通过。
建议用户隔离编译（未执行）：
```sh
./gradlew :core:test -x :core:repoTest --tests 'com.wangzan101.mika.core.device.DeviceAccessTest' --tests 'com.wangzan101.mika.core.safety.gate.SensitiveActionGateTest' --tests 'com.wangzan101.mika.core.action.SensitiveActionExecutorTest' --tests 'com.wangzan101.mika.core.action.ActionExecutorOriginsTest' --tests 'com.wangzan101.mika.core.action.UnavailableApprovalTest' --tests 'com.wangzan101.mika.core.mcp.McpDeviceToolsTest' --tests 'com.wangzan101.mika.core.learn.replay.ReplayerDeniedApprovalTest'
./gradlew :app:testDebugUnitTest --tests 'com.wangzan101.mika.task.TaskGateTest' --tests 'com.wangzan101.mika.task.TaskUnlockPolicyTest'
./gradlew :app:assembleDebug
```
真机只用合成测试账户与用户自行手动锁屏/解锁，不提交真实锁屏密码，不执行真实支付/转账，不测试安全边界绕过。验证旧端口不可用、旧设置不能授权、手动解锁后重观、停止后不得恢复、拒绝回执/不产生旧动作、Helper版本一致及无新权限。完整构建前保持候选禁发布。

## 4. 未解决与下一批
B03.2 本批对已定位实际执行路径作出只收紧改造。B03.2b（本次新增子批，不改变 B03 主批顺序）：旧锁屏凭据配置/UI、远程状态标记及遗留本地存储生命周期仍未清理；必须审计设置初始化读、旧密钥和数据迁移，禁止新保存/自动读取，明确由用户选择或经过授权的安全清理方式，不暴露旧秘密、不把普通账号 Vault 与锁屏凭据混用。同步旧功能说明、受影响 UI/存储测试，检查全部已定位 helper ABI 和构建兼容。不得自动在真实设备上删除数据。B03.3 再实现可信工具绑定、精确参数、Prompt Compiler 和统一执行入口强制门禁；与 B04/B05/B06/B12 依赖逐步闭环。B01 源码全审/SBOM/签名/构建/附录E等阻塞保留；B14 并发追加需求继续排期。
若撤回本批候选代码，开发分支使用 git revert 对应提交，不能把恢复旧安全缺口的版本发布或重新启用自动解锁；实际设备/VPS不在本次操作范围。
