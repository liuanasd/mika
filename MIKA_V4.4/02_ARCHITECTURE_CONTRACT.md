# 02. 通用智能体核心架构与学习闭环契约

## 1. 端云职责单一边界（禁止两套决策引擎）

- **Android 客户端（薄执行与精准感知层）**：
  - 屏幕感知（L1 无障碍树、L2 脱敏截屏、L3 离线 OCR 兜底）、副屏 `VirtualDisplay` 管理、应用签名与 `StableTargetIdentity` 本地绑定、S1/S2 硬件级停采与用户接管 UI、本地私密槽位 `{{slot:...}}` 末步替换、单画布/灵动岛/双边框/全局自适应帧率渲染、执行回执与崩溃账本落盘。
  - **禁止**在客户端实现业务流程状态机或按 App 写死的步骤脚本。
- **Go Relay 云端（唯一通用智能体决策大脑）**：
  - 统一目标模型、通用决策循环、跨会话生命周期管理、动态上下文构建与自适应 Token 预算、工具能力按需发现、多模态视觉坐标校验、联网搜索与独立多 AI 深度探索、私有经验检索与失败归因、设备互斥锁与不确定副作用对账。

## 2. 通用智能体核心 18 模块设计（映射到真实 Go Relay 文件）

| # | 核心模块 | 承载文件（`companions/relay/`） | 核心职责与约束 |
|---|---|---|---|
| 1 | 统一任务目标模型 | `plan_v2_session.go` (`planV2GoalTree`) | 结构化表示 `primary_goal`、子目标列表 `subgoals[]`（含 `target_count`/`verified_count`/`dedup_keys`）、不可撤销禁令 `prohibitions[]`、版本化 `revisions[]` |
| 2 | 通用决策循环 | `control_plan_v2.go`, `control_plan_v2_model.go` | 单步闭环：`接收观察 → 对账上步回执 → 检索经验/研究状态 → 构建上下文与预算 → 推理(含主备/视觉) → 动作安全校验 → 签发一次性票据 → SSE 流式回传` |
| 3 | 任务状态机 | `control_tasks.go`, `control_plan_v2_store.go` | 严格区分 `control_tasks.status`（`QUEUED`/`RUNNING`/`PAUSED_FOR_HUMAN`/`FAILED`/`CANCELLED`/`VERIFIED_DONE`）与单步 `side_effect_state`（`NOT_ISSUED`/`NO_CHANGE`/`UNKNOWN`/`VERIFIED`） |
| 4 | 动态上下文构建器 | `plan_v2_context.go` (`planV2BuildRoutedContext`) | 按固定优先级装配：系统提示词 → 结构化目标与最新修订 → 已核实事实与未确定写 → 阶段摘要 → 研究结论 → 精选经验提示 → 当前帧控件/视觉描述 |
| 5 | 自适应 Token 预算器 | `plan_v2_context.go`, `plan_v2_gateway.go` | 依据当前路由模型上下文窗口动态裁剪：优先保目标/禁令/未确定写/当前帧，先裁剪旧历史帧与低分经验；四层预算分离（见第 3 节） |
| 6 | 工具能力注册与按需发现 | `plan_v2_context.go` (`planV2GrammarWithSyntax`) | 仅向模型暴露当前帧 `in.Capabilities` 与当前界面真实可行动作集合（例如无输入框不暴露 `input_text`，在主画布只暴露 `open_app/wait/observe/fail`） |
| 7 | 模型网关与主备切换 | `plan_v2_gateway.go`, `plan_v2_config.go` | 配置文件热加载（单步内锁定快照），按能力位（文本/视觉/结构化）路由；429 尊重 `Retry-After`，502/503/504/超时切独立备模型；鉴权/余额错误不伪装临时故障 |
| 8 | 视觉输入适配 | `plan_v33_vision.go` | L1 树优先；无树/自绘/WebView 直接走 L2 脱敏 JPEG（≤80 KiB），OCR 不再是前置条件；协商 `vision_region_v1` 允许模型输出归一化框+点；图片不可用时降级 L3 OCR |
| 9 | 结构化动作输出 | `control_plan_v2_model.go` (`parsePlanV2ActionForFrame`) | 严格 JSON 解析 + 1 次纠偏重投；禁止自由文本泄漏进执行层 |
| 10 | 执行回执 | `control_plan_v2_receipts.go` | `APPLIED` 仅证明动作下发，不证明业务结果；每步写入 `control_plan_v2_ledger` |
| 11 | 目标验证 | `control_plan_v2_receipts.go` (`confirmPlanV2`), `control_plan_v2_model.go` | `finish` 必须附带独立新帧的可读证据（L1 文本/状态读回或 L2 独立新帧二次视觉复核） |
| 12 | 任务修订 | `plan_v2_session.go`, `control_plan_v2.go` | `revision_note` 增量更新目标树、原子递增 `goal_revision_id`、作废旧票据与冲突待办、保留可复用已办结果 |
| 13 | 断点与跨会话恢复 | `plan_v2_session.go`, `control_plan_v2_checkpoint.go` | 推理会话达到 2048 步或 8 小时时，保存跨会话交接快照（`handoff_checkpoint`）并无缝创建续接会话，不终结仍可完成的用户任务 |
| 14 | 多 AI 探索 | `plan_v36_research.go`, `plan_v2_web.go` | 串行执行：A 拆解（≤2 问题）→ 独立模型 B（校验 `backend_id` 不同）反证/补证 → A 汇总；研究角色零手机操控权；单步预算耗尽落盘研究状态供下步续研 |
| 15 | 经验检索 | `trainer_recall.go`, `experience_v1.go` | 严格按 `package_name` + `rom_family` + `android_api` + `app_version` + `signing_digest` 隔离检索 `active`/`canary` 资产；仅作为路由/规划建议，永不变成硬编码脚本 |
| 16 | 失败归因 | `trainer_attribution.go` `[NEW]`, `companions/relay/ops/mika_teacher_cron.py` | 按结构化错误码与阶段指纹自动归因：`page_cycle`、`no_change`、`stale_rebind`、`vision_miss`、`model_timeout`、`protected_detour` |
| 17 | 重规划与循环检测 | `plan_v2_cycle.go` | 页面指纹忽略时钟/动画，纳入滚动位与新增证据；检测原地不动/`ABAB`/`ABCABC`，首次提示换路，重复无新证据熔断 |
| 18 | 真实终态判定 | `control_plan_v2_receipts.go`, `plan_v2_summary.go` | 区分 `VERIFIED_DONE`（全子目标核验）、`PARTIAL_DONE`、`PAUSED_FOR_HUMAN`、`CANCELLED`、`UNKNOWN`（含待核实写）、`FAILED` |

