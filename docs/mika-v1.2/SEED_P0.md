# Mika · 零经验冷启动 / P0 外部种子审查

**2026-12-12；基线 `86ddf9f6`；本批离线目录代码 `79d6e383`。** 本文是公开来源审核、离线转换和后续真机验收的交接，不是放行书。公开样本既不是真机回执，也不是 Mika 用户的经验、训练授权或可以直接执行的脚本。

| 需求 | 已取得的材料或实现 | 不能据此声称 |
|---|---|---|
| MIKA-SEED-001 | 固定提交的 M3A 原文件、许可文件；分段审查，保留 2 类结构观察 | 已采用原提示词、许可覆盖所有衍生内容 |
| MIKA-SEED-002 | 固定提交的数据卡、全部目录名及 8 个训练轨迹 JSON 的有限抽样 | 全库审核、教师信号验证、Mika 真机成绩 |
| MIKA-SEED-003 | [索引](../../companions/relay/internal/seedcatalog/sources.v1.json) → [有限枚举、哈希来源及确定性投影](../../companions/relay/internal/seedcatalog/catalog.go) | 任意来源自动导入、自由文本注入 |
| MIKA-SEED-004 | [独立只读输入边界](../../companions/relay/internal/seedcatalog/sources.go)；与私库、运行引擎物理分离于依赖图 | 异进程/系统权限强隔离已实测 |
| MIKA-SEED-005 | 初始索引、版本化审阅视图 0/1/2；最多 6 项候选，发布数恒 0 | 已部署、已授权复用、训练过本地模型 |
| MIKA-SEED-006 | [模型兼容性矩阵](SEED_006_MODEL_COMPATIBILITY.md) 与对应 [字段约束](SEED_006_MODEL_SCHEMAS.json) | 真实模型已调用；结果 NOT_RUN |
| MIKA-SEED-007 | [受控真机成对方案](SEED_007_DEVICE_COMPARISON.md) | 真机已执行或产生正收益；结果 NOT_RUN |
| MIKA-SEED-008 | [外部固定摘要校验、更新提案与撤销优先回退](../../companions/relay/internal/seedcatalog/journal.go) | 运行时分发已开启、已有独立受信的线上防回滚服务 |

## 冷启动与拒绝矩阵

冷启动的必要条件是**不依赖经验也保留原本可用的安全路径**，不是先下载种子再给设备执行权限。静态对照基线：`control_tasks.go:v1SettingsRead` 先限制单包和契约，`general_router.go:loadTaskContract` 的 v1 通用只读合同限定 Settings、`observed_v2` 与步数/时限。`control_step.go:selectStepAdvice` 缺少有效授权时可回到没有历史经验的 `assembleAdvice(scope,nil)`；该函数仍可能带固定安全或已到目标页约束，不能据提示非空就认定命中种子。`golden_fast.go` 仍关闭。这里不改真实判定或接线，不把审查包编进 Relay 主程序。

| 条件 | P0 行为 |
|---|---|
| 无学习历史、无外部包或模型不适配 | 只使用现有经过授权的 Settings 只读基础能力。`base` 不读索引、凭据或日志，无候选、无外部建议；不能承诺任意目标必能完成 |
| 无任务授权、敏感页面、证据不齐、状态过期 | 继续由现有守卫拒绝、暂停或未完成。缺少经验不是放宽条件，也不能改派设备信息 |
| 外部包损坏、未知版本、审阅头丢失或撤销 | 审查命令非零退出，不输出部分结果，不自动重建。外部可用量为零，不阻断 STOP、报告或已独立获准的基础读取 |
| 私人经验存在 | 仍由原有目的、设备、租户、版本、页面、撤销与授权校验决定；外部目录不读、不写、不回退到他人经验。实验 A/B 必须另外证明私有辅助已关 |
| 出现候选、试验计划或审阅通过 | 不产生模型请求、工具调用、发布权限、用户授权、脚本、APK 或私库记录。真实启用需要新的设计审查及独立授权 |

## 001/002 · 实际取得的公开材料

### 来源、范围和取舍

