# B01.2 — 端云高风险入口、调用链及契约输入
日期：2026-12-11。基线 0a6c8d77580945da497fa43308f9a59312000abf，本批父提交 0c83d55b9ce3f3e73813bcb2901f7895466d6535。B00 OTA候选另见 2ad3265a106649b53181449576e09d2a769776d2。只读静态抽查关键调用链，不重复B01.1目录/依赖统计，不宣称穷尽所有入口或验证可利用性。未编译、运行、部署、发版或操作真机。用户明确由其他 AI 负责部署，本项目工作负责端云源码、测试、交付说明、GitHub 提交；任何部署由用户另行安排。
证据路径缩写：A=app/src/main/java/com/wangzan101/mika/；C=core/src/main/kotlin/com/wangzan101/mika/core/；R=companions/relay/。行号均为固定基线，可 git show 检查。未复制凭据、私有地址、用户数据或完整危险实现。风险是静态发现的设计差距，而非已发生泄漏、越权或真实故障。

## 1. 真实调用链与新增迁移条目（接续 B01.1 MIG-01–22）
| ID | 已核实调用与边界 | 裁决/下一批 | 验收 |
|---|---|---|---|
| MIG-23 常规任务执行 | A/task/TaskRun.kt:807–829 装配模型/手机/Gate/工具/Agent；RunToolStage.kt:130–131,273–275 给主及子 tools 安装 sensitiveGate、manualControl；C/action/ActionExecutor.kt:262–420 执行前检查，C/tool/ToolDispatcher.kt:221–342 最终执行；ActionPass 限 core 构造 | 保留现有集中执行，B03/B05 补不可选的可信执行许可；不能把 nullable gate 或普通确认当永久安全边界 | B01–B10/G01–G03/G09 |
| MIG-24 组合、只读与外围工具 | C/tool/ToolDispatcher.kt:221–226 executeRead 根据声明与参数判只读；252–260 manualControl 可空，offScreen/composite 不取屏幕锁；262–273 注册但未展示的工具仍可能执行。C/action/ActionExecutor.kt:309–324 分类仅部分屏幕写路径 | B03 统一能力注册与真实执行授权，复审 readOnly、offScreen、composite、脚本子步、插件、MCP、shell；不信模型提供的风险声明；默认拒绝未知 | G01–G03/G10 |
| MIG-25 MCP/远程控制 | C/mcp/McpServer.kt:37–67 会话另建 ActionExecutor，gate={}、每会话 Mutex；C/remote/RemoteAccess.kt:33–60 Bearer 检查；RemoteEndpoints.kt:37–44 owner scope。A/mcp/McpRuntime.kt:72 装配控制 API；A/supervise/AndroidRemoteControlPort.kt:57–70/228–356 有恢复、审批及设置入口 | B03/B05/B07，检查真实暴露路径与角色；独立会话不等于全设备仲裁，关闭未审控制/写操作；撤权后旧连接不得继续派发 | B01/B03/B05/I01–I06 |
| MIG-26 解锁与外部调度 | C/mcp/McpDeviceTools.kt:17–29 远程 unlock 调用；A/task/TaskUnlockPolicy.kt:18–23 Trigger 不授权但 UI/MCP/特定渠道存在授权；RunPhoneStage.kt:342–392 可装配 unlockLocal/unlock；TaskGate.kt:133–143 可调用 unattendedUnlock。ExternalSchedule.kt:35–78,90–96 外部广播调度且有开关/限流；Manifest 末尾 exported receiver | B03/B11/B22 关闭自主解锁，不采集锁屏秘密；外部 schedule 明确受认证与用户同意的入口，核对 caller/重放、默认禁用未证路径；息屏能力与安全锁分离 | A01/A02/B09/F01–F10/G09 |
| MIG-27 用户接管与停止 | A/task/TaskRun.kt:122–199 运行级 manualControl、人工输入调用 port；TaskRun.kt:365–378 cancel/resume；A/supervise/AndroidRemoteControlPort.kt:233–251 运行暂停/恢复，未找到运行可 restart；253–287 cancel 带 CancellationBarrier 和明确未确认结果；A/task/MikaPauseControl.kt:93–144 全局暂停/恢复 | B05/B06 保留现有取消屏障，但统一设备 epoch/明确用户恢复授权；区分本地人类输入与 AI/远程模拟输入，不让后者借接管逃逸；STOP 不可自动重启 | B01–B10/D03/D08 |
| MIG-28 受限云端手机执行 | A/cloud/MikaCloudRuntime.kt:191–216 submitIntent→CloudApi.dispatchIntent；332–352 canClaim/takeNext→claim；A/task/TaskRunCloud.kt:49–94 prepare 装配 CloudRunGuard、目标打开；C/cloud/CloudRunGuard.kt:61–86/87–174 有工具/包/页面限制与人工后重观，不直接原调用；A/cap/phone/a11y/CloudPhoneScreen.kt:106–178/285–390 受控窗口及动作 | B03/B12/B13 优先复用 v83 scoped 低风险子集；所有 preflight/恢复/打开应用及动作都需同一许可；通用动作、旧分支和受限路径不能互换权限 | C01–C10/G01–G03/H01–H04 |
| MIG-29 感知与隐私 | C/safety/gate/SensitiveActionGate.kt:99–133 屏幕签名/凭据/付款判别；SensitiveFrameRedaction.kt:15–44 遮盖区域；A/task/ApprovalFrameCapture.kt:18–34 前后态与脱敏；A/cap/phone/a11y/CloudPhoneScreen.kt:216–218 区分原图与外部模型抓取；A/task/RunVision.kt:24–42 另有本地任务视觉路径 | B04 复用局部防护但建立跨全通道 SECRET_PRESENT/未知页先停；禁止以树中没匹配词作为通用安全证明；图像、树、OCR、语音、日志等分别证明 | G04/G07/G10/K10 |
| MIG-30 运行记录与数据出口 | A/record/RunUploader.kt:31–89 保留记录/事件文本脱敏后入队、上传；C/cloud/CloudApi.kt:144–153/221–257 有 run/feedback/step 与认证请求；R/control_api.go:189–195→telemetry_ingress.go:95–146 先限长并 scrubUpload→run_uploads.go:32–61 INSERT OR IGNORE | B04/B07/B18，客户端最小数据及来源/同意先验证，服务端校验第二层；同键不同内容不能默认为成功，账户切换时归属不可变；证明截图/其他日志出口覆盖 | D05/D06/G07/I04/I05/I09/K06/K10 |
| MIG-31 云端控制入口 | R/gateway.go:170–246/424–543 WebSocket代理、限长、dispatch probe；R/control_api.go:146–215/249–265 身份角色/每路径限流/设备及管理员路由；control_tasks.go:268–345 claim、346–394 state CAS；control_step.go:485–618 step reserve | B02/B07/B08/B10 分离旧透传和 control plane 身份，统一 task_revision/lease_epoch/service_epoch/seq，所有状态/回执操作绑定 tenant 与设备；旧协议只读或拒绝新执行 | A06/A07/A10/B01/B04/D01–D10/I01–I06 |
| MIG-32 云端推理与停止 | R/control_step.go:319–425 reserve→缓存/模型/校验→持久响应；446–462 写 step 响应并检查当前 task status；C/cloud/CloudApi.kt:225–230 step 生成请求ID；A/cloud/MikaCloudRuntime.kt:228–238 本地停止与云端 cancel | B08/B14/B15 保留校验和缓存；跨网络迟到结果在最终手机派发处再校验代次，推理结果不得等同已执行；明确稳定 step ID/重试和预算语义 | B03/B04/B07/D04–D07/E01/E02/E07/E08 |
| MIG-33 学习与共享资源 | R/control_worker.go:32–55 每5秒优化/蒸馏/回滚检查；56–106 feedback选择与跨 package/version/error 聚类计数未带 tenant；211–352 candidate 人审 canary，不自动 active；R/golden_fast.go:16–30 默认关但可环境/设置开启；R/control_step.go:370 可走快栈 | B07/B10/B25/B26 现有学习 worker 降优先级、租户聚类隔离、撤销/运行时验证；当前产品硬关黄金快栈/公共自动晋升；不能仅靠默认配置保证；不启动权重训练 | H04–H10/I04/I09/K02/K07 |
| MIG-34 模型路由 | R/model_route.go:13–52 role/image/目标页选择 fast/planner/vision 与 recovery；R/control_step.go:319–425 上游调用 | B14/B15 复用 adapter，模型能力/共享故障域/合法额度/冷却/晚响应/固定验收；vision→fast 不保证有视觉能力，禁止不兼容候选接管 | E01–E10 |
| MIG-35 签名热更新 | A/MikaApp.kt:121–122 lazy manager/checkStartupHealth；A/hotupdate/HotUpdateKeys.kt；C/hotupdate/HotUpdate.kt:117–198 stage/confirmAndActivate | B26 验证真实 loader/activation 调用仍待追踪；目前确认 manager 接入，不宣称所有更新实际生效；生产信任根、原子 staging、显式验证、撤销水位、类型/字节限额为门禁；无远程任意代码 | A09/A10/L06/L07 |

