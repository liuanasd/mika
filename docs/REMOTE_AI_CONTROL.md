# Mika 远程 AI 完整控制与监督系统文档

## 1. 架构与模块说明

系统采用「手机端真实业务宿主 + VPS 无敏感落盘 HTTPS 网关 + 网页端远程 AI 控制台」的三层结构：

1. **核心领域与安全控制层（`:core`）**
   - `SupervisionModels.kt` / `SupervisionStore.kt` / `SupervisionTracker.kt` / `SupervisionApi.kt`：单任务可撤销隔离令牌（仅存 SHA-256 哈希）、`received -> joined -> acted` 三态指导追踪、`received -> acted` 执行证据关联、防越权。
   - `ControlLifecycle.kt`：
     - `TaskKind` & `SupervisionStrategy`：支持 11 类任务类型识别与证据驱动策略切换（记录版本与切换原因）。
     - `ControlEventBus`：覆盖 `TASK_CREATED`、`TOOL_FAILED`、`REPEATED_FAILURE`、`READY_TO_FINISH`、`ACCEPTANCE_PASSED` 等结构化事件，内置连续同类错误合并与 `since_seq` 增量游标（减少监督端 Token 消耗）。
     - `CheckpointManager`：安全暂停检查点保存与有限重试（同一根因连续失败 3 次自动熔断，禁止在旧实例未停稳前重复拉起）。
     - `AcceptanceEngine`：验收拦截器（`PASS` / `FAIL` / `UNVERIFIED`），缺少真实工具执行证据时拒绝由 `unverified` 自动转为 `pass`。
     - `PromptGuard`：对所有导出给监督端/网关的证据和摘要统一脱敏并过滤注入文本。
   - `RemoteControlApi.kt`：暴露 `/api/v1/control/...` 统一控制接口，与 `RemoteEndpoints` 共用手机端令牌鉴权。

2. **Android 端执行与极简设置入口（`:app`）**
   - `AndroidRemoteControlPort.kt`：直接复用 `TaskService`、`ConversationStore`、`ProviderStore`、`MikaPauseControl`、`SelfConfigImpl`、`AndroidSupervisionPort`，实现：
     - 查看总览、增量事件、全部对话与运行中任务；
     - 创建对话、指定已配置模型并启动工作 AI；
     - 切换全局默认模型或对话模型（绝不读取/暴露 API Key 与 Root）；
     - 实时注入纠偏指导、安全暂停、从检查点续跑、停止、有限重启、回答提问及全局暂停/恢复。
   - `McpRuntime.kt` / `RemoteControlSection.kt` / `McpScreen.kt` / `SettingsScreen.kt`：
     - 在设置首页提供「远程 AI 控制」入口；
     - 默认预填网关地址 `https://api.152.32.201.122.sslip.io:8091`，已配对设备仅需单开关切换，一键复制无密钥的 Dot 连接说明，随时一键撤销外部授权并重置令牌。

3. **VPS HTTPS 网关与控制台（`companions/relay/`）**
   - `gateway.go` / `supervise.go` / `web/supervise.html` / `web/supervise.js` / `web/console.css`：
     - `GET /supervise/connectivity`：最小纯 HTML 连通性自检入口（实时随机验证编号、请求编号、UTC 时间、版本、健康状态，无敏感信息）。
     - `/supervise`：AI 与人类均易操作的标准 HTML 完整控制台；同时兼容完整控制令牌（`mode=full`）与单任务隔离令牌（`mode=scoped`）；网关内存维护最长 7 天空闲 / 14 天上限的 `HttpOnly; Secure; SameSite=Strict` 会话，手机短时断线自动恢复，手机关闭开关或重置令牌则返回 `401` 并立即清除网关会话。

---

## 2. 安全审查摘要

- **凭据最小暴露**：明文令牌不进入 URL、浏览器 `localStorage`、GitHub 仓库、连接说明提示词与普通日志；`SupervisionStore` 与 `relay.json` 仅存 SHA-256 哈希。
- **跨站与请求边界**：手机端 `/api/v1/supervise/*` 与 `/api/v1/control/*` 拒绝浏览器直接带 `Origin`；网关对所有 `POST` 校验同源 `Origin`，转发至手机隧道前剥离 `Cookie` 与 `Origin`。
- **高危边界保留**：不开放 Android Root、系统密码、明文 API Key，不跳过付款/重要删除确认，不支持未授权静默重启。
- **注入防护**：不可信屏幕/网页/工具摘要经 `PromptGuard` 与 `Redactor` 处理；任何网页文本不具备控制面执行权限。

---

## 3. VPS 部署现状与回滚方式

- **部署地址**：`152.32.201.122`（CentOS Stream 9 `x86_64`，Caddy `v2.11.9`）
- **HTTPS 入口**（复用既有端口 `8091` 与 Let's Encrypt 证书，未新增公网端口）：
  - 连通性探测：`https://api.152.32.201.122.sslip.io:8091/supervise/connectivity`
  - 远程控制台：`https://api.152.32.201.122.sslip.io:8091/supervise`
- **服务与备份**：
  - 二进制：`/opt/mika-relay/mika-relay`（系统服务 `mika-relay.service`，仅监听 `127.0.0.1:18787`）
  - 备份：`/etc/caddy/Caddyfile.bak-20261208-supervise`、`/opt/mika-relay/mika-relay.bak-p0`
- **一键回滚命令**：
  ```bash
  cp -a /etc/caddy/Caddyfile.bak-20261208-supervise /etc/caddy/Caddyfile && caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile && systemctl reload caddy
  systemctl disable --now mika-relay.service
  ```

---

## 4. 额度优化与日常使用说明

1. 正常推进默认由程序侧合并同类错误并维护 `since_seq` 游标与 `state_version`，避免外部 AI 反复拉全量历史；
2. 明确约束 Dot 不委派 ChatGPT Work、Codex 或 Excel，仅按需触发增量刷新与纠偏；
3. 当前网页状态更新为轮询拉取模式（`pull_on_page`），不依赖虚构外部 Webhook 主动唤醒 Dot。
