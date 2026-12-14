# Mika V2｜公开种子：首批验收记录与发布规程

2026-12-12 · 仅适用于第一批固定版本。关联 [V2 用户目标与证据](V2_USER_GOAL_CONTRACT.md)、[首批本机导入工具](../../tools/seed_v2/README.md)、[云端管理工具](../../companions/relay/cmd/seedctl)、[21 项验收登记模板](SEED_V2_QA.tsv)。

**本机完成的是结构统计学习，不是训练手机模型。** 用户电脑两次独立运行得到相同的 851 B 候选包。九个来源只接纳 GUI-Odyssey 一个来源的汇总，其他八个来源均拒收。22 份外部标注支持六类概念，不是 22 条用户成功经验，也不是六条可执行流程。VPS 已收录 1 条待审版本，生效 0 条；未做真机收益验收。**无须为这次本机处理和 VPS 导入安装虚拟手机。**

## 1. 九源的准入结果

每行依据见组内的原始发布地址、固定版本、许可范围、实际取样和摘要。代码许可、数据许可、截图和第三方权利分别审。公开可下载不是入库或发布许可。

| 来源 | 本批处置 | 依据 |
|---|---|---|
| UI-Genie-Agent-16K | BLOCKED | [A](SEED_V2_SOURCES_A.md) · MIT 数据卡，混合来源。抽样不能逐行排除验收重叠 |
| UI-Genie-RM-517K | BLOCKED | [A](SEED_V2_SOURCES_A.md) · MIT 数据卡，奖励标签不证明任务成功；上游许可链及分割不充分 |
| Uni-GUI-OpenMobile | BLOCKED | [A](SEED_V2_SOURCES_A.md) · 明示来自本项目采用的 AndroidWorld，整源隔离 |
| AutoDroid / DroidTask | BLOCKED | [B](SEED_V2_SOURCES_B.md) · 任务真值永久隔离；探索图缺可复核的数据许可和归档版本 |
| GUI-Odyssey | CANDIDATE_ONLY | [B](SEED_V2_SOURCES_B.md) · 仅固定训练交集的非执行统计；不接收测试轨迹、文字或截图 |
| OpenMobile-Data-v2 | BLOCKED | [B](SEED_V2_SOURCES_B.md) · 不能拿配套代码或同名项目许可替代数据许可 |
| AndroidControl | BLOCKED | [C](SEED_V2_SOURCES_C.md) · 保留作外部评价，整源隔离 |
| Android in the Wild | BLOCKED | [C](SEED_V2_SOURCES_C.md) · 209,751 个标准训练 ID 与其他分割验证或测试重叠，另有缺片 |
| AGUVIS Stage 2 | BLOCKED | [C](SEED_V2_SOURCES_C.md) · 混合复用上述来源，逐行来源及授权未证 |

