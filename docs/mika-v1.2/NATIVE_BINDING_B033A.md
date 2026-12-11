# B03.3a — 可信原生工具身份与参数候选
状态：NATIVE_BINDING_ARGUMENT_CANDIDATE；父提交 df647f10b1caa01dc3b193dd41bfc625732be43a。
## SAFE-08 不变量
- 原生实现身份来自实际编译进应用的 PhoneGroup 实例；同名、同 verb、声明 readOnly、schema 或 plugin 不能证明实际绑定。
- ToolRegistry.nativeCandidate 查当前可用实例并用引用相等比较；无实例、未知工具、同名替身或参数不符返回 null。仅候选，不是 SafetyPolicy.Binding.REVIEWED_NATIVE，不授予执行权；不改旧执行路径。
- 校验原始参数而非宽容 parseArgs 或归一化后的 JsonObject；仅受限 ASCII JSON 对象，最大512字符，拒绝重复键、转义、未知字段、null、嵌套、尾逗号、非对象及数字字符串。合法但超出受限语法的 JSON 也拒绝，不使用回退解析。
| tool | 精确候选参数 |
|---|---|
| phone_observe / phone_list_elements / phone_back | 空对象 |
| phone_launch_app | package 固定 com.android.settings |
| phone_tap | ref=@e1..@e9999 与 snapshotId=p1..p9999999（仅形状，不证明真实唯一元素或新鲜性） |
| phone_scroll | direction=up/down，可选数字 amount=3；不接受坐标 |
## 真实源码边界
- AppTools.kt LaunchApp 可能启动附加弹窗点击和后台 watcher；不得直接在新版允许。
- ScrollTools.kt Scroll 默认可能退回手势；Tap.kt 仍存在旧视觉/坐标等支路；ReadTools.kt Observe 可能自动采集图片。以上须逐个验证真实端口、禁止旁路和 B04 隐私判断；本批不把参数合法等同于安全。
- 旧 GeneralExploreBoundary、MCP、AgentLoop、ActionExecutor、ToolDispatcher 和 Relay 都不是新版全链路授权证明。新路径保持未接入。
## 测试与复现
独立 Kotlin 实测 66 项（61个原始参数形状、5个引用身份检查），输出：NativeToolArguments: 66 cases PASS。使用实际源码 NativeToolArguments.kt，测试体仅移除 org.junit.Test import 和 @Test 注解后直接执行 closedGrammar；源码/测试 blob 与远端写入一致。GitHub 完整工程后续命令：./gradlew :core:test --tests 'com.wangzan101.mika.core.tool.NativeToolArgumentsTest'；真实注册集成、完整工程、Android、Go、真机与正式QA未执行。
## 下一批
B03.3b：先建立结构化 Prompt Compiler 信任域和独立拒绝默认入口；来源由可信宿主赋值，外部文本不能生成授权。B03.3c：逐入口强制接线，绑定精确调用与可信本地事实，门禁位于任何读屏、自动处理、端口动作前；取消、缺省、异常和未知都闭锁。最终执行许可仍依赖 B04/B05/B06/B12，不提前开启。
工程状态以 GitHub 本分支的真实 HEAD、IMPLEMENTATION_PLAN.md 与 PROGRESS.md 为准。每小批原子提交源码、测试与证据，读回核对；完整编译由用户后续集中完成。禁止部署、发版和写生产配置。

## 2026-12-12 证据复核补记
原业务提交中的66项PASS此前没有实际工具执行证据；本次已独立复现，两个 Git blob 匹配，Kotlin 1.9.0 / JRE 21.0.12.1 编译，移除 JUnit import/@Test 后直接执行 closedGrammar，输出 NativeToolArguments: 66 cases PASS，退出码0。以本次实际复核为测试证据，详见 PROGRESS.md。完整集成仍未运行。
