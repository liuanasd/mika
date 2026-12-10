# 训练 AI 脏场景采样矩阵（P1）

本文只描述**通用**脏场景采样与训练边界，不包含任何具体业务（例如 BOSS）的完成标准或异常处理规则。业务规则必须等真机跑出轨迹后再蒸馏，禁止事先写死。

## 五类脏场景

| 场景 | 代号 | 采样意图 | 训练 AI 可产出 | 训练 AI 禁止 |
| --- | --- | --- | --- | --- |
| 冷启动 | `cold_start` | 进程/页面刚拉起、首屏未稳定 | 观察与等待类指令草稿 | 改门禁、改完成边界、自动晋升 |
| 无关子页 | `off_path_subpage` | 落入允许包内但非目标锚点的子页 | 返回/重定位类指令草稿 | 扩大 `allowed_packages`、改 scope |
| 滚动偏移 | `scroll_offset` | 目标控件在屏外或半可见 | 滚动/轻量观察指令草稿 | 改 checkpoint / completion_boundary |
| 弹窗干扰 | `popup_interference` | 通用弹层遮挡（非验证码/风控） | 关闭/返回重试类指令草稿 | 把验证码/登录/风控写成自动绕过 |
| 无数据页 | `empty_data_page` | 列表/详情无有效结构化节点 | 结束或上报「无数据」类指令草稿 | 伪造成功轨迹、自动晋升 golden |

## 硬边界（必须遵守）

1. **训练 AI 只允许起草指令草稿**（候选 hint / 轨迹描述），写入状态只能是 `candidate`。
2. **训练 AI 不得触碰门禁**：`completion_boundary`、`scope_boundary`、`:443`、旧 Caddy、Relay unknown-Host 400 等一律不动。
3. **训练 AI 不得晋升**：禁止把候选写成 `canary`/`active`；晋升只走人工审核工具。
4. **注入硬顶 800 runes**；异常 > 避坑 > 黄金轨迹；验证码 / 登录过期 / 风控必须 `NEED_HUMAN`。
5. **不要预置猜出来的业务规则**。本矩阵只提供场景标签与采样口径。

## 采样记录建议字段（候选）

- `scene`: 上述五个代号之一
- `workflow_id` / `app_package` / `page_anchor`
- `sanitized_ui_tree_ref`: 脱敏后的 UI 树快照引用（不含隐私原文）
- `draft_instruction`: 训练 AI 起草的指令（仍受 reviewedHint 约束）
- `status`: 固定 `candidate`

## 与 Watchdog / 编排的关系

- Watchdog 负责心跳与无障碍空树告警，不负责写业务规则。
- 父子编排与 `session_vars` 只提供通用槽位（`login_verify` / `clear_popup` / `main_collect`），不预置业务步骤内容。
