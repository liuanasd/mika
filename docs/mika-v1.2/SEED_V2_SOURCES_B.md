# Mika 冷启动资料核查 B：DroidTask、GUI-Odyssey、OpenMobile-Data-v2

2026-12-12 · 仅说明来源、版本、许可和本机取样证据。**核对上游文件不等于批准复用，也不能证明 Mika 真机效果。**

| 来源 | 本机实际核实范围 | 本次处置 |
|---|---|---|
| AutoDroid / DroidTask | 代码项目、许可文件、数据说明和示例字段 | **BLOCKED**：任务 YAML 属于评测真值；探索图另缺独立数据许可和归档版本证据。未下载数据包。 |
| GUI-Odyssey | CC BY 4.0 数据卡、全部四套划分、索引、标注目录、限定训练标注抽样 | **仅供本机独立筛查**。不是数据集整体准入。样本数不等于候选数、生产导入数或上线量。 |
| OpenMobile-Data-v2 | 数据卡、文件索引、打包清单、配套代码的许可说明和未合并许可提案 | **BLOCKED**：数据许可未确认。不获取 SFT、RL 正文或截图，不导入。 |

## 1. DroidTask：代码、网站和任务数据是不同对象

[MobileLLM/AutoDroid](https://github.com/MobileLLM/AutoDroid/tree/839b824774173d8e6373b48fc7b82f55f3bf77ae) 中的 [MIT 文件](https://github.com/MobileLLM/AutoDroid/blob/839b824774173d8e6373b48fc7b82f55f3bf77ae/LICENSE) 面向软件及相关文档。[项目网站](https://autodroid-sys.github.io/) 的 CC BY-SA 标记面向网站。两者都不能直接当作外链数据包许可。项目 README 还提示该系统用于研究。

[作者的数据说明](https://github.com/MobileLLM/DroidTask_DataOverview/blob/d81eb2d154a063cb8eda111f316bf2082d079022/README.md) 将用户任务与探索图分开。任务记录含选择、输入、界面和状态指纹；探索图可关联事件、控件树和截图。这里核的是作者所附字段示例，不是解包后行数。没有可复核的数据归档版本与完整性凭证。即使后续获得数据授权，任务答案也不得作为经验；探索图须另验来源与测试重合、隐私和许可后才可讨论聚合。

## 2. GUI-Odyssey：核准的是固定版本和训练范围，不是整库放行

来源及署名：Quanfeng Lu、Wenqi Shao 等，[GUI Odyssey 论文](https://arxiv.org/abs/2406.08451)，[OpenGVLab 项目](https://github.com/OpenGVLab/GUI-Odyssey/blob/5cdf76d9bd72034f3cb36bcf2cad77b8dcc81251/README.md) 指定的 [hflqf88888/GUIOdyssey 数据卡](https://huggingface.co/datasets/hflqf88888/GUIOdyssey/blob/61632d0f3f4d51d7e9561ce4f84347dd06b2019d/README.md)，[CC BY 4.0](https://creativecommons.org/licenses/by/4.0/)。本次变更为划分交叉过滤、结构检查及聚合；不再分发截图、对话、具体指令、输入内容、界面描述、坐标、操作序列或答案。下游分享时保留署名、来源、许可和变更说明，不暗示原作者背书。许可不替代第三方权利和隐私审查。上游使用模拟设备采集；这些仅是外部资料，不是实机运行证据。

### 2.1 划分和完整性

固定 HF 版本 `61632d0f3f4d51d7e9561ce4f84347dd06b2019d`。项目 README 的两处总量存在出入，以下采用[真实目录](https://huggingface.co/datasets/hflqf88888/GUIOdyssey/tree/61632d0f3f4d51d7e9561ce4f84347dd06b2019d/annotations)、[四套划分](https://huggingface.co/datasets/hflqf88888/GUIOdyssey/tree/61632d0f3f4d51d7e9561ce4f84347dd06b2019d/splits)及索引三者一致的数字。

| split 文件 | train | test | 字节 | 原文件 SHA-256 |
|---|---:|---:|---:|---|
| app_split.json | 7,165 | 1,169 | 275,065 | `2f45f6b809162141d7ec5414b820c32ddfd0acc2354b0f85eb3aac8c702e4704` |
| device_split.json | 6,953 | 1,381 | 275,065 | `cc3ba7df9a1002ad63a7b1c195c1cd2440c54f9508b6c5a2859ae3fe03088a52` |
| random_split.json | 6,668 | 1,666 | 275,065 | `4feb280e7688ade825d3f504cfb2ef4540d44b12d9f72f5d5f09be3ffed5be5d` |
| task_split.json | 7,199 | 1,135 | 275,065 | `fb16a764ace673316073bd92c87c6bb97d0062d9d09f3171147f066c2cfe51f5` |

- 各清单内无重复且 train/test 互斥，四份全集相同。取四份 **train 交集 4,102**，排除 **test 并集 4,232**，二者交集为 0。对文件名（16 位数字和 `.json` 后缀）取字典序、每行 LF 含末行、UTF-8 无 BOM，两个集合 SHA-256 分别为 `5ede1b76b835d4268c99955c65b3ebd849b51a84d24656abfd4d3487f76ed50c` 和 `0ddf4862079cef5c7a3714e27909429062263ac75c7e940fd612f1cee2aa3b3d`。
- 逐页获取标注目录（8 × 1,000 + 334），文件名集合与各划分全集、索引中的 8,334 个唯一 ID 一致。目录元数据合计 190,232,128 B。按文件名排序，用 Git 的 100644 文件模式、名称、NUL 和 20 字节对象 ID 重建树，结果 `934160be1335b86212131d52ab77ddfb2d4a4ce2` 与版本目录一致。**未下载所有标注或截图**，不是逐个内容全验。
- `all_annot.json` 是混合索引，不是训练拆分。只在本机内存做划分核对、重复检测、任务隔离；不得把索引中的评测指令作为学习输入。四份 train 交集是必要而非充分条件；还须核对应用组合、指令归一化、近似任务、来源与本项目验收家族。发现污染、来源撤销或分割变更时隔离对应版本及派生物，禁止回滚恢复已撤销的经验。未证明全域语义不重合。

### 2.2 本机抽样回执

1. 训练交集文件名升序前 20 份用于字段核验，不作为独立训练批次。`all_annot.json` 只有索引信息，实际 `annotations/*.json` 的顶层 JSON 键包括 `"episode_id"`、`"device_info"`、`"task_info"`、`"step_length"` 和 `"steps"`。数据卡举例使用 `TYPE`，实物出现 `TEXT`，不能把未知动作猜成点击或忽略。终态含 `COMPLETE` 和 `INCOMPLETE`，仅表示原标注，不是独立验真。
2. 导入方经进一步筛选指定 31 个训练 ID，均在四份交集中，均属信息管理或通用工具。31 份合计 648,197 B，逐份核对文件长度、Git blob OID、SHA-256 唯一性、内外 ID 一致、步数、连续零基序号与末步唯一终态。第二次取回仍与源对象一致。与前 20 份重合 1 份，两组共 50 个不同文件，**不能把两次下载累加计量**。
3. 31 份均触发宽泛文本预警（检查项含普通手机术语及社交、账号、付款、凭据等高风险词），故本次核查不批准任何原始记录进入生产库；预警本身也不能证明存在 31 起泄漏。交接物仅含路径、长度、源对象 ID 和 SHA-256，不含原始样本。独立导入方须复核，最多保留封闭动作类型等统计；出现真实敏感信号、结构异常或评测重合时拒绝，不能复用自由文本、意图解释或输入目标，更不能生成可执行脚本。
4. 本机 31 行交接索引按抽样顺序，每行记录字段为 `bytes,git_blob,path,sha256`。ID 清单（16 位十进制字符串，每行 LF）SHA-256 `1c2304ed28706244d05f6d530b3c08ef3bc9c31c7ac3ea83f145da8992df2622`；记录数组（紧凑 JSON，字段按键排序，UTF-8 无 BOM，末 LF）SHA-256 `b2c63fe52396844dfcebf418cf46fdfa610026687129c91e2d4df02b3b8797cd`。仓库中的[脱敏固定清单](../../tools/seed_v2/gui_odyssey.pins.json)不含源文件名，实核其 31 个样本 SHA-256 顺序与本机一致，清单本身 SHA-256 `beb91ae4c7bea47c563848acc251f09f76df1fe1cfcc6ae8b396a5b702ec5345`。

## 3. OpenMobile-Data-v2：代码开源不代表外部数据许可已确认

核对 [OpenMobile-2/OpenMobile-Data-v2 固定版](https://huggingface.co/datasets/OpenMobile-2/OpenMobile-Data-v2/tree/950bf25dd13159c58b5730b75af2cf725e23ef1e) 的 README 元数据、根目录、`dataset_info.json` 和 `manifest.json`。卡片无许可字段、根目录没有独立数据许可。[提出补充 Apache-2.0 的 PR #2](https://huggingface.co/datasets/OpenMobile-2/OpenMobile-Data-v2/discussions/2) 核查时仍为 open，未写入该版本。[配套代码仓库](https://github.com/OpenMobile2/OpenMobile2-Code/blob/06e8beda67cc888fd5a47c4d27380ae05fc11db7/README.md#license) 的 Apache-2.0 不作为本数据包的单独授权。

- 清单声明三部分 SFT 轨迹 7,725 / 2,144 / 1,774 条，共 11,643 条、118,582 步；文件中有消息、图像引用等。另据卡片有 2,475 项 RL 任务，含初始化、检查断言等。上述为元数据声明，不是实读样本统计。
- 卡片正文与配置对 RL 路径的单复数不同。实际目录为 `RL/task.jsonl`，元数据长度 8,164,935 B。即使后续许可明确，也不把验证器、任务答案、模型思考文本、模拟器工具目录或坐标当成生产经验。新版本需重新固定提交并核实数据许可、完整性、污染和隐私后再评审。

## 4. 固定证据索引

以上各文件通过 HTTPS 读取固定 SHA 对应的字节，与上游目录长度和 Git blob 对象 ID 核对后另算 SHA-256。对象匹配不代表权属已裁定或源签名已验证。

| 版本或对象 | 文件 | 字节 | SHA-256 |
|---|---|---:|---|
| AutoDroid `839b8247` | README.md | 4,998 | `4a79eb2e14b6da67ded536c127d41f865d5b43620d60d0d950d291c8956564fc` |
| 同上 | LICENSE | 1,054 | `480cb68fc4a2b9f7ebac81ae443e985321ac29f0a15f6648193761054594ba26` |
| DroidTask_DataOverview `d81eb2d1` | README.md | 2,881 | `beacae73dd437345421f21a38e991f285010dcd4ff98a77a5a2ec272c71ef3c2` |
| OpenGVLab `5cdf76d9` | README.md | 3,331 | `4585b765d7c8b3e9bb6187d36d576edde454d4c0158a6aa8b3fdbedf34c89a15` |
| GUIOdyssey `61632d0f` | README.md | 7,470 | `fd627ee0a6ee0596e0ee8147996b9a7a3436f754fc95ed63cf5f408d778b2831` |
| 同上 | all_annot.json | 2,862,103 | `46720388d7cbf8e0d4bb0d9d4bf286f6c2292c9bf64a4d0a88134475e10348b2` |
| OpenMobile-Data-v2 `950bf25d` | README.md | 3,457 | `03305d2722c517d19a8c71fe8908f4798429ce650f927ade4d832fe61b526e5c` |
| 同上 | dataset_info.json | 1,035 | `a74288abf1ec2c1f3915c8941d08cb68b8ad93784d31a69c79a36b19472bbdb0` |
| 同上 | manifest.json | 939 | `f6f958a33cd464c1c04c693e3566df237311a7d73811e32ea586e7ae8d95c874` |
| OpenMobile2-Code `06e8beda` | README.md | 15,272 | `c0f4661ffd2c35cb83795a558c88dc4c1be7caea2080bcc8fbbd93bcc8c528b2` |
| 同上 | LICENSE | 12,664 | `b09fcaf4fbc265223c2479c410beef2b98c5e687c78ecedf3452aa12ffc465f1` |

本表只记录来源核查。模型训练、云端实际新增数、真机执行、学习效果和端云验收均不可由本表推定。无来源满足要求时保持自主探索，不能用测试答案补库或自动晋升。