## 3. 五层独立生命周期与四层预算分离（修正 v4.3 缺陷 #6）

| 层级 | 生命周期与上限 | 到期行为 |
|---|---|---|
| **1. 用户任务 (`control_tasks`)** | 跨会话持久存在，直至达成 `VERIFIED_DONE` / 用户 `CANCELLED` / 不可恢复 `FAILED` | 永不因单次推理会话到 2048 步或 8 小时直接判失败 |
| **2. 推理会话 (`control_plan_v2_checkpoint`)** | 单会话护栏：2048 步 / 8 小时 / 32 次修订（保持现有 CHECK 约束防单表膨胀） | 触达护栏时自动执行 `session_rollover`：压缩阶段摘要与已核事实到 `control_plan_v2_handoff`，重置会话计数并续跑同一用户任务 |
| **3. 执行会话 (`control_devices` 占锁)** | 10 分钟 `RUNNING` 无有效新帧/回执自动收口；30 分钟 `PAUSED_FOR_HUMAN` 超时收口 | 仅收口设备占锁与待发票据，保留已核事实与不确定写标记 |
| **4. 单步预算 & 研究预算** | 单步总窗 `35s`（预留 `10s` 给最终决策）；每步最多 `3` 次物理模型调用；深探每步最多 `4` 次 HTTP（并发 `1`、单响应 `≤64 KiB`） | 单步研究预算用尽时保存 `research_state` 到任务上下文，返回 `observe`/`continue` 在下一步继续研究，不强行中断任务 |
| **5. 动作票据 (`planV2Pending`)** | 一次性消费，60 秒有效 | 消费后若丢回执标 `side_effect_state=UNKNOWN`，禁止重放 |

## 4. 私有持续学习与实际边界（修正 v4.3 缺陷 #7）

