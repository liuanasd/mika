# B14 补充需求：反代模型动态接入与管理 API
状态：REQUIREMENT_RECORDED / NOT_IMPLEMENTED。2026-12-11，用户要求反代 AI 经常增删，后续交付接口。此文件为 B14 设计输入，不改 B03.2 顺序，不实施或部署。
实际基线：companions/relay/control_step.go newStepUpstream 当前采用单一 url/key（MIKA_MODEL_ENDPOINT 可覆盖），model_route.go selectCloudModel 按 fast/planner/vision 角色与 recovery 选择模型名；不等于已实现多供应商动态注册。control_api.go 有原管理鉴权入口，但未证实存在下列模型管理接口。

## 1. 逻辑架构
手机仅接 Mika 云端；Go Relay 内部逻辑 Model Gateway/Registry/Router，复用已授权 VPS 与已有反代，无新增服务/端口/付费资源。模型接入可增删、暂停、测试、换密钥、调整优先级、能力和故障域；不修改源码、不重启 Relay、不重编译 APK。首期优先 OpenAI-compatible HTTP adapter；其他协议单独适配。免费仅为产品目标，尊重上游合法额度、限流及服务条款，不承诺无限使用或绕过限制。

## 2. 候选管理接口（未注册）
所有路径暂定 /api/v2/admin，复用同一可信管理入口，须经 B07/B08 身份权限与 B14 接口审核；owner/model-admin 专用，普通手机用户和工作AI不可操作。
- GET /providers：仅返回非秘密配置、状态、revision。
- POST /providers：注册草稿，endpoint、adapter、display_name、secret_ref；不自动启用。
- PATCH /providers/{id}：修改配置（If-Match revision/CAS）；能力未经探测不得默认声明。
- POST /providers/{id}/test：有限成本、合成数据探测连通性、认证和模型能力。
- POST /providers/{id}/enable、/disable：启用需能力验证；停用立即禁止新增请求；在途按策略完成或取消并拒绝晚响应，保护 UNKNOWN 事实。
- DELETE /providers/{id}：先停用、排空或明确取消，移除配置/密钥引用；保留必要非秘密审计墓碑，不强删历史任务证据。
- GET/POST /models、PATCH/DELETE /models/{id}：同一供应商可有多个模型；model_id、role、capabilities、priority、quota/budget、failure_domain 等；能力/配置修改需重验。
- POST /providers/{id}/rotate-secret：专用只写密钥更新；真实值通过经认证的私密管理路径写入服务端安全存储，普通查询不回显。具体输入方式及密钥存储待 B07/B14 审核。
- GET /model-pool/health：健康、冷却、可用性及合法配额状态；不显示秘密、原始用户上下文或内部异常。
提供 API JSON 示例、curl（占位符）、错误码、OpenAPI/接口说明及简约管理页面（复用既有管理入口，不新建公开端口），由用户另安排部署 AI。

## 3. 安全、并发与恢复
独立管理权限、强认证、CSRF（如浏览器）、限流、审计、请求幂等与 CAS revision；配置通过事务持久化，校验后原子替换路由快照，重启恢复。未知/失效安全配置默认不接入，不允许模型输出、网页、知识、热更新或普通用户管理供应商。密钥仅服务端保管，不入 APK、Git、日志、普通导出或 AI 上下文；只展示 masked 状态。URL 受控白名单、TLS 校验、禁跟随重定向、防 SSRF/DNS 重绑定，既有本机反代需独立明确授权目标而非全面允许内网；不能借测试接口扫描网络。探测不用真实用户内容。
能力不匹配不切换，视觉任务必须保持视觉能力；401/403 停用待人工，429 遵守 Retry-After/共享额度、5xx 有界退避和熔断；全部不可用 WAIT_MODEL。停用/删除/换密钥后旧配置代次不授权新请求，旧推理回执必须经过 inference_epoch、任务修订、租约、停止、权限与隐私围栏。模型响应不等于执行授权，未知外部动作必须先对账。上游故障切换不得绕安全拒绝或服务限制。区分配置回退和外部副作用，撤销不复活。原生产 Caddy/443/Funnel 不改。

## 4. 验收与交付
B14 与 B07/B08/B10/B15/B17 联合：动态添加/禁用/删除/换密钥、并发编辑冲突、旧请求迟到、重启恢复、凭据不泄露、能力/共享故障域/429/全部不可用、SSRF 拒绝与合法本地反代特例、资源有界、低权限拒绝。交付固定 SHA、接口规范、配置迁移、测试证据及部署/回退说明。所有本文件接口为候选，尚不可调用；无现网验证。
