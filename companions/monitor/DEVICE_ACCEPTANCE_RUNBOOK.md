# Mika iQOO 11S (Android 13, arm64) 实机验收与 24h 压测手册

## 1. OriginOS 后台保活白名单（实机必配）

在 iQOO 11S (OriginOS / Android 13) 上完成以下 4 项设置，防止切屏/息屏后被系统冻结或杀进程：

1. **设置 → 电池 → 后台耗电管理**：将 **Mika** 与 **Shizuku** 均设为「允许后台高耗电」。
2. **i管家 → 应用管理 → 权限管理 → 自启动 / 关联启动**：为 **Mika** 与 **Shizuku** 开启自启动及关联启动。
3. **最近任务列表**：下拉锁定 **Mika** 和 **Shizuku** 卡片，防止一键清理。
4. **设置 → 电池 → 电池优化**：将 **Mika** 设为「不优化」（或使用 App 内 `BatteryOptimizationGuide.requestIgnoreIntent` 入口）。

## 2. 安装优化版 APK 并配置独立监控 Key

```powershell
# 安装构建好的 debug APK（或 assemblePerf arm64-v8a 包）
D:\Android\Sdk\platform-tools\adb.exe install -r e:\work\work_space\mika\app\build\outputs\apk\debug\app-debug.apk
```

在 Mika 监控设置中填入：
- 监控地址：`https://<YOUR_DOMAIN>:8091/mika-monitor`
- 监控 Key：从 VPS `/etc/mika-monitor/env` 中的 `MIKA_MONITOR_KEY` 获取（独立密钥，严禁复用 LiteLLM Key）。

## 3. 固定 5 个典型任务 × 3 轮对照实测（基线 vs 优化）

每项任务跑 3 次，且每个任务至少 1 次在执行中途切回桌面并刷其他 App 5 分钟：

1. **多步信息查询**（10+ 步）：打开高德/浏览器查询跨城路线与票价并汇总。
2. **表单与搜索交互**：在系统设置/电商 App 内搜索商品、筛选条件并对比价格。
3. **长列表滚动提取**：在信息流/笔记 App 中翻页提取多条结构化条目。
4. **切屏耐力测试**：任务运行至第 3 步时切回桌面刷其他 App 5 分钟，观察虚拟屏焦点自愈与任务完成率。
5. **复杂界面/纯视觉降级测试**：进入自绘界面（Canvas/游戏/复杂 WebView）验证 2.5s 采集超时降级与视觉定位。

在实时看板 `https://<YOUR_DOMAIN>:8091/mika-monitor/?token=<DASHBOARD_TOKEN>` 对比四项指标：
- 单步平均输入 token（目标：较基线下降 60–75%，且 ≤ 4000 token/步；10+ 步长任务总 token 下降 ≥ 50%）
- 单步端到端耗时（目标：P50 ≤ 4.0s，P95 ≤ 7.0s，端侧采集 P95 ≤ 1.0s）
- 任务成功率 & 15 分钟内切屏中断率（目标：< 5%；焦点丢失/Shizuku 断连自愈率 > 90%）
- 监控开销（额外 LLM token = 0，单步 ≤ 1.0KB，每 100 步 < 50KB，断网补传丢失率 0%）

## 4. 热更新异常配置 60 秒自动回滚实测

1. 使用离线 Ed25519 私钥签发一个包含非法配置项的 `index.json` 测试包。
2. 触发 Layer-A 阶段确认并切入试运行槽位（`SlotPhase.TRIAL`）。
3. 观察自动回滚至上一稳定槽位并在监控看板出现 `eventType=rollback` 告警事件。
4. 验证使用伪造签名或篡改 SHA-256 的包被 100% 拦截。

## 5. 24 小时定时任务压测与汇总导出

1. 在 Mika 中配置每 30 分钟触发一次的后台定时检查任务，期间穿插随机切屏与息屏。
2. 24 小时后访问 `https://<YOUR_DOMAIN>:8091/mika-monitor/api/export?hours=24&token=<DASHBOARD_TOKEN>` 导出完整 JSON 汇总报表。
