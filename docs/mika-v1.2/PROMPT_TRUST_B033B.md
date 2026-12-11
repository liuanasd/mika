# B03.3b — 结构化提示词信任域与拒绝默认门禁骨架
状态：PROMPT_TRUST_CANDIDATE / DISPATCH_CLOSED_NOT_WIRED。父提交 3d1baa532f56f198f93fca8d943365ae33f26acd。
## SAFE-09：信任域与结构不变量
- PromptTrustCompiler 采用固定枚举 Source/Use；宿主必须根据真实来源独立赋值 verified，不能从正文、模型JSON或用户提示生成可信标记。SafetyPolicy.mayPlace 保留旧枚举和接口，委派同一 Kotlin admission 规则；Go 镜像未改，须在后续回归核验一致性。
- 恰好一个已验证 COMPILED_POLICY 与一个 AUTHENTICATED_USER 任务；PAGE/MODEL/KNOWLEDGE/TOOL_OUTPUT/PLUGIN 只进入独立 DATA 列表，按输入次序保留来源及文本，不进入系统/任务字符串。管理员与签名更新仅进入 RESTRICTION_REQUEST 提案列表，不执行或自动解释文本，不授予权限，不直接改变验收。
- 未知来源、错误用途、未验证的可信来源、授权或直接修改验收用途、空白文本、缺失/重复必需域或超限全部拒绝整批；无部分成功或旧拼接回退。限制2–64条、单条1–8192 UTF-16 code units、总32768 code units（不是字节或token配额）。结果数据/限制列表防御性复制且不可修改；普通类默认toString不含内容，未新增日志或网络传输。
- 结构化隔离不等于模型能完全抵抗注入。没有实现模型适配器角色序列化、认证、隐私过滤、版本绑定、限制语义校验、任务修订或真正权限授权；DATA 不等于允许采集/上传。后续适配器禁止将 DATA/RESTRICTION 拼回 system 或把伪造正文角色变成真实角色。
## SAFE-10：执行闭锁骨架
- ClosedExecutionGate 只返回 MISSING_FACTS / POLICY_REJECTED / NOT_WIRED，不存在 ALLOW、许可签发、执行回调或动作端口。SafetyPolicy.dispatchBlock 将现有 CANDIDATE_ONLY 映射为 MATCH_ONLY 后仍阻塞，其余决策拒绝，缺失事实阻塞。
- 尚未接入旧 ToolDispatcher、ActionExecutor、MCP、AgentLoop、直接端口或云端路径；不改变旧行为。未绑定原始调用、当前可信页面、设备租约、STOP、动作账本及最终派发锁，不能当作全入口门禁。
## 真实源码审查
- agent/SystemPrompt.kt: assemblePromptCacheFriendly 仍拼接行为文档、自定义提示词、用户画像、历史经验等；lockedCoreProtocol 旧文案含资金行为经确认的描述，与永久禁令冲突。不得沿用此文案作为新版政策。B03.3c 分别迁移可信编译政策、认证任务、外部数据；同步收紧旧文案和相关 fixture，保留正常对话功能，不用字符串标签充当授权。
- agent/AgentLoop.kt: 约333–334、501–513行仍有 basePrompt/reset/promptTransform/systemPrompt 组装；AgentLoopPrep.kt: prepareOpening/prepareHistory 仍拼装记忆、通知、知识和历史。frontdesk/DeskPrompt.kt 还存在 persona/brief/policy 文本填充。此为已定位的迁移入口，不代表已穷尽。
- 前序 LaunchApp 自动弹窗、Scroll 手势回退、Observe 图像采集继续列为未审间接动作。新版不得启用。B04/B05/B06/B12 真实隐私、仲裁、账本、定位仍是启用前置。
## 实际证据
使用容器 Kotlin 1.9.0/JRE 21.0.12.1 独立编译实际新增 PromptTrustCompiler.kt、ClosedExecutionGate.kt 和测试体（仅移除 JUnit import/@Test 并追加 main 调用三个测试）。命令：kotlinc PromptTrustCompiler.kt ClosedExecutionGate.kt StandaloneTest.kt -include-runtime -d check.jar && java -jar check.jar。
真实输出：PromptTrustCompiler: 120 matrix + 21 isolation + 3 gate = 144 checks PASS；退出码0。三个源码/测试 Git blob 分别为 017806495ea74025594bad7027b896677ce8794c、d0ab94c087ac7395008f79d512f5280935fae2c4、2f8920f70bb3ea08840361a8641c0180eddfea99，与本地测试原件一致。测试涵盖伪造角色/闭合标签、数据隔离、签名限制提案无权限、缺失/重复域、大小限制、输出列表不可变、全部门禁状态闭锁。
SafetyPolicy 委派/适配仅源码检查，未独立编译其完整依赖；现有 Kotlin/Go 共享 fixture 回归、完整 JUnit/Gradle、Android、Relay、模型真实注入效果、端口和真机、正式 QA 均 NOT_RUN。仓库完整复验命令：./gradlew :core:test --tests 'com.wangzan101.mika.core.controlcontract.PromptTrustCompilerTest'；另运行 :core:test 全部 controlcontract 测试及 Go controlcontract 子包。未运行 CI、部署或发布。
## NEXT / 回退
B03.3c 先分入口迁移：c1 核对 ToolDispatcher/ActionExecutor/实际宿主与所有前置副作用，加入新版拒绝默认入口，绑定准确调用及事实，不接受 legacy fallback；c2 迁移旧提示词与模型角色、MCP/复合/间接动作/Relay 入口并做对应回归。必要时再拆，不宣称完整覆盖，不能跳过 B04/B05/B06/B12 的安全验收提前运行。git revert 本批提交；保留原快照，不强推、不改生产配置。
