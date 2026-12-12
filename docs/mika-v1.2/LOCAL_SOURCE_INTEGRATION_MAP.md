# Mika 本地源码接线图：M1–M5 尚缺什么

**静态截面 `2d4f3b005bc83f8b47d3b2810d30269f173f81fb`，不是发布清单。** 只核对该树，未带入并行分支、历史真机结论或旧包成绩。下文“已接”仅表示既有业务入口含实际实现；“只拒绝”表示即使输入匹配也无执行许可；“待接”包括尚缺可信输入、消费点或独立证据。不能由此断言当前手机或生产进程运行了该树。

以[总规 §6](MIKA_END_TO_END_REDESIGN.md)的全局里程碑为序（非 Cloud-M 编号），批次依赖与 QA 见[实施计划 §3](IMPLEMENTATION_PLAN.md)。目录缩写：`A` = `app/src/main/java/com/wangzan101/mika`，`K` = `core/src/main/kotlin/com/wangzan101/mika/core`，`R` = `companions/relay`；行号固定于上列 SHA。

## 能到达的旧链路与不能放行的新链路

| 证据点 | 这棵树实际提供什么 | 不得据此认定 |
|---|---|---|
| 已接：`R/control_tasks.go:287,593` → `A/task/TaskRun.kt:767`、`A/cloud/MikaCloudRuntime.kt:369–439` → `A/task/RunPhoneStage.kt:89` | 旧领单、状态读取、接受、执行及反馈绑定；执行阶段检查停止标记与当前领取身份 | 全部旧入口已迁移到 v2、已有独占设备租约或每次原生操作均可撤回 |
| 已接：`A/cloud/MikaCloudRuntime.kt:326`、`K/cloud/CloudApi.kt:231,249`、`R/control_tasks.go:399–406`、`R/control_feedback.go:397` | 本机停止标记与云端取消是两件事；此版客户端 `cancelTask` 仅检查任务 ID 与 `CANCELLED`，服务端旧取消回执限定 `RELAY_TASK_ONLY / UNVERIFIED / UNKNOWN` | 云端取消 ≠ 手机围栏已落盘 ≠ 在途动作未生效。另见[取消回执](P0_RELAY_CANCEL_RECEIPT.md) |
| 只拒绝：`K/controlcontract/SafetyPolicy.kt:74` → `ClosedExecutionGate.kt:10`；`A/task/ClosedJournalArbiter.kt:71–72` | `MATCH_ONLY → NOT_WIRED`；仲裁器最宽结果仍是 `DENY_NOT_WIRED` | 不能删除拒绝分支来“接通”。`R/internal/controlcontract/` 的协议定义也不是已认证的运行入口 |
| 待接：`A/task/LocalActionJournal.kt:83,111,123,220–223` | 有派发前记录、围栏后归类、对账、建库/重开原语；此截面未找到业务启动点调用 `LocalActionJournal.provision/open` | 单独的 SQLite 类不是上线账本；还缺可信外部水位、唯一恢复所有者、独立验真和旧路径封闭 |
| 已有分流：`R/run_uploads.go:109` 对比 `R/general_flywheel.go:270`、`R/general_entry.go:160`、`R/flywheel_hints.go:13,295,451` | 旧 `local_run` 待处理项转 `ineligible`，不等于禁用绑定任务反馈；入口建议与页面建议有共享 800 字符预算 | 有建议查询不等于实际命中、证明提速或具备版本撤销和运行时校验；不能据此晋升 |

## 集成缺口与放行条件

前置 B00–B02：对齐源码、遗留功能及应用制品来源，补 SBOM/许可、签名迁移与[端云契约](CONTROL_ICD_V2.md)兼容表。历史 APK 版号不能证明与本次源码对应。下列阶段均未整体验收。

