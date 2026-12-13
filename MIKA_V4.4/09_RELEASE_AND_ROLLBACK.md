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
