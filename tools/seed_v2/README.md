# 工作站公开经验导入器 · V2

## 边界

这是对公开训练数据的离线结构归纳，**不是**模型权重训练、真机验收、提示词发布或执行器。只有获取固定来源时需要网络；不连接 Relay、模型、手机或用户库。输出为可撤换的外部候审包，不触发晋升。来源署名及改动声明见 [NOTICE.md](NOTICE.md)，随包保存。

依赖 Python 3.10+ 标准库；在仓库根目录运行，输出放仓库外的新目录：

```sh
python3 tools/seed_v2/import_seeds.py --audit-only
python3 tools/seed_v2/import_seeds.py --source gui_odyssey --output-dir "$HOME/mika-seed-run-01"
sha256sum "$HOME/mika-seed-run-01"/{report.json,seed-v2.json}
```

- `--audit-only` 不联网，只核对本地锁文件和展示准入策略。只对已固定的 `gui_odyssey` 有数据读取适配器。其余八源只有拒绝策略，不能据此宣称已接入。
- 退出码 0 表示成功列出策略或生成候审包；2 表示参数、清单或输出目录错误；3 表示来源阻断、数据异常或有效支持不足。非 0 退出、来源摘要错或包摘要错一律不导入，禁止复用旧产物伪装本次成功。
- `report.json` 为本地数值报告。仅 `CANDIDATE_ONLY` 才生成 `seed-v2.json`。这是唯一给云端读取的数据文件；附带的署名说明不进入模型。包内固定 `external_public_review / candidate / published=0`。本地校验不代替云端独立名单与整包哈希核验。未经授权不进入提示、不增用户权限、不改变无经验探索路径。

## 数据准入与防污染

[来源锁](gui_odyssey.pins.json) 固定 GUI-Odyssey 数据卡、四份划分、全量**索引**、排序样本 ID 摘要和 31 份注释的长度、SHA-256、Git blob。仅允许官方固定 revision 的 HTTPS 文件，不执行上游代码，不下载图像或评测动作。索引含指令，**仅在内存中**用于分组、相似度排除和完整性校验；不导出任何指令、答案、媒体、设备、应用名、坐标、动作序列或账号。三路有界读取；单文件上限 3,000,000 B。本工具不保证操作系统交换区或崩溃转储隔离。

1. 四份划分必须同一全集，各自无重复且训练与测试不交叉。以 app、device、random、task 的训练交集为唯一候选池。评测严格保留测试并集，后续 Mika 验收不得抽取本训练池或其派生物。
2. 剔除与保留集相同的无序应用组合和归一化指令词集。指令忽略大小写，用占位符替换应用名，保留长度至少 3 的英文字母词。仅取 General_Tool、Information_Management 且任务/应用初筛合格的记录；与任何保留指令的最大词集 Jaccard 大于 0.60 即排除。按分数和源 ID 排序、核对清单后才请求训练注释。
3. 复核索引与注释身份、屏幕尺寸、连续步骤、终态。对任务信息与步骤的文本字段（除从不读取的截图引用）筛查敏感标识和高风险上下文；不可识别动作、无有效定位或观测不足则排除。源 SHA-256、归一化任务、动作类别序列三项任一重复即去重。只使用闭集映射构造输出，文本检测器漏检也没有自由文本输出通道。
4. `eval_isolated=true` 只说明上述固定划分与本批去污染条件成立，不保证语义完全无近邻、外部基准从无交叉或测试有效。若后续发现跨源重叠、许可证疑义或标注失效，应先撤销该批，重做名单和去污染；不把来源审核当作运行时放行。

## 归纳与解释

信号是**预先定义的结构特征**，支持度由真实公开注释统计，不是学习到的固定动作。每条至少要有两个不同应用组合支持；整批至少 4 行、3 个应用组合。输入不完整的终态只提供结果核验与重试前检查两类提醒，绝不输出成功路径。

| 类别 | 观察条件 | 本批支持行 |
|---|---|---:|
| evaluation | 有明确 COMPLETE 或 INCOMPLETE 终态 | 22 |
| exploration | 完整记录出现滚动且后续仍有动作 | 12 |
| operation | 完整记录有落在有效框内的触点 | 16 |
| perception | 完整记录有至少两个不同的有效框 | 16 |
| planning | 完整记录有页面切换键，之后仍有动作 | 16 |
| recovery | 标为 INCOMPLETE，提示重试前核查，不代表已恢复 | 6 |

结构质量是有效框内触点占比与描述、上下文、意图齐备步骤占比的等权平均，逐行转成百分制四舍五入后取平均，低于 75 的行不参与。它不是动作成功率。训练只估计每个特征的平滑频率 `(支持行数 + 1)/(训练行数 + 2)`；每次留出一个完整应用组合，按其余组合估计，再对留出行计算均方误差（Brier）。这衡量特征出现频率，不是动作预测能力。结果核验是入选条件，故该项误差很低不能解读为泛化效果。手工制定的概念与原始来源、待验候选、真机验证、云端再归纳是不同层次，不互相替代。

## 2026-12-12 本机实跑

WSL Python 3.12.3，独立联网重跑两次，两个文件摘要均一致。规模为受限抽样而非全库训练。

```text
source_index_rows=8334 held_out_union=4232 train_intersection=4102
held_out_app_or_task=3762 initial_risk_or_category=270 near_holdout=39
inspected_rows=31 source_annotation_bytes=648197
private_or_sensitive_context=5 duplicates=4 accepted_rows=22 accepted_steps=318
complete_rows=16 incomplete_rows=6 app_groups=17 quality=96
Brier: evaluation=.001990 exploration=.274895 operation=.222661
       perception=.222661 planning=.222661 recovery=.222661
pins_sha256=beb91ae4c7bea47c563848acc251f09f76df1fe1cfcc6ae8b396a5b702ec5345
report_sha256=3ed6311e8261b31063ecb169e5161ef1abb5688eb59365354b191fe2e9a43ae7
pack_bytes=851 pack_sha256=5b61ddea8d0ec9aa7e1b41a38e0ff45d7ef478a5e520d7c3fb539a0418c2d074
device=NOT_RUN retrieval_impact=NOT_RUN weight_training=NOT_RUN published=0
```

八个未准入来源分别以真实 `--source` 名运行，均退出 3、报告 BLOCKED、未生成候审包。此为准入策略检查，不表示已下载这八套数据，也不是手机验收。

版本升级以来源为单位重新核对许可、划分和样本摘要，重新生成该来源的完整小包；云端只追加变更来源的已核准摘要，不在线抓取 latest。工作站当前不做逐行缓存/差分，以免保存原始数据或在拆分变化时沿用旧观察。回滚只能回到仍符合审核和撤销策略的版本，不能靠重放工作站旧输出恢复运行权限。
