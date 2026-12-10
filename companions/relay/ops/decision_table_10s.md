# 10 秒拍板表（整理 AI → 人类终审）

填写说明：每行一个候选；人类只看本表与 Diff 做「灰度 / 晋升 / 驳回 / 补采」裁决。

| 候选 ID / 类别 | 建议动作（晋升/灰度/驳回/补采） | 规则变更 Diff（新增/合并/替换） | 证据与冲突检查 |
| --- | --- | --- | --- |
| `cand_…` / `trajectory_fragment` 或 `golden_trajectories` / `l2_rule` / `error_taxonomy` / `exception_playbooks` / `completion_specs` | 四选一；同类路径 < 3 次不同初始状态 `VERIFIED_DONE` 时必须写「补采」 | 简述相对现网 active/canary 的新增、合并或替换；`completion_specs` 仅可写「建议存档，不改门禁」 | 列出支撑 trace/`task_id` 计数、是否重复、与现网冲突点；无口头证据 |

## 空表模板

| 候选 ID / 类别 | 建议动作（晋升/灰度/驳回/补采） | 规则变更 Diff（新增/合并/替换） | 证据与冲突检查 |
| --- | --- | --- | --- |
|  |  |  |  |
