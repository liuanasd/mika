# Mika 冷启动来源核查 C：AndroidControl、AITW、AGUVIS Stage 2

2026-12-12 · [机器可读证据](SEED_V2_SOURCES_C.json) · 仅核对发布物，不是运行时授权。

**三源本批均不导入，候选、自动发布、在线提示各 0 条。** AITW 的标准训练集有 **209,751 / 551,496（38.03%）** 个 ID 与其他官方分割的验证或测试集直接重合。即使文件标为 train，照单全收也会污染评估。AGUVIS 再次打包了这些来源，不能把再次收录当成额外独立证据。

| 来源 | 官方版本与实际核查 | 本轮决定 |
|---|---|---|
| [AndroidControl](https://github.com/google-research/google-research/tree/4f8b1d34ffe4f6440b4ed5a14af16b22699e8546/android_control) | Google Research 说明、20 个数据分片清单、2 个完整分割文件 | **BLOCK / EVAL_RESERVED**：拟用于独立抽样验收，整源先与生产隔离 |
| [Android in the Wild](https://github.com/google-research/google-research/tree/4f8b1d34ffe4f6440b4ed5a14af16b22699e8546/android_in_the_wild) | Google Research 说明、5 组对象清单、5 个完整分割文件、3 个 General 小分片的 16 个记录头和数值元数据 | **BLOCK / SPLIT_COLLISION + MISSING_SHARD**：跨分割污染、复合 ID 和缺片未解决 |
| [AGUVIS Stage 2](https://huggingface.co/datasets/xlangai/aguvis-stage2/tree/bd6f1ed43498beb8e5474adcb2592c7d521d692e) | XLang NLP Lab 数据卡和固定版 37 个文件的路径、字节数、Git OID，另记有公布的 LFS SHA-256 | **BLOCK / LINEAGE_UNRESOLVED**：缺可核验的逐行来源、留出隔离与上游权利链 |

## 1. 数据许可、版本与内容如何分开核对

[Google Research 根说明](https://github.com/google-research/google-research/blob/4f8b1d34ffe4f6440b4ed5a14af16b22699e8546/README.md)明确区分数据集 [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/) 与源码 [Apache-2.0](https://github.com/google-research/google-research/blob/4f8b1d34ffe4f6440b4ed5a14af16b22699e8546/LICENSE)。AndroidControl 子目录说明的文件许可不应替代数据集声明。原作者：Wei Li 等（[AndroidControl 论文](https://arxiv.org/abs/2406.03679)）、Christopher Rawles 等（[AITW 论文](https://arxiv.org/abs/2307.10088)）。本报告只做目录摘要、分割集合统计及格式核对；未来若获准使用，保留作者、原链接、许可、修改说明，涉及第三方界面与个人信息仍须单独评估。公开不代表无隐私约束。

Google 源说明固定到 `4f8b1d34ffe4f6440b4ed5a14af16b22699e8546`，实际数据对象另查 GCS `generation`，两个版本不能互代。AGUVIS 卡片固定到 `bd6f1ed43498beb8e5474adcb2592c7d521d692e`。[卡片声明](https://huggingface.co/datasets/xlangai/aguvis-stage2/blob/bd6f1ed43498beb8e5474adcb2592c7d521d692e/README.md)为 Apache-2.0，不据此推断每个上游的截图、文本、动作或派生标注都满足产品使用条件。

## 2. 分割实测与反污染结论

### AndroidControl

[原对象目录](https://console.cloud.google.com/storage/browser/gresearch/android_control)：编号 00000–00019 齐，分片与两个 JSON 合计 49,930,349,992 B；同前缀下名为 `android_control/` 的额外对象与主分割文件同大小、同 MD5 和 CRC32C，不重复计。主分割 13,603 train、137 validation、1,543 test，共 15,283 个不同 ID。四个测试子组 IDD 721、category_unseen 700、app_unseen 631、task_unseen 803 **存在重叠**；并集恰好等于主测试集，与 train 交集为 0。以上只是 ID 隔离，不排除跨数据源任务与界面近重复。

作者规范为每个 episode 一条 GZIP TFRecord，动作数量 = 指令数量 = 截图数量减一。未下载此来源的轨迹、控件树、截图或答案；不能以清单完整代替内容完整。若未来分出非评估子集，还须冻结外部评估清单、按源与派生关系排重、核动作对齐和隐私，不把演示结果作为 Mika 成绩。

### Android in the Wild

[官方分割目录](https://console.cloud.google.com/storage/browser/gresearch/android-in-the-wild/splits)。下表前三列是原数组长度，唯一列按文件内完整 ID 去重。交叉列为 standard.train 与该行 validation 和 test 并集的交集数量，**不能逐行相加**。

| 分割 | train | validation | test | 唯一 ID | 与 standard.train 交叉 |
|---|---:|---:|---:|---:|---:|
| standard | 551,496 | 68,967 | 68,376 | 688,839 | 0 |
| unseen_android_version | 191,934 | 21,515 | 7,209 | 220,658 | 27,248 |
| unseen_domain | 25,035 | 4,359 | 3,695 | 33,089 | 6,466 |
| unseen_subject | 577,725 | 67,577 | 60,768 | 706,066 | 98,499 |
| unseen_verb | 563,433 | 94,570 | 53,738 | 711,731 | 114,566 |

- 精确比较仅将整数转成不丢精度的十进制串，字符串原样比较。subject、verb 各有 25,322、26,193 个非纯十进制标识，可能带文本，**不记录原值**，不得强转、按点截断或用浮点数。两分割各桶内部无重复，但跨桶总成员数分别超过唯一数 4、10。
- 先减去所有验证/测试 ID 的并集，剩余 **341,745** 个标准训练 ID **不是合格数量**。尚须排除重标片段、同源派生、语义近重复和其他基准。官方总量 715,142 与标准分割差 26,303，恰等于 Single 标称规模，仅为数量关系，不能据此认定差集归属。Single 由长轨迹片段重标，绝不能把缺失分割当训练许可。
- [官方数据目录](https://console.cloud.google.com/storage/browser/gresearch/android-in-the-wild)现列 11,337 个非空命名分片，493,531,960,068 B。General 321、Install 1,052、Single 252、WebShopping 1,025 个均编号齐全；GoogleApps 仅 8,687 / 8,688 个。清单未见 [03014](https://storage.googleapis.com/storage/v1/b/gresearch/o/android-in-the-wild%2Fgoogle_apps%2Fgoogle_apps-03014-of-08688)，单独元数据查询也返回 HTTP 404，前后相邻分片均可查。这是本次观测，不推断永久丢失或实际缺多少轨迹。
- 实际内容只核必要结构：按对象大小升序取 General 中超过 21 B 的最小三个完整分片（00286、00180、00166），合计 665,793 B。锁定 generation，验长度、对象 MD5 与 CRC32C，校验 GZIP、每条 TFRecord 长度及内容的 masked CRC32C。每片分别 2、8、6 条，读取 `episode_id`、`step_id`、`episode_length` 结构，均满足步号非负且小于声明长度。**16 条是步骤记录，不是 16 条合格轨迹**。只在内存中跳过原图、OCR、输入、动作标签及目标值，未将这些内容落盘或传给模型。样本有尺寸偏差，不推断全库完整度。
- 若未来隔离合格子集，必须先按完整 episode 核对连续步号、长度和源分割，再考虑动作类型统计。双点动作不能直接等同于点击；完成标签是演示者声明，不等于独立验真。不得将坐标、原始输入或可执行步骤下发。

### AGUVIS Stage 2

[固定目录 API](https://huggingface.co/api/datasets/xlangai/aguvis-stage2/tree/bd6f1ed43498beb8e5474adcb2592c7d521d692e?recursive=true)列出 167,830,746,262 B，其中 JSON 2,234,350,668 B。可见 AITW、AndroidControl、GUI-Odyssey 等源的标注与媒体容器；[原论文表 11](https://arxiv.org/html/2412.04454v1)区分原始与生成式增强标注。不得将生成内容当作新的人工验证，不按 l1/l2/l3 文件数重复计独立演示。仅核数据卡与清单，未下载标注正文和图片，未重算 LFS 文件哈希，未证明有逐行训练分割映射。即使聚合视图名为 train，也不能绕过原始来源的隔离。

## 3. 复核、更新与放行边界

1. 证据 JSON 是审计清单，不是可加载经验库。对 GCS 使用 `storage/v1/b/gresearch/o` 按前缀逐页枚举至无下一页；仅保留相应命名分片和分割文件，排除目录标记。按对象名升序，依次将 `name,generation,size,md5Hash,crc32c` 的字符串字段按键排序、无空白的 UTF-8 JSON 每行加 LF（含末行），计算 SHA-256。摘要用于发现变更，不能凭摘要恢复历史对象。
2. 两个 AndroidControl 和五个 AITW 分割文件均按 `generation` 指定版本下载，逐文件核对长度、发布端 MD5，并本地计算 SHA-256。未核全量 TFRecord 或媒体字节，不把对象清单的 SHA-256 当作原数据 SHA-256。
3. 改版按源单独重取并核验，若对象代次、分割哈希、上游权利链或评估保留集变化，先隔离新版本及派生物，复审通过前不替换线上索引。遇到权利撤销或评估污染，即使回滚也应维持禁用。不得将三源与私人经验拼接、改变客户端或把资料变成强制动作。
4. 本次完成的是公开资料和分割核查，非模型训练、生产导入、设备试验或评估验收。三源生产检索、学习增益和真机对照均 `NOT_RUN`。
