# 09. 原子发布、OTA 升级与分级回滚手册（v4.4）

## 1. 发布顺序铁律（零停机、先兼容后切换）
1. **先备份**：VPS 上对生产 SQLite 执行在线备份（`.backup`）并校验 `PRAGMA quick_check = ok`；记录当前运行 `mika-relay` 二进制与配置 SHA-256。
2. **先上向后兼容 Relay**：原子替换 `/mika-relay/bin/mika-relay.new` → `mv` → `systemctl restart mika-relay`；核验旧版已安装 APK 正常通信且 cgroup `MemoryPeak ≤ 64 MiB`。
3. **再发新 APK 候选**：
   - 上传至同一文件系统私有 staging 目录；
   - 校验包名、ABI、签名证书 SHA-256、`versionCode` 严格递增、文件字节数与小写 64 位 `sha256`；
   - 先落盘 APK 临时文件并 `mv` 至目标名，再落盘 `latest.json.tmp` 并 `mv` 替换 `latest.json`（同时保留 `.bak` 对）；
   - 双通道分别校验：Relay 动态目录（含 `filename`）与公网静态渠道（直接含 `apk_download_url`）；
   - 从手机实际入口重新 HTTP 拉取 `latest.json` 与 APK 并核对 SHA-256。
4. **资源/配置热更**：Ed25519 验签 + 路径白名单 + 写非活动槽（A/B）+ 启动健康检查通过才切换活动槽，失败自动回退上一槽。

## 2. 分级回滚预案
- **单提交代码问题**：`git revert <commit_sha>`，重走受保护 CI 产更高 `versionCode` 同签名包。
- **Relay 线上异常**：切回旧二进制备份并重启；**严禁用旧 `.db` 覆盖升级后已产生的新业务数据**（所有 M01–M05 均为纯增量迁移，旧二进制天然兼容）。
- **OTA 坏包**：尚未升级设备立刻恢复服务端 `latest.json.bak` + 旧 APK 对；已升级设备必须发布修复后更高 `versionCode` 的同签名 APK 覆盖（禁止要求卸载重装）。
- **不可逆现实副作用**：已真实发送的消息、投递的简历等无法由代码回滚撤销，必须依靠 C03/C04 的不确定写对账与 S1/S2 护栏在事前防重发。

## 3. VC89 设备端槽位与签名核验（基线 3dd285b0，2026-12-14）

- **设备端只用一套文件状态机**：`FileSlotStore` 管理状态、试运行、回滚与禁用记录。资源与 APK 使用不同的私有根目录（`files/hotupdate`、`files/apk-updates`），不能互换签名或覆盖对方。旧版 APK 偏好中的 A/B 字符即使存在也不作为成功证据；首次无可验证记录时以 `builtin` 为基线。旧资源槽继续按原路径读取，不改用户数据库。
- **先落盘，再发布**：下载器的外部文件只作传输缓冲。完成后写入私有非活动槽 `slots/slot_a|slot_b/<生成号>.part/`，核对完整长度、SHA-256 与对应通道的签名，再在同一文件系统原子改名。原子替换 `state.json` 才发布新指针。待确认期间旧槽仍活动；下载中断、拒签、坏散列和写日志失败均不翻转旧槽。损坏的日志不按“新安装”覆盖。
- **APK**：关于页与自动下载都走 `ApkUpdater`。系统安装器只获得已验证私有副本的临时只读 URI，仍需系统安装确认。仅打开安装器、取消安装或进程重启均不代表升级成功。启动后复查实际安装的包名、版本号、签名及安装文件 SHA-256，匹配才原子切为试运行；60 秒后再次通过才转稳定。未确认即重启、启动自检失败或同版本活动缓存损坏时恢复上个稳定缓存。**这里回滚的是文件槽，不是 Android 已安装二进制**；已安装的坏版本仍须更高版本号的原签名修复包。
- **资源**：`HotUpdateSlotManager` 在落盘和激活前均验证 Ed25519 签名与每个文件的 SHA-256，并限制声明式文件类型、路径、数量与总字节数。校验失败不激活；试运行保留上一稳定槽。未实现或未核实的生产签发、远端分发、资源加载及真机成功路径不能仅凭本地测试判通过。

### Ed25519 信任根结论：当前源码未配置可用的生产发布公钥

`HotUpdateKeys.kt` 的原常量注明生产前替换。Base64 解码为 44 字节 Ed25519 SPKI，DER SHA-256 为
`ac0250476d58a8eb8d7d62a77ace1074108d2881db818388328cba1503779abe`。
其原始 32 字节公钥 SHA-256 为 `3f0c7ec39bc58c8bb205a5e36e1a36e7c079b87b74f1c7e0f692e4517b079b44`。
封装能解析，但该点未通过主子群检查（本地 Kotlin 检查未通过，libsodium 的 `crypto_core_ed25519_is_valid_point` 也返回 0）。因此当前构建禁用该资源更新管理器，不接受网络下发密钥，也不借用 Android APK 证书。此判断只针对基线源码，不代表曾核验已部署构件、生产私钥或持有人。此次没有生成、读取或替换任何私钥，未改变 VC88 Dev 的 APK 签名配置。

恢复资源更新前需独立核对由发布方提供的公钥指纹，通过受审构建固定公钥，再用发布方已签的非敏感样本完成验签、启动与回退验收。算法回归采用 [RFC 8032 §7.1](https://www.rfc-editor.org/rfc/rfc8032.html#section-7.1) 已公开的公钥及签名，不作为生产签发证据。

定向回归：`:app:testDebugUnitTest --tests com.wangzan101.mika.hotupdate.OtaAndABSlotTest --tests com.wangzan101.mika.about.ApkIntegrityTest`。JVM 回归不能替代 Android 安装器、已部署签名与真机断电测试。