明确区分四类概念，禁止混为一谈：
1. **基础模型权重训练**：本轮**不做**（无 GPU、无付费微调、不部署本地大模型）。
2. **结构化经验提炼（VPS 本地确定性引擎，零数据外泄）**：由 `trainer_attribution.go` + `mika_teacher_cron.py` 对昨日 UTC 时间窗内真实脱敏轨迹按 `(package_name, rom_family, android_api, app_version, obstacle_type, transition_signature)` 聚类，提取可复用的**避障建议**（`knowledge`）、**路由偏好**（`strategies`）和**≥5 次独立验证的安全导航边**（`burst`）。
3. **每日审校与真实验证**：无可信私有 AI 时，由机主通过回环 `mika_teacher_review.py`（`mkrv_` 令牌）审校每日待审包（含证据计数、失败分布、旧版对照）；通过后进 `canary(60)`，须在新任务取得 **≥2 次不同设备/会话的真实合格回执**才自动晋升 `active`。
4. **效果评价与自动回滚**：成功 `+5`、可归因回归 `-25`、`<40` 自动降级并切回上一兼容 `active`（无上版则停用）；严重越权/误外发立即隔离。**所有原始轨迹、策略正文、审批记录永不发给外部第三方模型。**

## 5. 开源经验冷启动核验清单（9 大数据集真实审计）

以下基于 2026-12 实际核查结果，**严禁假设全部数据可直接商用或直接装入 1.7 GB VPS**：

| 数据集 | 真实来源 | 许可证核验 | 规模估算 | 可商用 / 风险 | 本轮导入策略 |
|---|---|---|---|---|---|
| **UI-Genie-Agent-16K** | `HanXiao1999/UI-Genie-Agent-16k` (HF) / `Euphoria16/UI-Genie` | **MIT** | ~16K 合成轨迹（含图） | 允许；合成轨迹需二次真实验证 | **优先白名单**：仅流式拉取 JSON/Parquet 文本元数据（跳过原始截图），清洗后作 `pending_review` 候选 |
| **UI-Genie-RM-517K** | `Euphoria16/UI-Genie` (HF) | MIT / Apache-2.0（以 HF 卡片为准，导入前脚本强校验） | ~517K 奖励样本（体积极大） | 允许但图像体量远超 VPS 磁盘 | **仅抽样文本**：严禁全量下载，仅按需流式抽取 ≤5,000 条失败归因文本元数据 |
| **AndroidControl** | Google Research (`gresearch/android_control` GCS) | **Apache 2.0** | 15,283 条演示（833 App，含无障碍树与动作 JSON） | 允许商用；高质量无障碍结构 | **优先白名单**：仅流式解析动作与高层目标文本字段，过滤原始截图与私人信息 |
| **GUI-Odyssey** | `hflqf88888/GUIOdyssey` (HF) / `OpenGVLab/GUI-Odyssey` | **CC BY 4.0** | 8,334 条跨 App 轨迹 | 允许（须署名） | **优先白名单**：流式提取跨 App 跳转模式文本摘要，标 `source=gui_odyssey` |
| **AutoDroid / DroidTask** | `MobileLLM/AutoDroid` (GitHub) | **MIT**（代码）/ 论文声明仅研究参考 | 158 个任务轨迹 | 代码 MIT，数据集卡片标注研究用途 | **仅用于离线基准评测与只读参考**，不混入生产默认策略 |
| **Android in the Wild (AITW)** | `gresearch/android-in-the-wild` (GCS) | **README 未明确声明许可证**（截至 2026-11 仍缺失） | 715,142 条（数 TB 级） | **许可不明 + 体积过大** | **默认禁止导入**；脚本遇到无明确白名单许可时自动拒绝 |
| **AGUVIS Stage2** | `xlangai/aguvis-stage2` (HF) | 聚合多源（含未统一商用条款的子集） | 1.3M 跨平台轨迹 | 子集许可复杂、体积过大 | **仅在显式指定已核许可子集且限额 ≤2,000 条文本时允许** |
| **Uni-GUI-OpenMobile** | UI-MOPD 论文引用（2,640 轨迹 / 25,904 步） | **未核实到公开可下载 HF 卡片与独立许可** | 2,640 轨迹 | **状态：BLOCKED（待核验真实公开 URL 与许可）** | 未核验前严禁脚本拉取，保持适配器预留 |
| **OpenMobile-Data-v2** | 未检索到公开官方仓库/HF 数据集卡片 | **未知** | 未知 | **状态：BLOCKED（待机主提供真实来源与许可）** | 未核验前严禁导入 |

**强制四层数据隔离**：`open_coldstart_raw`（仅文本流式缓存，不进在线库）→ `pending_review`（未验证冷启动候选，验证次数强制为 0）→ `canary`/`active`（经真实设备回执验证的经验）→ `cloud_distilled`（云端归纳知识）。**严禁将任何开源轨迹直接作为固定工作流执行。**
