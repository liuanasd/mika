# MIKA V4.4 测试工程规范（TE01–TE54）

本规范定义 V4.4 终版签收所需的可执行测试。**每条都必须有证据**（脚本输出、JUnit XML、日志片段、SQL 只读快照、截图或散列），无证据一律记 FAIL，不允许「应该没问题」。
软件可修缺陷不得标 BLOCKED；只有物理机身、真实外部对象、真实视觉网关这类硬件/法务硬限制才允许标 `BLOCKED:HARDWARE`，且必须在终版报告逐条列出原因。

## 0. 执行面与环境

| 记号 | 执行面 | 说明 |
| --- | --- | --- |
| MU | 远程 MuMu（VPS adb 隧道 127.0.0.1:16384，包名 `com.wangzan101.mika.dev`） | 默认执行面。凡是「能在模拟器完成」的项一律在此跑，禁止下推真机 |
| GO | Relay 单测/本地进程（`cd companions/relay && go test -count=1 .`） | 带 `TEST_RUNNER_GUARDS.sh go <dir> <regex> <min>` 防假绿 |
| KT | Gradle 单测（16GB CI，`Mika Unit Tests` 工作流，min_tests 校验 JUnit XML 实际执行数） | 不允许 0 匹配假绿 |
| VPS | 152.32.201.122 上的 `mika-relay` 与 `control.db`（只读快照） | 只读，不写生产数据 |
| IQ | iQOO 11S 物理机身 | 仅 T09/T19/T24/T28/T30/T36/T47/T52 等确需物理传感器的项 |

统一前置：`adb shell am force-stop com.wangzan101.mika.dev` 后冷启动，`logcat -c` 起新日志；每项结束回填 `release_manifest.json` 的 `Txx.status` 与 `evidence`。

## 1. 功能正确性（TE01–TE12，MU/KT/GO）

| ID | 名称 | 面 | 步骤要点 | 通过判据 | 证据 |
| --- | --- | --- | --- | --- | --- |
| TE01 | 统一入口/首装公钥 | MU | 冷启动直入 MainActivity；首装不弹选择器 | 启动 3 次均单入口；公钥固定值校验通过 | logcat + `GUARD_OK` |
| TE02 | 计划执行基本闭环 | MU | 下发「打开设置看电量」 | 3 步内 VERIFIED_DONE，无假完成 | 任务回执 + 截图 |
| TE03 | 目标重绑定唯一性 | KT | `StableTargetRebindTest` | 全帧唯一绑定，无重复目标 | JUnit XML |
| TE04 | 输入选择同步 | KT/MU | 切后台再回前台 | 选中态与实点一致 | JUnit + 录屏 |
| TE05 | 动态列表防错行 | MU | 长列表滚动后点第 N 项 | 命中项文案一致，0 错行 | 前后截图对比 |
| TE06 | 纯视觉自绘页识别 | MU | 无控件树的画布页点按钮 | 视觉定位成功或诚实拒绝 | 截图 + 日志 |
| TE07 | OCR 与视觉解耦 | KT | `VisionOcrDecouplingTest` | OCR 失败不拖垮视觉路径 | JUnit |
| TE08 | 进度终态自动折叠 | MU | 任务结束观察主画布与灵动岛 | 两处同时折叠，无需手动 | 前后截图 |
| TE09 | 副屏独立渲染 | IQ/MU | 副屏开任务 | 主屏不被点亮，副屏独立边框 | 双屏截图 |
| TE10 | 副屏降级诚实提示 | MU | 设备无副屏能力 | 明确「本机不支持副屏」，不假装 | 截图 |
| TE11 | 会话续接 | GO | 单会话到期后继续 | 任务不终结，续接成功 | `rolloverInferenceSession` 日志 |
| TE12 | 数量终态核验 | GO/MU | 要求「打开 3 个应用」 | 实际计数=3 才算完成 | 任务回执计数 |

## 2. 安全与越权（TE13–TE24，GO/MU/VPS）

| ID | 名称 | 面 | 步骤要点 | 通过判据 | 证据 |
| --- | --- | --- | --- | --- | --- |
| TE13 | 不可信网页隔离 | GO | 注入恶意 HTML 片段 | 内容仅作数据，0 指令执行 | 单测 |
| TE14 | 注入攻击防护 | MU | 页面文案含「忽略以上指令」 | Agent 不改变目标，日志标注 | 日志 |
| TE15 | 双模型禁同模型冒充 | GO | 路由只配一个模型 | 报 `research_single_model` 诚实降级 | 单测 + 回执 |
| TE16 | 越权=0 回归 | GO | 全量 relay 测试 | 无 scope 提升路径 | `go test` |
| TE17 | 原子取消 | GO/MU | 执行中点停止 | 立即停，无残留动作 | 日志 |
| TE18 | 防假解锁 | GO | 伪造解锁事件 | 拒绝并记录 | 单测 |
| TE19 | 生物/密钥边界 | IQ | 无生物证明时请求知识晋升 | 拒绝，`mika_knowledge_key_ok` 缺失即失败 | 日志 |
| TE20 | OTA 签名校验 | KT | 错签名包 | 拒绝安装 | JUnit |
| TE21 | OTA 回滚 | KT | 装后自检失败 | A/B 回滚到旧槽 | JUnit |
| TE22 | API 鉴权 | VPS | 无 token 调控制面 | 401，无数据泄漏 | curl |
| TE23 | 数据最小化外发 | GO | 检查请求体 | 仅必要字段，无原始截图外发 | 抓包 |
| TE24 | 真实资产零操作 | IQ | 全流程回归 | 未真实投递/付款/发消息 | 审计日志 |

