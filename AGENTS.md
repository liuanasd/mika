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
   - ② 编译 `:app:assembleDebug` 并通过 `adb install -r` 安装至在线真机（如 iQOO 11S `10AD9L003E002BA`）；
   - ③ 运行真机自动验收脚本：
     ```powershell
     python tools/e2e_device_smoke.py
     # 若本机 `python` 指向微软商店空别名，使用 `E:\work\.venv\Scripts\python.exe tools/e2e_device_smoke.py`
     ```
   - ④ **必须亲自查看抓取的真机截屏（`build/e2e-smoke/screen.png`）**，确认无顶栏遮挡文字、无胶囊刷屏、无白屏、无崩溃/ANR 且审计红线无告警（`PASS` / 无误报），方允许向用户汇报交付完成。

3. **真实故障沉淀规则**
   - 每次修复用户反馈的真机 Bug 时，优先通过 `python tools/e2e_device_smoke.py --capture-fixture <name>` 将真实报错报文与真机截屏脱敏沉淀到 `core/src/test/resources/fixtures/real-bugs/<name>/`，并基于真实样本补一条永不退化的回归测试，严禁只用理想化 Mock 糊弄测试。