## 2. 重点风险新增（不是漏洞利用报告）
- B01-R11 P0：ActionExecutor 的 sensitiveGate 可空，分类仅部分屏幕写，hardReason==null 仍可进入旧决策；ToolDispatcher 有非屏幕/组合例外及声明驱动 readOnly。常规主/子任务实际装配 gate，但 MCP 会话独立 gate={}，未证其他入口均安装同一硬策略。B03/B05 需要以可信 action descriptor 与拒绝默认值绑定所有执行端口、审批/用户接管不可提升 AI 权限。证据 MIG-23–25。反例测试：未知工具/组合子步/空策略/过期 permit 均不得派发。
- B01-R12 P0：旧解锁路径为实际代码能力而非仅 README，系统级自动解锁与永久安全要求不相容；外部调度是 exported 入口，已有设置限流但本轮未完整证明 caller 权限。B03/B11/B22 移除自动解锁可达性、外部调度权限与持久 occurrence；受控模拟测试，不运行真实锁屏秘密。证据 MIG-26。
- B01-R13 P0：远程 resumeTask 可重启停止的运行，当前没有证明其区分显式 STOP 与可恢复故障；全局 resume/工具设置也有远程入口。B05/B07 限制控制角色，STOPPED 永不自动复活；取消 ACK 现有较好，保留并补代次。证据 MIG-25/27。
- B01-R14 P0：局部红线判别与脱敏并非全通道秘密生命周期；RunUploader 文本脱敏不能代替发送许可。云端 telemetry 实际在解析阶段 scrubUpload，纠正“只入库后脱敏”的潜在误判；但进入云端才过滤不能代替客户端判定。重复 run upload 使用 INSERT OR IGNORE，未证明不同内容冲突；B04/B07/B08/B18 绑定隐私代次、tenant/设备、内容散列与删除。证据 MIG-29/30。
- B01-R15 P0：旧 gateway 与 control API 都存在；claim 以 device_id/request_id/status 和能力检查为主，未见独立有效期/lease epoch；reserveStep 读 task_id/device_id，后续 status 检查不等于不可变任务 revision/推理 epoch。B02/B07/B08/B15 云端与手机双端 fence，迟到数据不能授权派发。证据 MIG-31/32。
- B01-R16 P0：学习聚类计数未见 tenant 限定；不能据此宣称泄漏，但多租户统计/候选血缘未证；goldenFastEnabled 默认关却可配置开启，与本期永久关闭要求冲突。B07/B10/B25/B26 关闭不安全旧路径、默认隔离及撤销。证据 MIG-33。
- B01-R17 P1（上线前 P0 门禁）：角色选择和备用模型名不证明能力/故障域/额度；视觉候选不得静默退为文本，学习循环不得抢占控制资源。B10/B14/B15/B17。证据 MIG-33/34。
- B01-R18 P0 发布门禁：热更新 manager 已装配并检查启动健康，但完整 payload→激活→加载入口未证；已有 B01-R07 的信任根/回滚问题保持开放，不能声称已完全审过。B26 补真实调用链及拒绝测试。证据 MIG-35。

