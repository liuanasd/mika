# B03.2b — 旧锁屏数据与设置入口收紧
日期：2026-12-11。父提交 89b1d2cb8bca0fe1a4d24feebafbd0817d0840f1。候选代码，不发布、不部署。承接 LEGACY_ENTRY_HARDENING.md。
## 实现
- DeviceAccessSettings 初始化不再读/decrypt 原文件，完全取消写入和自动凭据访问；保留旧 API 签名但 setCredential、启用本机解锁、旧 clearCredential 拒绝，credential 返回 null，尝试保留函数不授权。旧数据仅检查已知文件存在/无法确认存在性，不读文件正文。不迁移至普通账号 Vault。
- 新的本地确认流程只调用 clearLegacyCredential，对 device-access.bin 与 device-access.bin.tmp 两个已知名称执行非递归删除；拒绝目录，不遍历路径，失败后刷新存在性标记。没有在本次开发中对真实用户数据进行删除。用户确认后删除文件不等于物理安全擦除，不宣称已删除旧备份/密钥/闪存残留；这些归 B04/B18/B23。
- 为避免从旧授权或磁盘写入失败中复活许可，独立远程 wake 暂采用当前应用进程内显式开关，默认关闭，重启失效。不再持久化旧开关。此为保守兼容调整，后续 B07/B11 评估经验证的独立长效授权；不能恢复自动解锁。wake 派发前再读权限，但仍不是最终原子派发围栏（B05）。
- DeviceAccess 普通状态/wake 不再访问 credentialConfigured/attemptBlocked。DeviceAccessJson 兼容旧字段 enabled、credential_configured、attempt_blocked 恒 false，unlock_enabled 恒 false；wake_enabled 表示独立亮屏权限。旧客户端可能将其视为 disabled，安全拒绝而非误认自动解锁可用；新客户端采用 wake_enabled。去除 stored_kind/detected_kind/keyguard_diagnostics/旧凭据不匹配消息。
- 设置页关闭锁屏凭据编辑和自动解锁开关，仅显示手动解锁、独立远程亮屏、可确认的旧数据清理。复用现有 Compose 样式和 focus key；新增中英文资源，其他语种使用默认英文新文案。搜索入口名称同步。其他旧文案及调用者未穷尽，旧文案不会授予解锁权限。无新增权限。
## 验证
真实源码 DeviceAccess.kt / DeviceAccessSettings.kt Git blob 分别 f97f547a82e5f0cc5210468d31ec010bbdd8629a / fd8a33a96c8418479ac6aac829316e427512ae3b。本地 Kotlin 1.9.0/JRE21，真实协程 core，KeyCipher 接口替身，合成临时文件、虚拟 DeviceAccessStore/Port；23项检查通过，实际输出 B03.2b: 23 isolated checks PASS。涵盖不调用加解密、旧文件保留、禁止旧 API、进程重建失权、显式清理只触及已知文件、幂等/目录拒绝、状态/wake不读旧元数据、唤醒前撤权拒绝。仅这两份业务源已独立编译；未运行完整仓库 JUnit。更新 DeviceAccessSettingsTest、DeviceAccessTest、DeviceAccessSectionTest；JSON/Compose/资源/搜索改动仅静态审查，完整 Gradle、真实 Android、MCP 及 helper ABI/版本 NOT_RUN。
建议后续真实环境定向测试（本轮未执行）：core DeviceAccessTest/McpDeviceToolsTest，app DeviceAccessSettingsTest，Android DeviceAccessSectionTest，assembleDebug；手动验证旧密文不自动读写、不重新保存、确认/取消清理、wake 权限在进程重启失效、旧 helper 替换及旧设备状态 API。不得用真实锁屏凭据或执行真实支付等禁止操作。
## 剩余
B03.2 安全入口候选已收紧但未完成整体验收。旧 helper 未现场验证，通用执行/插件/旧渠道及系统端口仍待统一可信门禁，旧文案/调用者未穷尽，旧备份/密钥/导出清理待 B04/B18/B23；真实迁移和 Android 构建继续阻塞发布。下一 B03.3：可信工具绑定、精确参数、Prompt Compiler 信任域，逐入口强制安全策略。B14 MODEL_GATEWAY_REQUIREMENTS.md 保留。无生产网络、APK、VPS、Go 业务或 CI 修改。回退只用于隔离开发，不恢复旧自动解锁能力。
