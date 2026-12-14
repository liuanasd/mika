# C05-2｜分组空目录：Relay 独立证据与修订协议

**结论：限定目录能力可以验证分组结果。通用第三方业务回执仍为 BLOCKED，系统选择器、Android 设备密钥及真机行为为 PENDING_MANUAL_QA。** 此处不证明八小时稳定、跨应用投递、上线或发布。单目标原协议另见 [单目标说明](MIKA_C05_SELECTED_FOLDER.md)，主画布操作见 [Android 分组目录](MIKA_C05_GROUPED_FOLDER_ANDROID.md)。

## 这条证据证明什么

机主在主画布明确要求分组创建空目录，并亲自通过系统选择器授予本次目录访问权。受信端在限定的本机主存储范围，核对计划名称此前不存在、写后新增直属空目录，并重复检查先前所有成果。设备签名仅证明登记密钥签署了这份声明，不证明操作者身份、系统授权动作或设备未被篡改。依赖客户端、系统和本机文档提供者诚实；不证明独占创建、物理 inode 或同名删除重建前后的身份一致。

请求只带规范化总量目标、组别、修订、票据和任务随机化的不透明标签，不上传实际路径、文档 URI、文件名、目录内容、机主原话或随机密钥。受信端使用同一任务密钥和同一对象身份计算标签，不因换组、换票、换推理会话而重算成另一个对象。Relay 在入口验签，持久化的是验过的声明摘要、标签及经封装的检查点；并非可脱离服务端密钥重新验签的原始凭据包。该分支不调用模型、不送训练。

## 端云约定

| 项目 | 规则 |
|---|---|
| 协商 | 已登记设备、版本码至少 89、V2 请求内 folder_v1.mode 为 subgoals_v1；签名域与单目标不同。云端新票回显 outcome_mode 和 subgoal_id。旧票或旧 Relay 不得触发多组写入。 |
| 首次目标 | 规范目标为首次总数 N，folder_v1.required 固定为 N；具体要求是完整有序 goals，逐项 id、required、cancelled。2–8 个初始组、有效总量最多 8，含撤销标记累计最多 8 个组号，版本 1–8。限制只针对本次限定能力，不是普通任务上限。 |
| 签名 | 登记的 P-256 公钥核验 SHA256withECDSA；签名覆盖任务、客户包与版本、规范目标、当前修订、checkpoint、步号、帧、动作票、所属根、初始总量、对象序列、操作、待替换票、组表及逐对象归属。租户、设备、登录会话和推理会话再由服务端绑定与封装检查点核对。 |
| next | 初始申请无回执。后续仅接受对应一次性预检已消费的票，新读回署名对象序列必须保留完整前缀且恰好新增一个对象，归于第一个未满的组。全任务内对象与票据均不可重复；组号不接受重新排序、替换、删除或复用。 |
| revise | 仅可修改尚未预检的票，原 checkpoint、原版本、原步号和 pending 票号须一致，不能带写回执。保持全部已有对象及归属；每次只接受一个变动：追加一个全新组、减少一个组的要求但不得少于实绩，或撤销一组。只可撤销零实绩项且保留原组号和原要求，不能恢复已撤销组。非终态修订同一事务换票、换 checkpoint、升版本；若已无需新票则原 checkpoint 直接结单。仅记录结构化修订标记，不把自由文本交给模型代签。 |
| settle | 机主按现状结单时，再次独立读取全部现状并签名；组表不变。撤销未消费票，记一次 saf_recheck_v1 核对，不计为新建。 |
| 丢回执 | STATUS 预检消费位随票密封。已预检时只能提交该票的有效核对，不得改口、结单或二次预检；缺证为 UNKNOWN。明确 STOP 保留未决记录而不发新票。超时回执不计数。中间回执重传拒绝且不加分，终态同一签名内容重传返回原结果，不新增反馈。 |

忽略已撤销组。每个其余组都达到要求为 VERIFIED_DONE；只达到部分**整组**为 PARTIAL_DONE；无任何完整组为 FALSE_DONE，即使确实写入过部分对象也不抹掉实绩；全部撤销为 CANCELLED。只有协商后的签名交互返回精确分组结果。非协商状态接口将两种未完成结果投影为旧 FAILED，不把新枚举发给旧端。没有可信业务来源时，普通点击、APPLIED、标题、模型声明、无签名计数不能替代业务证据。

## 复核

Go 源码：`companions/relay/plan_v2_folder_groups.go`、`companions/relay/plan_v2_folder.go`、`companions/relay/control_plan_v2_store.go`、`companions/relay/control_plan_v2_receipts.go`。隔离回归位于 `companions/relay/plan_v2_folder_groups_test.go`。从仓库根执行：

```sh
cd companions/relay
go test -count=1 -v -run '^Test(SignedGroup|SignedFolderWitnessHTTP|TerminalEvidence|PlanV2Terminal|PlanV2VerifiedNativeRead|Counted|SingleOutward|ExplicitDelivery|Unquantified|PlanV2Counted|DurableReservation|DeviceStatusV1|PlanV2ConsumedWriteRestartHTTP|VC88Residual|CancelNegotiatedFields|DeviceLockEpoch)' .
```

- Go 1.27.5 Linux/amd64 定向回归：46/46 顶层测试通过（含子例共 95 条通过记录，无跳过）；其中新增分组 8 个顶层测试，含子例共 12 条通过记录。旧单目标 JVM 1、2、8 目录经新版 Relay 复核，3/3、25 次 HTTP 200。
- 本地真实处理器和临时 SQLite：验证错设备、错签名、错组、错根、串任务、错票、重放、跨组去重、连续三个单步会话、撤销标记、修订上限、超时、STOP 后未决、损坏账本、旧诊断投影。另在**临时库**注入更新失败及预检位篡改，验证事务回滚和不重放；不是线上故障报告。
- 额外本地联调（非仓库测试套件）：生产 Kotlin 目录执行器与云端客户端经环回 HTTP/SSE 对接真实 Relay、临时 SQLite、测试登记密钥和 JVM 临时目录适配器。6 组场景合计 45 次 HTTP 200；同时核实实际临时目录数量、SQL 独立对象数与实际创建票数，不以 HTTP 成功代替业务结果。

| 初始要求与操作 | 版本 | 实际新目录 | 终态 |
|---|---:|---:|---|
| 1+2 | 1 | 3 | VERIFIED_DONE |
| 1+3，第一项完成后第二组改为 2，追加一组 1，再撤销追加组 | 4 | 3 | VERIFIED_DONE |
| 1+4，写一个后按现状结单 | 1 | 1 | PARTIAL_DONE |
| 2+4，写一个后按现状结单 | 1 | 1 | FALSE_DONE |
| 1+1，逐组撤销 | 3 | 0 | CANCELLED |
| 3+5 | 1 | 8 | VERIFIED_DONE |

下一步由机主验证真实系统选目录、逐项改口、撤权、丢回执与厂商进程恢复。其他业务需各自独立可验证且获授权的结果来源，不能复用目录签名推断。