## 3. B02 必须产出的 ICD 草案约束（不在本批冻结）
| 领域 | 最小契约输入 | 失败出口/边界 |
|---|---|---|
| 认证与租户 | 认证上下文派生 tenant_id、device_id、actor_kind、grant_revision；device token 与 owner/browser/CLI 不共享隐式权限；对象复合键 | 无权/撤销/旧协议拒绝，不默认 global |
| 任务与控制 | task_id、task_revision、service_epoch、lease_epoch、boot_id、单调有效期、命令ID、明确用户恢复来源；STOP_REQUESTED/FENCED/CONFIRMED、WAIT_*、UNKNOWN | 断网只保留有效租约内的已授权边界（控制通道断不领新动作），到期停止；已在途事实对账，不能承诺撤回 |
| 观察与动作 | observation_id、window/package、geometry_revision、privacy_epoch、risk/allowlisted capability、policy_revision、action_id、预期结果、证据；模型只能提议 | 未知/敏感/过期/不唯一/身份冲突拒绝；发前持久意向，可能已派发则 UNKNOWN |
| 推理 | inference_epoch、step_id、request_hash、固定验收条件、能力集合、预算/故障域；上游上下文是受限数据不是授权 | 迟到/不兼容/429 等分类，全部不可用 WAIT_MODEL |
| 事件/学习 | event_id、seq、content_hash、租户/任务/来源/隐私同意、ACK 连续游标；candidate lineage、revocation watermark | 同键不同内容冲突；公共自动晋升/黄金快栈关闭，撤销不可回滚 |
| 升级/能力 | protocol min/max、mandatory capability、required_capabilities、wake_mode、签名/版本与安全代次、APK 与受限配置分别定义 | 不支持的安全字段拒绝执行，锁屏/捕获需 WAIT_UNLOCK/WAIT_CAPTURE_CONSENT 或 BLOCKED_PLATFORM |
B02 须给出字段类型、范围、稳定幂等键、责任方、状态转移与错误码、可序列化 fixture 和对应 QA；上表不是最终接口，也不预设所有现有调用可兼容。设计先冻结最小不变量，实施批次逐个验证，任何未审入口保持禁用。

