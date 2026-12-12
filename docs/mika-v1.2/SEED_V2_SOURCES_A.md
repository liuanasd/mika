# 冷启动来源核验 A：UI-Genie 与 Uni-GUI

**数据准入：3 个来源均为 BLOCKED，新增可检索经验 0 条。** 本轮在本机解析固定版本的真实数据。两个 UI-Genie 公开文件的样本没有足以分离验收集的逐行来源；Uni-GUI 直接来自 AndroidWorld。这里的拦截只作用于**数据入库**，不得让没有经验的用户任务停止探索。

[可复核的数据卡、文件元数据、样本 SHA-256 及统计](SEED_V2_SOURCES_A.json)只用于审计，不是导入授权。核验基线：`cab61d5c`。不分发上游原文、截图、答案、坐标或图像引用。

## 实际取得的证据

| 固定来源及数据卡 | 文件范围 | 本机解析结果 | 判定依据 |
|---|---|---|---|
| [HanXiao1999/UI-Genie-Agent-16k · 13cf4f3](https://huggingface.co/datasets/HanXiao1999/UI-Genie-Agent-16k/blob/13cf4f3e66e9bd2528f9cf080e72d7983394f27d/README.md) · MIT | [ui_genie_agent_16k.jsonl](https://huggingface.co/datasets/HanXiao1999/UI-Genie-Agent-16k/tree/13cf4f3e66e9bd2528f9cf080e72d7983394f27d) 前 32,768 B，HTTP 206 | 7 个完整行、21 条消息、7 个图片引用。7 个行字节互异，0 行有显式分区字段。 | 这是上游模型探索生成的样本，不是 Mika 真机验证过的成功任务。不能把行数当成完整轨迹数。另一个 AMEX 文件和图片目录均未纳入。 |
| [HanXiao1999/UI-Genie-RM-517k · 4e6afee](https://huggingface.co/datasets/HanXiao1999/UI-Genie-RM-517k/blob/4e6afee91d44cec47ca5dfd0f1dab0cabcbbabd6/README.md) · MIT | [reward_data.jsonl](https://huggingface.co/datasets/HanXiao1999/UI-Genie-RM-517k/tree/4e6afee91d44cec47ca5dfd0f1dab0cabcbbabd6) 前 32,768 B，HTTP 206 | 6 个完整行、18 条消息、31 个图片引用。6 个行字节互异，正负标签各 3 个，0 行有显式分区字段。 | 6/6 行的图片引用都含 AMEX 字串；这是来源线索，不是许可或分区证明。正标签不代表完整任务成功，负标签不提供经验证的恢复路径。 |
| [UI-MOPD/Uni-GUI-OpenMobile · 774eb20](https://huggingface.co/datasets/UI-MOPD/Uni-GUI-OpenMobile/blob/774eb20f97724bf64faa9e66b1572f05b1688e38/README.md) · Apache-2.0 | 本次仅重核[上轮清单](../../companions/relay/internal/seedcatalog/sources.v1.json)中序号 254 的单个任务文件，HTTP 200 | 23,004 B，SHA-256 与上轮一致；11 步连续，11/11 标为训练分区且有审核标记。 | 数据卡明示采自 AndroidWorld，当前验收基准包含该任务族。即使标为训练分区，本轮也整源隔离；不进入生产、零经验测试或经验效果对照。 |

**完整性边界。** 两个 JSONL 的 74,350,370 B、2,158,764,839 B 及整文件 SHA-256 都来自发布方 LFS 元数据，并非本机已核全文。16k、517k 与 Uni-GUI 的 2,640 条均属来源命名或上游统计，不是本机清点数。未做全库去重、全量隐私检查或全量导入；小样本不得外推覆盖率。

## 为什么不把公开卡片当成入库许可

- [UI-Genie 项目](https://github.com/Euphoria16/UI-Genie)指向上述两个作者数据仓。[论文 §3.2–3.3、§4.1](https://arxiv.org/html/2505.21496v1)区分初始训练源、合成奖励样本和后续动态探索，源头包括 AndroidControl、AMEX、AndroidLab。来源有交集不等于已经证实某行泄题；当前也没有逐行证据证明与 Mika 的留出任务族无关。
- [AMEX 数据卡](https://huggingface.co/datasets/Yuxiang007/AMEX/blob/17196b29c88dd48a7fb90ef9131bc5c7bf39f26e/README.md)另标 CC BY 4.0。导入前应逐来源核对适用范围、署名和再利用条件，不能把顶层 MIT 标记推及所有第三方素材。本文不对各上游的整体权利作保证。
- Uni-GUI 是[独立发布的数据集](https://huggingface.co/datasets/UI-MOPD/Uni-GUI-OpenMobile/tree/774eb20f97724bf64faa9e66b1572f05b1688e38)，不能将其许可证、训练标签或本轮哈希沿用到 OpenMobile-Data-v2。

## 适配与复核条件

1. 固定来源、提交和单文件相对路径，`GET https://huggingface.co/api/datasets/{repo}/tree/{revision}` 核对目标文件的字节数与 LFS 对象摘要。取数据卡原字节核对 SHA-256；改版须使用新版本清单，不得自动信任浮动分支。
2. 复核样本时仅经 HTTPS 请求 `https://huggingface.co/datasets/{repo}/resolve/{revision}/{path}`：两份 JSONL 限定 `Range: bytes=0-32767`、响应 206、大小上限 32,768 B；比较**含尾部残行的原字节**摘要，只解析以 LF 结束的完整行。Uni-GUI 单文件限定在清单字节数内，先对照旧清单 SHA-256 再解析。样本不落盘，不打开图片，不执行外部代码。
3. 两个 JSONL 的共同字段是 `messages[].role/content` 与 `images[]`，RM 另有布尔 `positive`；Uni-GUI 有 `data[].step`、`plan.arguments.action`、`train_test`、`is_reviewed` 等。此处仅汇总结构和数量；不把消息正文当作开机提示，不把控制序列当作可执行工作流，不把奖励预测当作终态证明。
4. 未来对 UI-Genie 的任何拟用子集，须先取得可核的源任务与分区映射、适用权利和完整文件摘要，和独立验收清单按任务族、归一化任务指纹与近重复项比对。缺来源、冲突、无法排除的样本一律隔离；通过后仍需脱敏、跨源去重和质量复核。只允许提取通用界面观察、探索或评价特征，先作为未经验证候选，不自动发布。回滚不得恢复已隔离来源。

**状态口径：** 已完成固定原件的本机结构核验；本组未调用模型、未训练模型权重、未导出原始样本、未执行云端写入或真机验收。本文不是模型收益或功能通过报告。