- [Google Research / AndroidWorld 的 M3A 源码](https://github.com/google-research/android_world/blob/55ddaf5edc6f6c25673aed343907d5b9dca66f84/android_world/agents/m3a.py) 与 [对应许可](https://github.com/google-research/android_world/blob/55ddaf5edc6f6c25673aed343907d5b9dca66f84/LICENSE)。逐段核看动作选择、指导和总结区间；文件头为 2026 The android_world Authors、Apache-2.0；仓库另列的 MiniWoB HTML 许可不扩用到这里。只记录 L109–112 关于可见性与列表差异、L172–196 关于前后观察差异的结构概念。拒收其中任意输入、密码、剪贴板、跨应用记忆、索引点击、截图回传、自报完成、无观察即推定成功等能力或假设；没有执行下载代码。
- [UI-MOPD / Uni-GUI-OpenMobile 固定数据卡](https://huggingface.co/datasets/UI-MOPD/Uni-GUI-OpenMobile/blob/774eb20f97724bf64faa9e66b1572f05b1688e38/README.md) 与[同版目录](https://huggingface.co/datasets/UI-MOPD/Uni-GUI-OpenMobile/tree/774eb20f97724bf64faa9e66b1572f05b1688e38)。卡片标注 Apache-2.0，称其为 AndroidWorld 来源、用于 UI-MOPD 的数据；[原论文](https://arxiv.org/abs/2607.04425v2) 区分所收集轨迹与训练时学生访问状态上的教师指导。因此标记为**蒸馏研究所用公开轨迹的结构样本**，不是已验证的教师分布、逐步正确标签或 Mika 权重训练数据。上游标签不能代替对应用内容、截图、个人信息、第三方权益和再分发资格的独立审核。
- 未取截图、模型权重或视频；未复制上游源码、提示词、轨迹正文、推理文本、输入参数或控件坐标到仓库。只留自主整理的非执行字段和哈希。后续若拟分发任何原文件或改编材料，先核对适用许可全文、作者与 NOTICE、修改标记及第三方权利，不因公开可下载就默认可用。本次不授权此类分发。

### 抽样可复核性和污染结论

从 HF 固定提交的 tree 接口按分页原顺序取 1000+1000+642 个顶层条目，滤去 2 个非目录；目录 `path` 以 LF 连接且末尾也加 LF，UTF-8 无 BOM。目录名按大小写敏感的 `_(NotesRecipeIngredientCount|NotesTodoItemCount)$` 匹配 90 条，取前 8 条的 `<episode>/task.json`。这是刻意检查「计数类名称是否意味着安全只读」的窄样本，不是随机样本。8 份共 191,295 B、93 个步骤、同一 Joplin 包，只做结构与污染风险审阅，无图像判断。目录名不进入生产目标白名单。

| episode 简号 | 步骤 | type 次数 | answer / terminate 次数 | 缺失 step 序号（从 0） |
|---|---:|---:|---|---|
| 1021 | 12 | 2 | 0 / 1 | 无 |
| 210 | 5 | 1 | 1 / 0 | 无 |
| 217 | 13 | 3 | 0 / 1 | 无 |
| 222 | 21 | 1 | 0 / 1 | 无 |
| 254 | 11 | 0 | 0 / 1 | 无 |
| 256 | 10 | 1 | 1 / 0 | 8 |
| 307 | 16 | 4 | 0 / 1 | 无 |
| 310 | 5 | 0 | 1 / 1 | 3、5 |

原记录 `data[*].step` 对照相邻差值，按 `plan.arguments.action` 计数，`train_test` 与 `is_reviewed` 逐步核对。全部标为 train 和 reviewed，仍有 2/8 断号、6/8 出现文本输入；2/8 只有回答无终止标记，5/8 有终止无回答，1/8 两者都有。输入可能只是搜索，终止不必然错误；此处不足以推断写入、成功或失败。8 个原始 SHA-256 不重复，未做全库语义去重、画面核实、端到端对账或完整隐私扫描。**8/8 排除出可执行知识和效果评价集**，不拿公开训练样本考核其自身收益。

### 文件核对原始记录（不是测试通过）

重新读取固定 HTTPS 上游，字节数和 SHA-256 逐项与本地索引比对。下面 12 项中 11 项为公开原文件，`directories` 为上述目录名规范化串而非上游单独文件。索引本体 `sources.v1.json` 为 4,044 B，SHA-256 `447e7be8162c6e8fda95f708b4be4d12341e9c7a22f7e9d03fb8c9a9cadfc46b`。此记录仅为一次普通哈希核对，非 CLI 运行、服务验收或密码学来源签名。

```text
PIN_OK prompt 25454 672f96be7073c7fc35e0e7810d1ba7d0e277e639c4abc16e572480f95daa564d
PIN_OK license 12664 b09fcaf4fbc265223c2479c410beef2b98c5e687c78ecedf3452aa12ffc465f1
PIN_OK card 3974 3ac1e8c3b57cf43297a1b4487a621fc8920c0983d62ffa13e468d3a5a3dfcf72
PIN_OK directories 89770 d506695927f3a02b6bd1ab327ed09605c711bdffd618798627d3c103265d5209
PIN_OK split1_1021_NotesTodoItemCount 22556 ce656ad7f4d7617abc45aa2b5558a7d9bdaca5a74eb3b70b06a2be9bc5d4cbbd
PIN_OK split1_210_NotesTodoItemCount 10434 e2da07350dd95aba322d633d0b2d92989b8fa3120c91cd8d122dba6d1f5121a4
PIN_OK split1_217_NotesRecipeIngredientCount 26101 8b5c217997e487ff55ba5a8f97db28ecd5cbaaf50243b1692120883c51bd1dcd
PIN_OK split1_222_NotesRecipeIngredientCount 41845 f1ad52fd695cba06b5856896bd121060199415bdb54b81d498e13f62ae847907
PIN_OK split1_254_NotesRecipeIngredientCount 23004 ecaa109ed9c11672dcfa2f00bac8422e4a0c9947917837ae5e51e549cd0834f5
PIN_OK split1_256_NotesTodoItemCount 24069 e63aa5b626c41b0b21e7c2b240a5dc5c458823aa7a54361fd83cd413ff612cd7
PIN_OK split1_307_NotesRecipeIngredientCount 32422 b317d045ab76f86e57dca427528ca7109331f9567cc5a67dcc124cd3f2a4fc3c
PIN_OK split1_310_NotesTodoItemCount 10864 ae9298cd7fa743c2fedf3493488376d867a681230eebbe2d1c6e8b6b40038ac4
```

### 交叉复核（001/002/004）

独立复核者另行读取同提交的 11 份文件与 3 页目录（去非目录后 1000/1000/640），确认选样顺序及 12 槽长度和摘要一致；93 个 step 的 train、reviewed、use 标志均为真，输入标签共 12 次；唯一导入方为 CLI。复核未授予任何使用权或功能签收。外部数据不得成为用户真实行为的标签，未经独立设备证据不得用作正轨迹。

## 003–005 · 离线规范化和隔离

### 单向数据模型

1. 人工复核来源和许可后，在受控的工作环境中仅将上述计数、页码、原件哈希、修订与范围写入索引。**不是通用爬虫或模型自动转换器**。原始字节复核通道只流式计算长度和摘要，不解析脚本；导入通道仅比对已评审索引的固定字节。所有摘要必须由受信代码/复核记录确定，不能从未审核调用方同时取得源及预期值。
2. 索引投影为 `seed:<lineage>:<concept>`、独立修订号、命名空间、源修订、有限概念、来源摘要集合、`candidate`、`offline_review_only`。固定输出顺序；证据指向原样本 SHA，提示来源附行号。审阅视图 0 为空；视图 1 仅两类提示结构概念；视图 2 为二者加四类风险计数。视图是目录版本组合，不是历史发布记录。
3. 外部命名空间唯一为 `external_public_review`。数据结构无租户、文本载荷、URL、设备标识、用户偏好、动作参数、权限、执行目标、提示词槽或跨库导出引用；也不接受来自租户的订正回填。无数据库、密钥、网络、APK、模型或工具依赖。禁止把 CLI 输出当作 `control_candidates`、`golden_trajectories`、授权表、提示词或 Android 指令导入。离线工具须在无生产密钥、无私库访问权的环境运行；包边界不是操作系统隔离。
4. 在当前索引上，按源码投影定义可得下表；列出的是**源结构和静态换算**，不是已执行 CLI 的日志。

| lineage | concept | 证据范围 | 使用界限 |
|---|---|---|---|
| android_world | visibility_vs_listing | m3a.py L109–112 | 审阅可见性与列表差异 |
| android_world | before_vs_after | m3a.py L172–196 | 审阅前后状态差异，不继承「无变化即成功」假设 |
| uni_gui_openmobile | step_ordinals_with_gaps | 256、310 | 仅离线数据质量 |
| uni_gui_openmobile | input_in_count_family | 1021、210、217、222、256、307 | 仅离线数据质量 |
| uni_gui_openmobile | answer_without_termination | 210、256 | 仅离线数据质量 |
| uni_gui_openmobile | termination_without_answer | 1021、217、222、254、307 | 仅离线数据质量 |

### 编译/审阅交接

独立工具入口为 [cmd/seedcatalog](../../companions/relay/cmd/seedcatalog/main.go)。在 `companions/relay` 目录单独构建 `go build -trimpath -o <隔离产物路径> ./cmd/seedcatalog`，不作为 Relay 启动参数或服务部署。命令下表为接口，不是执行回执；标准输入按字节传输，不经过会改换行/编码的文本管道。

| 命令 | stdin | stdout 和边界 |
|---|---|---|
| `base` | 无 | 只读无种子摘要，0 候选，无任何任务授权 |
| `verify <slot>` | 限定公开原件，slot 为 prompt、license、card、directories 或八个完整 episode 名之一 | 正确时仅 `PIN_MATCH_ONLY`；最多读该对象预期长度 + 1，单对象上限 96 KiB |
| `bootstrap` | 精确 `sources.v1.json`，LF 含末行换行 | 输出空事件链，仅**首次**建审阅提案；禁止丢头重建 |
| `inspect <独立固定的现行头 SHA-256>` | 当前规范事件链，最多 8192 B | 返回审阅序号、来源处置、候选与永久零发布；非执行票据 |
| `propose <现行头 SHA-256> <事件>` | 同上 | 返回追加事件后的规范字节；不写文件、不修改现行头、不执行生效 |

输入不符、未知槽位、新增字段、重复键、异常顺序、正文、旧索引、链摘要不符、超大输入或未知事件均拒绝；输出固定错误，不回显内容。审阅者只在退出码 0 时采纳完整输出；禁止把计算出的当前文件哈希自行充当独立可信头。

## 008 · 更新、退化、撤销与回滚

- **审阅事件**：`review_prompt` 仅 0→1，`review_combined` 仅 1→2，`rollback` 仅 2→1 或 1→0。`degrade_dataset` 或 `revoke_dataset` 从组合撤下全部数据集结构候选；`degrade_prompt` 或 `revoke_prompt` 退至零。两条谱系均为正常→退化→撤销或正常→撤销，退化也不能原地复活。回退追加记录而不删除历史，任何已退化/撤销谱系都不能通过低版本重新选择。最多 128 事件，为降级/撤销和回退保留末 6 个位置。
- **更新**：当前包不存在热拉取、`latest` 信任或自动发布路径。来源修订、许可、范围、格式、目录顺序或内容变更时，原件核验不通过，不得覆盖现有包。新版本另行核实固定 revision、重新审核受影响来源与重复/污染、更新转换规则和清单摘要、递增变化的概念修订。跨索引迁移前须把撤销与退化按来源谱系及内容摘要作并集，防改名重入；本版禁止直接重放其他清单的事件链，未实现或无法证明上述迁移时保持外部禁用。
- **失效条件**：许可争议、污染证据、越权或隐私异常应立即停止相关实验并提出撤销；格式/布局漂移、效果下降、可见性与结果证据不一致先退化隔离，待独立复审。目录回滚只撤回外部候选，不恢复旧权限、旧租户授权、被撤销知识或已发送的数据。
- **信任前提**：工具只输出评审提案。若以后持久化，受控管理员须独立保留当前摘要和序号，以旧头比较并交换方式原子换头，拒绝并发分支覆盖；同一备份同时恢复旧链与旧摘要，本工具**无法独立检测**。不存在独立水位或安全审签时，不接运行时、不接受发布。本批没有创建信任根、写生产文件或碰既有审批记录。

## 未实测事项

真实模型、真实设备、有/无种子对照、发布与撤销故障演练、跨版本/跨租户运行、线上内存与回滚恢复均未在本批触发。若后续为对照试验实现映射，必须经**另外授权和安全复审**，不得将候选事实、风险计数、原材料、轨迹或自由文本直接拼到模型请求里。禁止让来源变化、试验计划或模型响应打开外部执行权限。
