# Mika（Aura）本机开发与测试规范

## Windows 本机跑测铁律（必读）

1. **严禁无过滤运行全量单测**
   - 在 Windows 本机开发验证时，**严禁**不带 `--tests` 运行全量 `.\gradlew.bat :app:testDebugUnitTest`、`.\gradlew.bat :core:test`、`:core:repoTest` 或裸 `:app:test`。
   - 原因：仓库单测总量超过 4000+，且部分沙盒 / rootfs / 文件存储 / 仓库级一致性测试依赖 Linux POSIX 工具链与符号链接；Windows 本机全量运行耗时长且会出现宿主环境相关性失败。**全量 4000+ 回归统一交给 Linux CI（`.github/workflows/ci.yml`）执行。**

2. **严禁日常随意使用 `--no-daemon`**
   - 根目录 `gradle.properties` 已开启 `org.gradle.daemon=true`、`org.gradle.parallel=true`、`org.gradle.caching=true` 与 `-Xmx4g` 堆内存，并在 `:core` 与 `:app` 单测中启用了多进程并行（`maxParallelForks`）。
   - 日常编译与跑测请直接复用常驻 Daemon，**禁止每次命令附加 `--no-daemon`**（仅在极少数 Daemon 卡死或需要清理进程句柄时使用 `--stop` / 单次排障）。
   - 注意：在同一工作区内不要并发启动多个 Gradle 进程，避免 `.gradle` 锁竞争。

3. **日常验证规范：只跑精准 `--tests` + 核心门禁**
   - 每次修改只用 `--tests` 精准运行本次改动相关的测试类（`:core:test` 建议配合 `-x repoTest` 跳过跨仓库文档/评测扫描任务），并在涉及新增依赖、设置项或工具定义时顺带跑对应门禁：

```powershell
# 示例 1：精准验证本次改动类（:app）
.\gradlew.bat :app:testDebugUnitTest --tests "com.wangzan101.mika.ui.UiAndOverlayEnhancementsTest"

# 示例 2：日常核心门禁（:app）
.\gradlew.bat :app:testDebugUnitTest `
  --tests "com.wangzan101.mika.ui.LicensesTest" `
  --tests "com.wangzan101.mika.settings.ui.SettingsSearchIndexTest" `
  --tests "com.wangzan101.mika.ui.ToolLabelsTest"

# 示例 3：精准验证与门禁（:core）
.\gradlew.bat :core:test -x repoTest --tests "com.wangzan101.mika.core.tool.ToolRiskTest"
```

## 真机交付红线（Definition of Done）

1. **JVM 单测通过绝不等于完工**
   - 凡涉及 **UI 布局/动效、点击定位、屏幕识别、主/副屏切换、模型调用或系统权限** 的改动，JVM 单元测试通过只是前置条件，**严禁只凭单测全绿就向用户汇报“已完成”**。

2. **交付前必跑闭环**
   - ① 使用 `--tests` 跑通本次改动相关的定向单测与核心门禁（严禁无过滤运行全量 4000+ 测试）；
   - ② 编译 `:app:assembleDebug` 并仅在获准的真机窗口使用 `adb install -r` 覆盖安装，手动打开受测包。选用授权的专用测试设备和低敏任务。
   - ③ 用只读观察器绑定本轮审计，不选择“最近一次”代替目标任务：
     ```powershell
     python tools/e2e_device_smoke.py --serial "$env:MIKA_TEST_SERIAL" --package com.wangzan101.mika.dev --run-id-stdin --json
     ```
     预先将获准测试设备序列号设为本机环境变量 `MIKA_TEST_SERIAL`，使用实际安装包名。出现 READY 后由测试者在 Mika 中发起一次真实操作，等待写盘完成，从本轮独立任务记录取得本地 runId（不是云端 task_id）后输入。观察器不唤醒、不启动应用、不清日志、不驱动界面、不截图、不导出原始审计，仅在标准输出报告脱敏摘要。若无 run-as 授权、没有独立 runId、日志轮转、缺少同一运行的 run.json 与正向判定、证据冲突或不完整，不能判通过，不绕过系统权限。
   - ④ 本地审计的 PASS 不证明业务成功、云端通过或界面正确。必须直接在真机核对无遮挡、无刷屏、无白屏与真实任务结果；另核验崩溃/ANR 和线上回执。缺失的独立证据按未验证记录。

3. **真实故障沉淀规则**
   - 已取消从真机直接导出图片或审计片段为素材。不得把原始截图、控件树、目标文本及日志存进仓库。确需沉淀时仅允许单独授权、不可逆脱敏并经独立复核的最小副本，经人工审批另行管理；不得将历史素材当作本次证据。