| 阶段 | 必须在实际入口闭合的剩余工作 | 最小可核证出口 |
|---|---|---|
| M1 · B03.3c–B06 | UI、通知、MCP、恢复、重放共用唯一原生仲裁；采集前本地隐私判定覆盖树、图、OCR、录屏、缓存、日志、网络和学习；追加/改目标/禁令/撤权/STOP 使旧版本与租约失效，先记账再派发 | 对应同一设备、任务代次、画面和动作；敏感或不明即停，财产操作永拒；中断后 `UNKNOWN` 只读对账、不得再派。QA-B、D、G |
| M2 · B07–B15 | 从认证主体贯穿租户、解绑、缓存及队列；持久化命令游标/幂等 ACK；`A/about/ApkIntegrity.kt` 校验接入在途对账及用户确认安装。隔离控制/视觉/学习，协商 OEM 能力、稳定唯一控件和后验；`R/model_route.go:13` 角色选择补[真实能力与故障域](B14_CAPABILITY_PROJECTION.md)、退避及迟到响应淘汰 | 一机一任务，真实设置页只读同对象 E2 验真，外部业务成功须 E3；租户错配或能力缺失关闭路径。短暂在线、手势回调和模型自报不能签收。QA-A、C、D、E、H、I、K、L |
| M3 · B16–B24 | `A/task/FileRunStateStore.kt:51` 存运行记录不替代 Episode/Checkpoint 恢复；补调度配额、恢复/删除传播、四导航及 Island/通知控制、锁屏和定时去重、会话同意与本地 Vault。凭据仅受限引用，可信填充不成立则人工登录 | 先具备 M1 控制与 M2 证据；30 分钟、2 小时、4 小时独立取证，8 小时另批。竖屏、无工作流 UI；无绕锁或 ADB 代操作。QA-D、F、G、I、J、K、L |
| M4 · B25–B27 | 区分任务成功与可学习性；首次复用同时交付租户/意图、包版本/页面变体、实时前后验、冲突裁决、过期/撤销墓碑与缓存失效；签名配置不得放宽本地禁令，回滚不能复活撤销项 | 入口与末页命中分记；真实同模型配对对照、实际更新和同版异布局各自取证；新产物仅 `candidate`，禁止自动晋升，黄金快栈关闭。QA-H、I、L 及 B27 联合签收 |
| M5 · 冻结与签收 | 全需求追踪、独立 Codex 全仓审查、整改复审、最终构建、授权真机及线上验收各自留据 | 固定最终 SHA、制品与回执一一对应；无真实证据或安全否决未解除即 NO-GO，发布另批 |

## 下一轮可并行、不可互相代签的补丁边界

以下是**建议分工**，不是已经开始的任务。先在本地合并本轮实际改动并重查文件归属；共同字段沿用 ICD，改契约只交集成负责人裁决。各组只写下列独占区域，跨区引用与接线由集成负责人最后处理。

1. **设备控制**：`A/cloud/MikaCloudRuntime.kt`、`A/task/TaskService.kt`。输出不可回退的停止/修订代次与本机回执；云端失联时仍本机先停。
2. **隐私与感知**：`A/cap/phone/a11y/CloudPhoneScreen.kt`、`A/task/ApprovalFrameCapture.kt`。采集前决定可用通道，页面切换即废弃旧引用；不可判定不产出内容。
3. **账本恢复**：`A/task/LocalActionJournal.kt`、`A/task/ClosedJournalArbiter.kt`。验证独占恢复和外部水位，保留未决阻断；不得自行加执行回调。
4. **云端权威**：`R/control_tasks.go`、`R/control_feedback.go` 及独立控制存储文件。事务内绑定租户、修订、租约、幂等回执；旧取消与设备 ACK 分列。
5. **集成负责人独占**：`A/task/TaskRun.kt`、`A/task/RunPhoneStage.kt`、`K/controlcontract/`、`R/internal/controlcontract/` 及公共迁移注册点。逐入口核对最后一次原生调用，缺一路可信事实就保持闭锁；不得在旧入口与新入口同时保留派发权。

## 构建与审查交接

- 本地合并先记录干净源码 SHA、差异范围与敏感扫描；`git merge-base --is-ancestor e18164b4 HEAD` 只有退出码 `1` 符合要求，查不到对象不是通过。开发编译仅为构建证据；同一工作区不可并发启动多个 Gradle。不得把历史产物或本表当本批构建回执。
- 功能收齐后按[移交 §8](BUILD_DEPLOY_AI_HANDOFF.md)用 Codex 对固定源码全仓分域审查，记录范围、排除项、发现与修复 SHA；复审受影响域后锁定最终 SHA，集中完整构建，登记 APK/Relay 摘要、签名与来源。全量完成前不推送，不改生产。Relay 保持 64 MiB 硬限、44 MiB 软限，仅用既有云端反代。
- 按[最终签收](FINAL_EVIDENCE_SIGNOFF.md)分别保留 [120 项原 QA](QA_BASELINE.md)、[25 项 E-v2](APPENDIX_E_V2_QA.md)及新增负例。本表未执行现场测试，不更新任何结果。后续须获授权，用真实设备、线上服务与 Mika 自身动作链；真实 429、CAPTCHA、第三方布局变化等无当次证据不判通过。