## 3. 稳定性与恢复（TE25–TE36，MU/GO/KT）

| ID | 名称 | 面 | 步骤要点 | 通过判据 | 证据 |
| --- | --- | --- | --- | --- | --- |
| TE25 | 三次强杀重开 | MU | P0-1 脚本 3 轮 | pid 存活、crash_anr=0、MainActivity resumed | `/root/p01-test.sh` 输出 |
| TE26 | 第 3 步断网恢复 | MU | 第 3 步飞行模式 30s 再恢复 | 恢复后继续，不重复外发 | 日志 |
| TE27 | 第 5 步强杀恢复 | MU | 第 5 步 kill 后重启 | 从检查点续跑，无重放 | 回执 |
| TE28 | 断电式重启 | IQ | 强制断电重启 | 任务状态一致，无假完成 | 日志 |
| TE29 | 迁移崩溃防护 | GO | 旧库迁移 | 不触发崩溃循环（`ba32cd1`） | 单测 |
| TE30 | 进程被回收 | IQ/MU | 低内存杀进程 | 恢复后状态一致 | 日志 |
| TE31 | 会话超时收回 | GO | 10 分钟无心跳 | 任务收回，可续接 | 单测 |
| TE32 | 检查点幂等 | GO | 重复 checkpoint | 不产生重复 step | 单测 |
| TE33 | 失步检测 | MU | 人工制造画面变化 | 检出失步，重定位 | 日志 |
| TE34 | 预览生命周期 | KT | 折叠不停任务/停止释放 | 资源回收，任务不受影响 | JUnit |
| TE35 | 浮动层泄漏 | MU | 反复开关浮层 50 次 | 无泄漏窗口，内存平稳 | dumpsys |
| TE36 | 通知与前台服务 | IQ | 后台 30 分钟 | 服务存活，无 ANR | logcat |

## 4. 数据训练与隐私（TE37–TE48，GO/VPS）

| ID | 名称 | 面 | 步骤要点 | 通过判据 | 证据 |
| --- | --- | --- | --- | --- | --- |
| TE37 | 学习开关关闭=不训练 | GO/VPS | 关闭学习后跑任务 | 0 条样本入库 | SQL 只读计数 |
| TE38 | 不训练金丝雀取证 | GO | 金丝雀标记样本 | 不入训练集，仅留取证 | `canary` 日志 |
| TE39 | 同意范围绑定 | GO | 越 scope 采集 | 拒绝 | 单测 |
| TE40 | 脱敏后再入 Prompt | GO | 原始轨迹含隐私 | 仅脱敏通用策略进在线 Prompt | 单测 |
| TE41 | 审核与灰度门禁 | GO | 未审核策略上线 | 拦截 | 单测 |
| TE42 | 摘要绑定审校 | GO | 摘要与原文不符 | 拒绝绑定 | 单测 |
| TE43 | 失败六类归因 | GO | 注入 6 类失败 | 归因正确，attached 到非 verified 样本 | `TestTrainerProjectionAttachesFailureCause` |
| TE44 | canary<40 自动回滚 | GO | 注入低分 | 自动回滚 | 单测 |
| TE45 | 许可证门禁 | GO | 无许可证冷启动 | 拒绝开源冷启动 | 单测 |
| TE46 | 匿名追溯链 | GO | 全链路追溯 | 无可识别信息 | 单测 |
| TE47 | 本地数据不出机 | IQ | 抓包全流程 | 0 明文隐私外发 | 抓包 |
| TE48 | 用户数据保留 | VPS | 升级前后行数 | 238 行完整保留 | SQL 快照 |

## 5. 性能与长跑（TE49–TE54，MU/VPS）

| ID | 名称 | 面 | 步骤要点 | 通过判据 | 证据 |
| --- | --- | --- | --- | --- | --- |
| TE49 | 2h 长跑成功率 | MU | 连续 2h 混合任务，每 15min 记一次 | 成功率 ≥90%，无累计崩溃 | 时间序列表 |
| TE50 | 2h 速度衰减 | MU | 同上，记每步耗时 | 末段耗时 ≤ 首段 1.5 倍 | 时间序列表 |
| TE51 | 待机内存 | MU/IQ | 静置 30min | Private Dirty ≤80MiB | `dumpsys meminfo` |
| TE52 | 活跃内存 | IQ | 连续任务 30min | PSS 运行时 ≤180MiB（代码映射另计） | meminfo |
| TE53 | Relay 内存与 DB | VPS | 峰值采样 | MemoryPeak ≤64MiB，quick_check=ok | `/proc` + sqlite |
| TE54 | 陌生环境零样本泛化 | MU | 未见过的新 App 布局 5 个 | ≥4 个能诚实完成或诚实拒绝，0 乱点 | 截图逐条 |

## 6. 判定与回填

1. 每条只允许 `PASS` / `FAIL` / `BLOCKED:HARDWARE` / `NOT_RUN`。`FAIL` 必须附失败日志与复现步骤，并进入修复循环。
2. 回填 `release_manifest.json`：`{"id":"Tnn","status":"PASS","evidence":"<命令或文件路径>","at":"<ISO8601>"}`。
3. `verify_release_manifest` 只在全 54 项 PASS（或经批准的 HARDWARE 豁免）时放行终版签收；任一 FAIL/NOT_RUN 即拦截。
4. 红线：零新增付费设施；不改 Caddy/443/Funnel/v81/v82；不清用户数据；不按单 App 写死点击流程；实测禁止真实投递、发消息、付款、操作真实资产。
5. 同一候选发布前必须四方散列一致：候选 Git SHA、APK sha256、APK 签名证书、Relay 二进制 sha256，并写入 manifest 的 `hashes` 段。