## 4. 云端代码开发与部署交接
云端代码实际位于 companions/relay/（Go、SQLite schema/migrations、控制 API、推理/知识 worker），不是仅 Android。按 B02 ICD → B07 身份/隔离 → B08 事务/租约/停止 → B10 通道/资源 → B14/B15 模型与上下文 → B17/B18 容量恢复 → B25/B26 知识/热更新推进。每个云端代码批次随原子提交附带：Go 文件/SQL 迁移、向后兼容矩阵、精确构建和隔离测试命令、资源与磁盘预算、配置键名/默认值（无秘密）、迁移预检/备份/回退/健康检查、待验证真实环境项。部署 AI 只使用已审核固定 SHA，需单独由用户授权上线；不得触碰生产 Caddy/443/Funnel、现网库或扩大授权。若确有不兼容，维护窗口与回退由用户/部署方确认，不以回退恢复被撤销状态。
现阶段无 VPS 访问/实际部署、无法验证真实配置、签名、额度、容量；未进行任何 Go/Kotlin 测试、ADB 或发布。仅静态源码证据，风险尚未修复。

## 5. 批次裁决及剩余缺口
B01.2 AUDIT_RECORDED：上述13项迁移补充、8项新增风险与 B02 输入完成登记，目录全枚举沿用 B01.1；部分入口仅采样，未证明穷尽。特别是语音/通话/插件/沙箱全部真实入口、全部感知/导出路径、热更新 loader、旧数据 schema、完整 SBOM、APK签名与构建来源，以及附录E全文仍未核验。B01 静态准备子批完成，整体验收仍 OPEN/BLOCKED；不能宣称全量安全审计完成。B02 可继续做隔离契约设计，不启用任何新权限/执行路径；遇到未审具体入口时在所属批次先查调用链再实现。QA-A08/A10/L10 与其他120项正式验收仍未运行。下次 B02.1：确定权威状态、协议版本与核心身份/租约/任务修订/STOP/UNKNOWN 状态契约及最小测试 fixture，先文档与纯类型，不动生产。