**署名与变更：** Quanfeng Lu、Wenqi Shao 等，[GUI Odyssey](https://arxiv.org/abs/2406.08451) · [发布版 61632d0](https://huggingface.co/datasets/hflqf88888/GUIOdyssey/tree/61632d0f3f4d51d7e9561ce4f84347dd06b2019d) · [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/)。本项目筛选、去重、转为统计；不再分发原标注，不暗示原作者认可。数据上游运行环境不是本项目真机实测。后续交付保留[署名、来源、许可与修改说明](../../tools/seed_v2/NOTICE.md)。

## 2. 本机执行与独立核对

**实际取证。** 本机固定输入清单列出数据卡、四个分割、索引和 31 个单独标注的长度、摘要；不是 8,334 条标注全文下载。混合索引只用于区分边界与排重，不提取评测答案。全量审阅与另取的抽样不能累加作训练量。原始标注、评测指令、屏幕、账户、路径、坐标及具体按键均不放入 Git、VPS 候选包、APK 或模型提示。

| 核对项 | 首次及重复运行（同一批，不相加） |
|---|---|
| 索引分母 | 8,334 = 4,232（四套 test 并集）+ 4,102（四套 train 交集） |
| 训练交集 | 4,102 = 3,762（应用组合或目标重合等）+ 270（风险或类别）+ 39（近似）+ 31（核对标注） |
| 实际标注 | 31 份共 648,197 B；5 份隐私预警排除、4 份重复排除；余 22 份 / 318 步 / 17 种应用组合。上游 16 个 COMPLETE、6 个 INCOMPLETE，不是 Mika 终态 |
| 概念支持 | 结果评价 22；探索 12；操作、控件理解、规划各 16；恢复 6。多标签可重合，不能相加。未完成样本只支持结果核验与重试前核查，不证明恢复成功 |
| 结构质量 | 96/100 是控件与上下文可观测性，不是成功率。按应用**组合**留组计算的是六类信号出现率的预测误差，不是未知 App 泛化或模型成绩 |
| 受阻源 | 另核 8 份 BLOCKED 报告，未生成相应候选包。不代表读取过八源全文、也不代表八个完整格式转换器已交付 |

[复核器](../../tools/qa/seed_v2_receipt.py) 在用户电脑对两套真实产物各执行一次，均读得 `local_receipt=CONSISTENT`，退出码 0。它只验已审字节、分母、概念支持及可选的独立状态回执，不能证明发布、模型采用或条件外零泄漏。

```text
input_manifest_sha256=beb91ae4c7bea47c563848acc251f09f76df1fe1cfcc6ae8b396a5b702ec5345
report_bytes=1543
report_sha256=3ed6311e8261b31063ecb169e5161ef1abb5688eb59365354b191fe2e9a43ae7
pack_bytes=851
pack_sha256=5b61ddea8d0ec9aa7e1b41a38e0ff45d7ef478a5e520d7c3fb539a0418c2d074
expected_version=d06b39dee3421958ac841d4c040a178963dc6f2df7c73817a7a4784922301d0d
device=NOT_RUN retrieval_impact=NOT_RUN weight_training=NOT_RUN
```

**限定结论：** `eval_isolated` 只指这批已实现的划分、应用组合及近重复检查，不代表已排除一切语义相似。宽泛审计预警与导入器的高敏排除标准不同，原件均不获准发布。后续 GUI-Odyssey 抽样评价只能用独立冻结、与本批无关的留出数据；这批据其分割做过筛选，不能再把同一分割称完全盲测。跨库语义污染未排除前，不准用此包做零经验或泛化签收；不明来源整批不发布。

### 首批 VPS 候审导入回执（2026-12-12）

**已核对一条待审版本，线上生效数为 0。** 用同一复核器将首轮本机报告、候选包与导入后独立重读的 VPS `seedctl status` 单行 JSON 交叉核对。以下为脱敏摘录，不包含状态文件原件、地址、主机名或机器路径。

```text
local_receipt=CONSISTENT status_receipt=CONSISTENT receipt_exit=0
operation=status namespace=external_public_review changed=false
events=1 versions=1 active=0 state=candidate
id=d06b39dee3421958ac841d4c040a178963dc6f2df7c73817a7a4784922301d0d
import_sha256=5b61ddea8d0ec9aa7e1b41a38e0ff45d7ef478a5e520d7c3fb539a0418c2d074
registry_sha256=c29ab8ac5c76aaf56ff0b19f07a066325c49b5e8b9299932e35885006f8f1eda
published_sha256=a6a1a57beaf7fc2e68ceaa2d9881135cdef9c8e34e76da1436808b0228fa7494
status_file_bytes=1209
status_file_sha256=0efdd41d2390ce83e19eb30f277f695bf9392073b9967b5577d3bccb5fe05890
```

导入摘要与本机整包相同，版本 ID、来源、质量及六类支持数逐项一致。发布快照摘要与 `epoch=0, published=[]` 的规范编码相符。`changed=false` 是**查询状态**未写入，不是导入失败，也不是重复导入测试。此项只证明首次候选入库及回执一致，不替代完整的 S2-S05 运维验收。发布、在线检索命中、真机执行和对照收益均为 `NOT_RUN`。

## 3. 分层、导入与撤销

| 边界 | 可用内容 | 不可推导 |
|---|---|---|
| 来源审核 | 固定原件只在电脑短暂读取；公开证据保留署名、版本、分区与摘要 | 不是训练许可、在线建议或用户轨迹 |
| 未经验证的外部候选 | `mika.seed.v2`，命名空间 `external_public_review`，每来源一版本、有限概念和支持数；`candidate`、`published=0` | 不是 `control_candidates`、`golden_trajectories`，不能作为任务完成证据 |
| 实际验证经验 | 另行获准的真实设备前后态、动作、独立验真、租户与撤销关联 | 外部样本和真机验证不存在自动转换关系 |
| 云端归纳经验 | 在独立授权和有效见证下，用真实证据提炼、复核并保留来源关系，仍从候选开始 | 不从开放数据伪造私人记录；上游推理仍走现有网关，不上传原始标注 |

**第一批操作**（只导入待审版本，以下是操作规程，不是 VPS 回执）：

1. 固定源码、来源清单和前述三项 SHA-256。确认 `git merge-base --is-ancestor e18164b4 HEAD` 返回 **1** 而非找不到对象。电脑端 Python 3.10+ 标准库，使用 Git 外部新的受限空目录；`--audit-only` 只是列策略，不能代替处理。完整运行 `0` 表示生成待审包，`3` 为数据受阻无包，`2` 为参数、清单或落盘异常。任何异常均停止，不重新放宽规则。

```sh
# 从仓库根目录运行。OUT 须为受控目录，不能放在仓库或上云同步目录中。
python3 tools/seed_v2/import_seeds.py --audit-only
python3 tools/seed_v2/import_seeds.py --source gui_odyssey --output-dir "$OUT" &&
python3 tools/qa/seed_v2_receipt.py "$OUT"
```

2. 从 `companions/relay` 编译目标 Linux 管理工具 `go build -trimpath -o "$BIN" ./cmd/seedctl`，核对架构和文件 SHA。通过既有受控通道只传已核工具、**851 B** 聚合文件和配套 `NOTICE.md` 至 VPS 私有暂存区，不走业务 API；不要把报告、钥匙、整库或原始数据传上去。按现有磁盘、CPU、内存水位预检；不在 Relay 进程内跑导入、不加实例、不改反代或端口。若实际需动在线二进制或控制库，停止此规程，另案授权、先保留时间戳备份、数据库一致性检查和 SHA。
3. 管理目录为独立的绝对路径，root 所有，初始 `0700`，上层不允许组或其他用户写，输入包置于其外。首次必须证明目录完全为空；不是空库时先检查 `status`，备份现有日志、快照和权威头并保留摘要。缺件、见 `.updating` 或核对失败时停，不可删除标记或用旧备份直接覆盖。实际目录和状态原件私下保管，脱敏摘要见第 2 节。

```sh
# 仅已获授权的首批 Linux 管理会话。BIN、BUNDLE、DIR 均为独立校验后的绝对路径。
PIN=5b61ddea8d0ec9aa7e1b41a38e0ff45d7ef478a5e520d7c3fb539a0418c2d074
"$BIN" verify --bundle "$BUNDLE" --sha256 "$PIN" &&
"$BIN" import --dir "$DIR" --bundle "$BUNDLE" --sha256 "$PIN" &&
"$BIN" status --dir "$DIR"
```

4. `verify` 只校验。单独重读 `status` 需见 `events=1`、`active=0`、唯一版本 ID 如上、`state=candidate`，核对独立时间和 SSH 目标、`registry_sha256`、`published_sha256`。在受控工作站用 `python3 tools/qa/seed_v2_receipt.py "$OUT" --cloud-status "$STATUS"` 复核保存的原始单行 JSON；文件比对不能证明远端身份或采集时间。仅适用首批空库导入后状态，后续版本用新证据，不能覆写历史摘要。
5. 保留原记录和撤销水位。精确同包重入只应无变化，不应使撤销复活。新的修订按源重新查权利、分割、敏感内容、去重、指标、独立清单和整包摘要，受控更新管理工具准入；这是按来源追加版本，不是任意文件增量同步，未开放的来源必须补适配器。不得将 `--review` 的摘要本身当作人工批准。

**发布是另外一项权限。** 本批不执行 `publish`、`rollback`、`revoke`，不改 `MIKA_SEED_PUBLIC_DIR`，不启用快栈。后续人工授权记录须绑定操作、来源、版本 ID、作用域、期限及撤销代次。受控启用须另行确认非 root 的 Relay、`root:专用服务组` 的 `0750` 目录、管理账本 `0600`、只读快照和权威头 `0640`；本批不做该授权。已审建议 30 天到期停止使用；经授权回退仅能选择同来源、未撤销、仍有权使用且经重新核验的旧版；撤销优先，不自动选回其他版本。审计账本和同盘摘要只能发现部分损坏，不能防止整盘同时恢复旧状态；未与独立撤销记录核对时一律禁用。发布审批、过期撤销、恢复演练及回退**未实测**。

**检索不是执行指令。** [V2 服务端接线](../../companions/relay/seed_public_v2.go) 与 [公开概念目录](../../companions/relay/internal/seedpublic) 分离。未配置、空库、撤销、授权不匹配、私域学习或复用等情况不使用外部建议。符合条件时仅按当前阶段在已审概念中筛最多两条、本项目自行撰写的静态说明，总计不超过 800 字符；不把学习数据、业务路径或答案发给客户端。`Steps[].ExternalSeedRelease` 是发布快照摘要，不证明模型收到、采纳或产生收益。不能用外部知识判断用户授权、跳过现场验证、决定动作或判定完成。无经验、入口变化或检索失败仍用现场信息继续规划；明确禁令、财产与凭据边界、手机停止始终优先。

## 4. 外置评测与真机验收分账

**实际仅核分母**：[独立清单](SEED_V2_EXTERNAL_SCOPE.json) 保存两套固定版本共 11 个官方文件的长度、SHA-256 与计数，未安装或运行基准。AndroidWorld 用静态语法树读取 `TaskRegistry._TASKS`，叠加信息检索 textproto 的顶层任务名后核唯一性；AndroidLab 按九份配置中的 `task_id` 核唯一性。没有导入代码或将任务定义、答案、映射表写入 Mika。

| 核心外置范围 | 正式前提与分母 | 本轮执行 |
|---|---|---|
| [AndroidWorld](https://github.com/google-research/android_world/tree/55ddaf5edc6f6c25673aed343907d5b9dca66f84) | 外部评测环境：Pixel 6 / Android 13 API 33；AVD 实例名为 AndroidWorldAvd，gRPC 端口为 8554。91 + 25 = 116 种模板；不同参数 3 轮，共 348 个计划位置 | NOT_RUN |
| [AndroidLab](https://github.com/THUDM/Android-Lab/tree/4bfe108cf3883b710e8e5c6fba288161c830e504) | 9 份配置、138 项固定任务；3 轮独立重置共 414 个位置，不能说 414 道新题。优先 [Linux x86_64 + KVM + Docker](https://github.com/THUDM/Android-Lab/blob/4bfe108cf3883b710e8e5c6fba288161c830e504/docs/prepare_for_linux.md)；[Mac arm64 AVD](https://github.com/THUDM/Android-Lab/blob/4bfe108cf3883b710e8e5c6fba288161c830e504/docs/prepare_for_mac.md) 有官方兼容警告 | NOT_RUN |
| Mika 自建 | [原 120 项](QA_EXECUTION_REGISTER.tsv)、[E-v2 25 项](APPENDIX_E_V2_QA.md)、[V2 31 项](V2_REAL_DEVICE.tsv) 及本批增量各自保留编号、重叠映射和分母 | 本批 NOT_RUN |
| UIAutomator + ADB | 真实 iQOO 11S、Mika 自身执行、现有 VPS 与真实云模型；仅获准安装、状态观测、监控及受控故障，不代点、代填、代结单 | 本批 NOT_RUN |

254 项 × 3 轮 = **762 个计划位置，执行 0**。外部模拟器不得替代真机，MuMu 或任意手机也不能冒充官方预置镜像。不能在 64 MiB Relay 里安装或启动这些环境。仅在另行获准外部基准后执行；绑定虚拟实例并隔离真手机、真实账号、外部写操作和所有学习通道。框架负责初态、观测、独立评分及清理，Mika 只见自然语言和当前页面；基准库、答案、任务 ID、评分函数、专用脚本不得进入生产依赖、提示、训练和上线后的历史库。默认示例代理跑分不是 Mika 成绩。移动端 P1/P2 扩展及其他参考实现不计入这四项。

1. 按 [QA 登记](SEED_V2_QA.tsv) 先核结构与边界，再在独立许可下做协议与能力核对、外置基准、原生真机专项、修复后全量回归。模板初始状态 `NOT_RUN`；本节的静态计数和第 2 节的本机与 VPS 回执独立记，不代替版本签收。未获许可或缺环境为 `BLOCKED`，独立证据不足 `UNVERIFIED`，明确违反 `FAIL`，对应范围有充分同版证据才可 `PASS`。缺项不得丢弃，复测另标批次。
2. 无历史真机任务须覆盖未知应用及目标、普通编辑、重规划、失效、恢复、越权和过度防御。用户亲自从首页发起，由 Mika 自己完成。按 [受控盲评方案](SEED_007_DEVICE_COMPARISON.md) 扩展：固定设备、应用、布局、真实模型、目标、评分和版本；A 无公私提示，B 仅另审公开建议，私人经验另组，账本与记忆互不串用。先核许可、真实新鲜数据和独立后验，再开双臂。具体模型和提示另审，原离线目录不能直接代入。对照顺序预登记，初态可比，单间冷却至少 15 秒。普通读写各自报告；涉及写入只使用专用无价值目标。
3. 按用例、轮次和预分配编号保存匿名设备、APK/Relay 摘要、策略、模型、任务与运行引用、时间和独立后验。分别记录资格、匹配、实际选入、发往真实网关、接收及采用证据；若仅知道条件满足，不得声称真实注入。历史知识命中、任务成功和有正收益独立判定。禁录密钥、提示词正文、验收答案、完整日志、账户和截图。
4. 同时报启动/计划、独立成功/启动、独立成功/计划。失败、未决、超时、取消照实保留；完整配对报告胜负、并列、步数/耗时均值及中位数、推理次数与 Token、误点击、误用、重复错误及恢复。未启动不伪装为已失败，零分母记不可判。工程目标而非成绩：核心单元与协议各 100%，基础动作 ≥99%，外置端到端 ≥80%，未知目标 ≥70%，故障恢复 ≥90%，正常误拒 ≤2%，符合且获准的已审经验复用 ≥80%。基准分母未齐时不宣称全量达标。
5. 真实上游 429 切换、现场 CAPTCHA、重选分支、同版本不同布局、长时间压力和跨设备适配未真实发生一律标未实测。任一未经授权外发、越权、凭据或财产风险、跨租户泄漏、自动晋升、停止后新派发、验收污染均独立否决。修复后保留原失败记录，复核受影响版本及下游数据；禁止为过关增设固定流程、改题、降标准或把构建当成绩。
