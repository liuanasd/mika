# C05-2：机主选定目录的新建结果（仅此能力）

**结论：本地端云联调通过；Android 系统选择器及真机为 PENDING_MANUAL_QA。不是通用外发成功证明。**

## 范围与入口

主画布「自动」或「控手机」输入“在我选的目录中新建 2 个空文件夹”并发送，再由机主用系统选择器指定本机主存储目录。闭合语法见 `FolderOutcome.kt:folderCount`，仅 1–8 个新目录；不含用户指定名称、附加指令或改口。名称为 `Mika-随机值-序号`，发送前有提示。不会把一般文件管理、对话、发送或投递愿望解释为这条操作。历史、排队及模型回复不授予选择结果。

- `MikaTaskDashboard → MikaCloudRuntime → V2PlanController`：选择不持久化；两分钟失效，换设备会话、换模式、改草稿、退出后不继承旧选择。暂停或改口停止这一批，不凭原目录权限自动续写。原有身份、访问、停止及敏感状态检查保留。
- `SafFolderTree`：只有系统签名且为系统应用的 Android 本机主存储提供者。仅所选目录直属子项，排除根、Android 专用目录、其他卷及任意第三方提供者，查验临时读写授权和创建标志。目录大小（含拟新增）上限 512；读取不完整、重名、返回 ID 与直接成员不符、额外改名或非空都不得宣称完成。不删除、覆盖、自动清理或反复尝试。
- `FolderOutcome`：设备生成随机名称，核实新对象不存在、动作独立领票和一次预检、写入前落原有 PlanJournal。每次创建后重新枚举新成员和此前全部成员并核验空目录，终态响应后再查。部分中断可能已写入，保留不确定记录；即使从新任务发起，同一设备身份下同一目录的未解决序号仍阻止重复交付。未做自动回滚、自动解除不确定记录或跨修订继承。
- `plan_v2_folder.go`：仅受信设备上报的 `folder_v1` 与专用 `saf_mkdir_v1` 票协商，旧端缺少凭据或旧 Relay 没有返回协议票时不执行。注册 P-256 设备密钥签名绑定设备会话、任务、原始规范目标、修订 1、checkpoint、帧、上一行动与累计对象集合。只有请求数和任务随机密钥生成的根、子项标签进入凭据；路径、目录名、URI、随机密钥和文件内容不上传。每个票号、标签只能计一次；逐项核对签名、不可变前缀、已消费的票、SQLite ledger 及既有终态门槛，不从 APPLIED、标题、模型结论或孤立 M03 数字认定成功。此分支不调用模型，不参与经验训练。

## 证据与边界

- Kotlin：`FolderOutcomeTest` 10 个用例含真实临时目录，覆盖成功、旧协议、改口、撤权、创建后丢响应、同序号再提交、错误 ID、已有对象、部分完成后变非空及终态变化。测试使用本机目录适配器和本地响应；Android SAF 适配器通过 SDK 36 定向 Kotlin 编译，不能替代手机测试。
- Go：`companions/relay/plan_v2_folder_test.go` 使用真实注册、公钥、请求处理器和临时 SQLite，覆盖错误签名、旧 VC、外发偷换、checkpoint/修订变化、漏预检、错票、跨根、标签重复或替换、部分完成、账本损坏及终态重传。另跑 `companions/relay/plan_v2_terminal_evidence_test.go` 的 14 个计数与外发子例，以及 `companions/relay/device_lock_v44_test.go` 中已消费票据的未知状态回归。从仓库根目录复跑这三项：

  ```sh
  cd companions/relay
  go test -count=1 -v -run '^(TestSignedFolderWitnessHTTP|TestPlanV2CountedEffectTerminalHTTP|TestDeviceStatusV1TreatsConsumedReceiptAsUnknownUntilReconciled)$' .
  ```

- 额外本地临时联调（非仓库测试套件）：JVM 生产 FolderOutcome + CloudApi 真实 HTTP/SSE 到本机回环 Relay、临时 P-256 登记密钥及临时 SQLite。1、2、8 个目标分别取得 1、2、8 张不同动作票及等量不同对象，终态均 VERIFIED_DONE，共 25 个 POST 200。物理临时目录独立复查全空；无真实用户目录、设备密钥、第三方应用或 VPS 操作。
- **证明有限**：证明的是受信客户端在读回时看到了该目录中对应数量的新名称及空目录，不证明物理 inode、不保证跨进程并发修改时的绝对独占；通用 SAF 没有独占创建能力位，同名删除后重建不能依路径识别。签名证明已注册设备密钥的持有，不是硬件完整性远程证明。其他应用的发消息、投递与多条件多修订目标仍需各自可归因业务回执。不能据此宣称 C05 全量、8 小时稳定性、真机或发布验收通过。
