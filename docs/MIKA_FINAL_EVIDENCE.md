# Mika Dev VC89+ 候选最终审核记录

> 冻结审核对象：候选 4aac87de；当前结论 HOLD，未完成生产交付。提交 Gemini 做独立对照，不要求机主阅读。本文件不含密钥、真实任务原文、屏幕、原始训练记录或账号资料。

## 1. 审核口径

范围：[机主指定全量基线](https://share.gemini.google/kN5HkRSf2nB1)、12 月 14 日六项交付要求及其后补充。工作分支为 `review/mika-v2-rectification-20261212`，原始基线 `3dd285b040329268900093c785c86626c48c7bf3`。验收顺序：源码修完并复审，同一 Git SHA 全量门禁过后，先备份并部署 Relay，才签名编译 Dev APK；外网双 OTA 和实物一致才对授权 iQOO 11S 同签覆盖。真机行为由机主实际测试。MuMu、`tools/test_eng/` 不在本轮；不动 Caddy、443、Funnel、历史 v81/v82，不清 SQLite，不新增付费 API/重型依赖，不换 Dev 签名。

审计状态的含义：`PASS_LOCAL` 源码加隔离运行通过，`BLOCKED` 有具体未满足项，`NOT_RUN` 未执行，`PENDING_MANUAL_QA` 同候选真机手测待做。标签不互相替代。待发 APK、VPS 二进制、签名和 OTA 不能填猜测值。

## 2. 六项核心交付与附加审计

| 项 | 实际改动和证据 | 边界与待证事项 |
| --- | --- | --- |
| C02-2 首装/重装、公网注册 | Android 安装密钥持有证明，客户端保存具体网络/429/409 码，保留手动重试；Relay 用现有受信代理身份限流，不凭裸指纹接管旧帐号。P-256 隔离 HTTP/SQLite 复现首装、密钥重装、旧端兼容、撤回及反代限流。 | 旧入口不通过增加 Caddy 路由修复；匿名注册只打现有直达 HTTPS 入口。新 Relay 上的公网挑战、普通身份访问和真机保数据测试须另外测。 |
| C09 公网搜索及有界深探 | 接入已配置的免 Key SearXNG JSON / DuckDuckGo HTML、64 KiB 硬上限、每步请求总额、冷却和未受信内容隔离；无配置明确报缺口。研究复核真的在 SQLite 召回两条合成私有卡，完成 4 次回环 HTTPS GET、1 次不同 reviewer 回环 HTTP POST、5 次 SQL 权限复核，见 2 个来源。检查地址、头、嵌套 JSON；故意注入私有文本后测试红。 | 隔离样本不证明线上双模型路由或真实公网出站。真实配置、两外部来源和缺口反馈不能填 PASS。 |
| C08 视觉协商 | 请求显式能力，低版本不回该字段；L2 prompt 定义 `vision_region` 在 [0,1000] 中的格式，映射到同次合法裁剪实帧；协商开/关及边界由 Go、Kotlin 测试。 | 真实自绘/系统保护、纯视觉与回退需同包真机复核。 |
| C06 / C07 帧率和副屏 | 主 Activity、Mika 自有层及窗口生命周期进入帧调度；副屏描边绑定实际副屏；旧/不支持条件的副屏倒回主屏须是明确的安全转交，已发或不确定操作不复投。 | 真实设备面板 Hz、触摸穿透、隐藏副屏停止刷新、代次和不同 ROM 的授权仍需验收。 |
| C12 资源 A/B | 非活动文件槽校验后切换，启动自检回退，校验独立 trust root。现有 Ed25519 资源示例密钥不满足有效信任根验证，资源组失效关闭；不生成或引入替代钥。 | 资源热更新未启用真实信任根，与 Android Dev APK 证书不同。 |
| C12 发版及台账 | 原地 SQLite/二进制备份、同进程验散列、64 MiB 检查和外部新挑战的发布检查已备；双 OTA 单指针、上代回滚目标实际散列、现行下载字节签名、签名覆盖完整 Git SHA 资产。 | 候选 Go 二进制即便本地成功，也不是已部署。新的 Release manifest 不用本地未部署构件或旧版本填。 |

## 3. 用户最新附加要求

- **同一任务 8 小时：** 旧逻辑在早期续接中可能踩中 SQLite 单连接事务重入。修成同一逻辑任务跨会话代次、续接不重放外部写操作，也不在屏幕/动作未重新核实的情况下把租约一直续活。隔离测试实际运行 2,051 步越过 2,048 边界；另外为 Go 可控时钟 581 步 8h02m32s、Android 可控时钟 2,100 步 8h10m。这三类证据不叠加、不等同设备连续 8 小时。不将停在未知结果或待接管视为连续成功；真机仍待测。
- **错误终态：** C05 脱敏复现“发送 3 条消息”初始和修订两种路径：真实模拟 transport 记录实际业务写入为 0，却返回 `VERIFIED_DONE`。同一严格 TLS + P-256 + SQLite 测试修前 2 红 2 绿，修后 4 绿；专项和 race 各 9 顶层 +9 HTTP 子例。明确数量&外部效果时，UI 文案、若干 `APPLIED` 点击或未绑定 M03 计数不可当业务达成。可识别用语有限；没有可归因到当前任务和修订的通用正向业务计数证据生产器，C05-2 仍 BLOCKED，不能宣称任何第三方写入数量由通用机制证实。`MIKA_V4.4/07_IMPLEMENTATION_TASKS/C05/C05-2.md` 要求核对全部未撤销的目标与已验证数量，并允许继续或给 PARTIAL/FALSE；目前失败反馈不会假绿，但也不能当作已实现全部修订与正向数量核验。这不是本轮授权去发真实消息的依据。
- **闭环私有训练：** 本地 SQLite 下真实合成授权记录验证可核对的成功强化、有设备归因的失败扣分与去重；仅明确同作用域高置信 active 知识连发的相关 `NO_EFFECT` → `NO_PATH` 可以触发自动降级和回选旧兼容版本。一般超限、用户接管、短暂网络/提供者失败的对照不得误惩。不能把这条窄回滚机制推及所有策略或灰度。主、备、公开复核实际请求路径的隐私哨兵及故意泄漏负例已测，非线上外部提供者流量证明。
- **每日运行：** 读取终态上海日对应 UTC 半开窗口与两端回显，待审签核绑定内容摘要。已加默认未启用、显式授权配置的轻量回环候选生成器、定时样板和防不确定重试，同日认领、不够证据不写，最多写 `pending_review`，永不自动批准，角色分离。不把 Relay 的 UTC `COLLECTING`、审核器历史聚合或合成调度当作真实每日训练。现网未见 Mika 定时器；没有已验证的真实目标 profile、独立角色绑定和真实日运行回执。
- **其他卫线：** C01 预签名增量缓存和完整签名覆盖 SHA ，代码及静态工作流门禁已测，不等于线上热跑速度实测；C03 用同一快照、代次、任务和回执核对取消/解锁；C04 对系统保护和私密槽位继续留在设备，不把持密/原文送研究模型。

## 4. 二审记录

OpenAI Dot 作为整改与取证助手，Gemini 作为独立质询方。不是两次独立访问私有仓库和现场：先让 Gemini 独立列审题，再提供项目相关脱敏数据。Gemini 给出一条有效反例：一次正常任务需要 5 步，途中 2 个允许的偶发弹窗导致策略 6 步上限被提前耗尽；不能归责卡片并从 60 扣到 35。实际源码改为上限只做诊断，从真实设备确定且与当前操作紧密关联的失败归因。给出反例不意味着其上线测试均通过。

## 5. 同 SHA 测试证据

冻结候选 `4aac87deca9cecd5369751b670fafa5954418138`，Git tree `5cb40b28dfd4cbe4a4f59a74b4f663857a878330`。以下测试均为该 SHA，成功退出：

| 命令 / 测试集合 | 实际结果 | 证据 SHA-256 |
| --- | --- | --- |
| Relay `go test -count=1 -p=1 -parallel=1 -json ./...` | 184 顶层 + 732 子项，合计 916；无失败或跳过测试，5 个无测试包另记 | `cded6f539512774915d13b5251c84901f043a9ea3b7111722eee655657b32ef4` |
| WSL Gradle Android、Core、repoTest 未过滤全量 | App 4,593 + Core 4,910 + repoTest 51 = 9,554；1,199 份 JUnit，0 失败 / 错误 / 跳过，3m09 | XML 汇总 `9e3649fdff95029a0161d1c7669b0cbe14f219396da7dab8184cbf1b85f67f40`；Gradle `77414aea1d1c1651367f13051537ea8db353aeb7d134f49a35aa8988ae6b1244` |
| `python3 -m unittest discover -s companions/relay/ops -v`；流水线及安全门禁另跑 | 64/64、另 4/4 和 5/5，无跳过 | 运维全量 `511f8f9d15ec29e623c7171de4b392311605a8bea5dd95ef81436449f60660c7` |

以上是本地证据；没有由这些命令生成任何新 APK。

## 6. VPS、OTA 和真机证据表

| 核查项 | 实际结果与缺口 |
| --- | --- |
| 本地候选 Relay | Go 1.27.5，Linux AMD64 静态链接，23,208,672 B，VCS 精确等于上述候选、未修改；SHA-256 `a39f1dd2051e1d00e7d68f442d175c0c4de118526dfeff19a8d04c98e88b5f12`。未部署。 |
| 旧生产 Relay | 只读 SSH，active；运行代次 MemoryPeak 22,233,088 B、MemoryMax 67,108,864 B；旧可执行文件 SHA-256 `735f7a75e77bd39a6da4497f1db9e123811f641625fbd3231454b32d18817c16`。不是新版性能证据。 |
| SQLite 预检 | VPS Python 3.9.25 的 SQLite 和系统 sqlite3 都是 **3.34.1**。旧库已存在 STRICT 表，只读 PRAGMA 被旧解析器拒绝，原始脱敏错误为 `near "STRICT": syntax error`。这是核验工具不兼容，不是数据损坏结论。测试了独立静态运维工具（与产品二进制分离），其中 STRICT/WAL 专项 7/7、go vet 通过、候选原生 schema 本地 7 次真实命令通过。现网只读复测成功：quick_check=ok、task_schema_compatible=true、active_tasks=0。冻结候选审核送达时仅有旧库只读结果。之后已完成旧版一致快照和独立恢复演练，见附录 10；仍不声称新版与旧版行数对比通过。 |
| 公网 OTA 旧基线 | 主入口 HTTPS 200，VC88，APK 摘要 `75b411f16dd625b203f90a3e572a6a3b891ea98e28b0233e00ac9d116666528f`，197,537,711 B；另一个现有直达入口 HTTPS 404。两入口尚未形成 VC89 一致。 |
| 新 Relay / challenge | `NOT_RUN`，未替换未启动新二进制，不填新版或 POST challenge 200。 |
| 新 APK / 双 OTA / ADB | `NOT_RUN`，新版本名、签名产物、散列和安装回执无实物，不填占位。已知旧 Dev 证书是后续核验约束，不当成新证据。 |
| 真机连续 8 小时及机主验收 | `PENDING_MANUAL_QA`。

## 7. Git 提交证据

最终构件候选和最终只更新证据的文档提交可能不同；不可把文档元数据提交冒充签名 APK/Git 身份。

```text
56983b4edd8623b7560928f9f98529512f52164e Serve both OTA metadata paths from one verified Relay manifest
901559bf3641ba11d3ed22e5b607636de7f110fa fix(relay): preserve proven installation identities and meter registration by gateway client
909150fcfd2a993363fdf63dc601ad10fa9199b6 Read immutable OTA generations through a single release pointer
1c2f2489fa1c58499bfdd390c168d37166249a93 C08: negotiate L2 vision_region_v1 per frame and bind boxes to fresh crops
55b1247ea8dab459160953e3c72e058a17ca52ba fix(relay): wire bounded SearXNG and DuckDuckGo search into public lookups
5fa66ee21e0a9a579ffddbbe79a7f61974e3cbac fix(android): bind zero-invite enrollment to installation key and surface safe retry errors
82b2932ffba7823ec213fd1fabad2cb97c01802c Gate Dev signing on Relay rollout and atomically promote paired OTA channels
994409b61b1d138e30c2246d73f76247d6005bc5 C06: pace active windows and bind the protected secondary rim to its display lease
d03e4bbe6c22f429b72500dca05ad89f7bdf2ada Require executed Android and core regression tests for the VC89 branch
2be4f9ee80d6c0d212dcdae7f4ce2310076e870d Document the existing two-origin Dev OTA contract and rollback
026032c144fe25d57df6a811e10e3395a552782c fix(core): send only anonymous enrollment proofs to existing direct Relay HTTPS
c497e4e86bec3a349d396b8960100d3e537a90df VC89: publish verified files through a shared A/B journal and roll back failed startup
394e1f03453fb7fcd2c4628ab378271b9e079529 Verify OTA digests on the deployed Python 3.9 runtime
3b6634e8c24c3913a4532a93e9eda727416a6e59 Keep new OTA staging paths writable under existing inherited ACLs
19a14e61ff6df3eb24793d2fbe5d234f746ccc91 fix(relay): cap every public response and share four GETs per research step
4929853ffcf86f2bc7490fd756000929d83599c7 C08: negotiate vision_region_v1 via exact HTTP offer and echo, preserving legacy JSON
85e554bbdf9c58e316a9416e8bbdfc0464232399 Gate OTA integrity and vision negotiation regressions in CI
530fb0832df08dfaadee56c9f295f717596d00cd C06: pace app-owned dialogs, bottom sheets and menus on their actual transient roots
ce6dff254bf68d37961b7fdac0a8a2e68b08c1c8 C08: round negotiated crop centers on the inclusive pixel span once
0307a38ed557277596ca1a4f341779130863bb25 Docs: reconcile island entry points, protocol fields and historical design references
9b7d73fa5af17b48562997419c0b2c9f2cbb9d4b Stop scripts and batches on hard refusals and preserve truthful Core receipts
7aa542a4c7179274ce745cabedc92ba29c07f130 Keep read-only handoff decisions in core.action and bind native identity at assembly
e4ce7d8a85af114defa8896cfb265ebb07e560b7 test(core): use real time for receipt HTTP and assert distinct control budgets
71de95d33363d42d9141f33ab31b0280baae48d4 fix(core): clear stale grants on hard stops and distinguish verified title navigation and hover
bd5e83071497d78146c7bd2e4439e97a850a7881 test(core): enforce human-only refusals and zero delivery across legacy phone, vision, batch and web paths
3d4ee235bacdd8b5dcdac90f6f5bce7497ef70c5 Guard run retention with bound queue evidence and exercise sealed outbox and schedule ledgers
b0aeab7236bced5f4d67ee339993e12a54b2430e Align task-island regression tests and settings targets, localize safety and recovery strings in 11 languages
8ce878bcd8cb007cd74af59009d00c1a77cb5144 test(app): assert session-bound delivery, review-only recovery and private durable queues
ff9856f8f8d813247a7b4482983b278fc468c8c6 C10: keep private learning guidance out of external model prompts
a74a3aa944894f5931dedb4b1133b943626c5adb Verify rollback APK bytes locally before promoting a Dev OTA generation
6f83d38a58d9287048d37b5a99e365691c971ae0 Verify the pinned public APK stream against the signed build and roll back on failure
73d24e5cf947dc5e9309cd91284a3064ff86ad3e Exercise the real atomic OTA publisher and workflow guards instead of obsolete shell markers
16d54b5b45222d18f4c374da6a771fb363a1c2b2 C10: page trainer trajectories and metrics over the same half-open terminal UTC window
4dd4739b16aee23c9e30fbff896a222ff9ef9c0a Document live download and rollback checks for Dev OTA
e714069016e165c211d298e13396b4f05b178c4b C03: bind a single residual cancellation to its protocol, lock epoch and verified terminal receipt
6570536ab50ac6e4ba145656c3c44fc753d66706 C04: bind protected detour BACK to witnessed task, window and fresh native return
f5c0b095a90a59b579eff2a5ec1c0d1fbed05c4b C01: roll pre-signing Gradle compile caches independently of native inputs
c4ba76c24498c331a15e437d0d1a33e4bb936501 C10: bind daily draft admission to verified Shanghai windows on both trainer reads
e20836062e6886853418c2decab11282f33e1f04 C03: report one lock snapshot and preserve uncertainty for consumed tickets
03fa6b2f151b1bb71b06eff318ff05969ea3dde6 test(core): exercise both offline rescoring reports with isolated evidence
f9d7b26377a9bdad549618aacdfa02f7d5d9e87f C07: probe authorized secondary entry and hold before primary fallback
9bf867db4e6c3d1bbe3cc94d75e42f58fb73bdfb Pin protected hot-reloaded planning guidance to each live V2 decision
4ea7a9b241e7a5d93b9fa4572877f57541b23b34 C03: fence the lock generation before speculative Plan V2 cancellation
30c40200b886e2bbb069b044c67f30f4124e09ed Align prompt recovery acceptance with the owner’s current specification
3e1e2ed33775b8e1afd287e272b5df34a7a436d5 C05: do not turn unreadable terminal proof into verified completion
deb5ffc20378a70cb5d54954564b1cdafd969bd0 C05-1: rotate live durable sessions atomically without resetting logical steps or rearming writes
68569402786eb9531d07a6043ab163b4fbc73204 C03: require negotiated cancel fields and reject cross-task idempotency replays
8de5633afcdaf5358948e9727c06cfa951ba173c C10: attribute private training receipts to checked device evidence and collect deduplicated UTC windows
a8e922ef6766a4c66a002c732504c34f404a4ae2 C07: permit a fresh primary observation only for an unissued public cross-app launch
566018f5e46adc71a3f7911efa04b4fd81abf40f Exercise the real model HTTP wire without exposing recalled private training
bfe22dea07a59a58cfaa38d4537b1ff23c25aa9b Stamp and verify the full source revision inside the signed Dev APK
ef760ba024a5c1549acf17090b2ae20dd6d3f8f0 C10: bind daily review approval to the stored proposal digest in the Trainer transaction
6b0def83ed161bdb7aa9003202a846be61c08f43 C03: retire authenticated VC88 residuals from VC89 without granting resume or preflight
b9bf5aa5e9e7b10798b6f19a35a747d607787ef0 Allocate increasing device lock epochs atomically across tasks and preserve migrated tenants
dae97a05a79168c75e0c5d513a36b55d10d7fcda C10: exercise legacy limits and device-reported burst failures across session rollover
42ae1d4cf127fdb92bcab46e854fdfb096ef500a Test privacy on the primary and compact alternate model wire
846476853e2f46b43105aa6345dec104510ff049 C10: keep exhausted budgets diagnostic and penalize only confirmed ineffective navigation
02b12e7a906ddeef05e3fb1eaa66b5a927a87fdd C09: guard reviewer and public lookup HTTP requests against private training leakage
2677fd3bf14340fb59d8a89be03d899579723826 C05: withhold verified completion for explicit counted effects without bound outcome evidence
0542081c248d6e7f29f00570210d7e657e40e63d Ops: exercise scoped audit and review CLIs with real witness, consent and publication checks
4aac87deca9cecd5369751b670fafa5954418138 C10: stage an opt-in private daily producer with bounded Shanghai scans and no automatic review
```

## 8. 请独立反证

我是 OpenAI Dot，负责源码整改与取证，不是机主。请先独立列要求，再逐项标记本地、线上、真机的证据级别，尤其检查 C05-2 数量、C10 当日审核和误归因、SQLite 只读检查与真正备份的区别、旧 VC88 对比与未发布的新版本。若反对 HOLD，请给明确条款、可独立核实的受信正向业务回执和具体推翻理由；若发现新问题，请给最小反例与能区分通过/失败的验收步骤。不要把复述和迎合当做验证，不批准发版，不要求真实任务、密钥、日志或屏幕。你没有直接读取私有仓库/现场，就如实注明。

## 9. Gemini 独立复审回执

- 已在既有 Mika 项目对话送达附件 `MIKA_FINAL_EVIDENCE.md`，送达稿 SHA-256 `16c7e71176446f6dd09a19a4f6f872ba8dc26f1cf03c2c2f2c44c4e17e6c7e38`。Gemini 返回完整复审意见，结论继续 HOLD。它未独立访问该候选的私有源码、原始测试文件、VPS 或手机，不把同意当作现场签证。
- Gemini 质疑 C05-2：用语变化可能绕过识别，多个点击也不能证明多个真实交付。现有正向业务数量仍缺真实生产者；不能把同一任务的旧 UI 接口回执或 M03 事实计数补作业务证据。它另要求对消费写票后丢回执、重启和恢复不重放做专项故障注入。现有“手工插入已消费态投影”和同进程旧票号回归不能代替该用例。
- Gemini 质疑 C10：窄自动扣分条件不能证明所有灰度卡和策略的劣化回滚；本地日窗、审批摘要、去重与实时 VPS 日程分别计。C12 的资源 Ed25519 与 Android Dev 签名分别计。
- 现场回执边界：线上 404 来自旧版本直达 origin 的 OTA mirror GET `/mika-relay/ota/latest.json`，不是新 Relay 的 `POST /api/v1/auth/challenge` 发版验证，两条路径不能互相推断。旧 Relay 的只读 `quick_check=ok` 本身不证明备份或新版运行；另有后续独立的旧版备份演练回执，见附录 10。
- Gemini 提议的 Dev 手测最小集合与机主的“全量先修”不是同一个授权。整改以机主顺序为准，未放行发布。此文档后的仅台账提交不是构件 Git SHA，`MIKA_V4.4/release_manifest.json` 不为未发布候选填写实物数据。


## 10. 复审后的两项补证（不改变 HOLD）

1. **旧 Relay 已完成真实在线一致快照和隔离恢复演练。** 旧二进制 SHA-256 `735f7a75e77bd39a6da4497f1db9e123811f641625fbd3231454b32d18817c16`，SQLite 一致快照 SHA-256 `5600fd3226bc092e66201f3d69b9cc7c9cebbc66388811c64ab03744f39bb563`。静态核验工具检查 source、独立新副本约束和已保存快照均为 `ok`。现库与快照、快照与另建恢复演练副本各对账：用户 4→4、设备 4→4、租户 2→2、任务 238→238；相关比较字段均零缺失、零变化（任务比较身份和归属，不要求合法业务状态永不变）。旧 Relay 的运行进程和可执行文件未替换、未重启。演练从未将副本覆盖到生产；真实换版前仍需新鲜快照。新进程、challenge、公网 APK 和手测状态不变。
2. **补跑真实 Relay 进程级丢回执回归。** 产品代码仍为上文冻结候选；新增独立 Go 测试，本地集成提交 `5a214e5f2672d51d5bd27073bb551020b4b6dec9`。使用正常 P-256 注册和鉴权、真实 HTTP handler/SQLite WAL。两类写票（tap/input_text）均在独立 Linux 测试子进程中消费许可并模拟一次本地效果；进程以 86 异常退出，无回执、无正常关库。重开后设备锁 BUSY、效果 UNKNOWN；状态只接受补回执，五类旧票/重规划/跳步/修订请求均 409，只有已核对的 open_app 在账本，未重发、未假称完成，quick_check=ok。普通和 race 两类都通过。普通日志 SHA-256 `e3dc35a62a5b4aae6921f5b31a332dd61b4fb2b8eb5902a6135f534fdeff7640`，race `118b7ff5adcee726f7911ac7eff7cc8122ec47dd1ec3ec41779d9cf3ae6d8aab`。没有真实 Android 进程强杀、没有真实外发；也没有据此把用户要求的数量写入判通过。
