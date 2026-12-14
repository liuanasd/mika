# C10：VPS 私有每日候选队列（默认未安装、未启用）

这是 Relay 进程之外的**候选生成器**。定时器和脚本不会审批、激活、向模型发送数据或训练基础模型。先按 [Trainer 合约](../TRAINER_API.md) 核实受保护的回环接口和角色。没有已批准的目标清单或独立提交凭据时，不启用。不要为了验证而开公网端口、改代理或复制真实数据库。

## 运维前置条件

- VPS 自带 Python 3.9+、Asia/Shanghai 时区数据、systemd，已部署支持两个窗口参数及逐页回显的兼容 Relay。先核实本机实际监听端口与**主** Host（只含主机名及必要的端口，不是 URL）。脚本固定连接 127.0.0.1，不走代理；不要加隔离宿主回环的 PrivateNetwork。
- 单独低权限用户和同名专用组 `mika-teacher`，不能读 SQLite、Relay 主令牌、人工审核令牌或模型凭据；不共用 Relay 服务账号。由管理员部署本目录的 `mika_teacher_daily.py`、`mika_teacher_cron.py`、`trainer_probe.py` 到 root 管理、不可由服务账号写入的 `/opt/mika-teacher/`。审核脚本和 `open_seed_importer.py` 不属于定时器依赖。
- `/etc/mika-teacher/submit/` 为独立 root:专用组 0750 目录；仅放 `profiles.json` 与 `submit-only.token`，均 root:专用组 0640、常规文件、路径无软链接、上层目录禁止非可信写入。提交文件只接受 **mkdr_** 角色；已有主钥不等于已有提交权限。凭据只在 VPS 本地由管理员供给，不写入命令、环境、日志、仓库或模型。审核端另用 **mkrv_** 文件、独立用户和独立目录。
- 要求运维已经授权的**目标应用**及可核对的在机版本，不猜测包名或从任务历史推断授权。下面仅为字段示意，故意不可运行；不要填 Mika 自己的包或 APK 版本。

```json
{
  "host": "<主Host>",
  "port": 0,
  "profiles": [{
    "package_name": "<已批准应用包名>",
    "rom_family": "<目标ROM>",
    "android_api": 0,
    "app_version": "<该应用的十进制versionCode>",
    "scope": "<system或third_party>"
  }]
}
```

清单最多 8 KiB、1–8 条；同一包、ROM、API 和版本只处理一次，冲突作用域或多余字段会拒绝整份清单。清单不含开关、脚本、真实任务、审批票据或任何口令。

## 先读后写

1. 安装前在 VPS 核对解释器、时区、日历表达式和单元兼容性；不支持限制项时停止，不放宽服务权限。

   ```sh
   /usr/bin/python3 -B -E -s -c 'import sys,zoneinfo; assert sys.version_info >= (3,9); zoneinfo.ZoneInfo("Asia/Shanghai")'
   systemd-analyze calendar '*-*-* 00:20:00 Asia/Shanghai'
   systemd-analyze verify ./mika-teacher-daily.service ./mika-teacher-daily.timer
   ```

2. 管理员核实三个脚本及两个单元与同一候选的散列，再把单元以 root 只写方式放入系统单元目录并重载。检查实际服务账户和回环网络限制（包括目标机 BPF 支持）。先只手动启动一次未改动的 oneshot；默认 **dry-run**，不会 POST 或创建日期认领文件。检查 `ConditionResult`、退出码及计数摘要的日期、`dry_run=true`、`scan_complete=true`，不能把条件未满足的跳过当成功。普通状态查询不应展示口令。
3. 若仅需观察，保留原样。仅在明确批准候选提交后，管理员可用受保护的服务 drop-in 先清空 `ExecStart=`，再完整重写原 ExecStart、末尾追加唯一的 `--submit`。不要叠加第二条命令。首次启用前核对实际命令，按需启用 `mika-teacher-daily.timer`；未编排自动启用。回退先停用定时器，不打断在途写；核清任务和日期认领，再撤下提交覆盖。不要清理 Relay 数据或修改已审核资产。
4. 每天上海 00:20 处理前一上海自然日，按任务终态的 UTC 秒半开窗 `[from_ts,to_ts)` 查询。与 Relay 内部按 UTC 日的 `COLLECTING` 统计是两件事。Persistent 只补一次唤醒，不保证补齐多日；缺日须人工逐日核对。逐配置串行处理 knowledge 和 strategies，各扫描最多 64 页/接口，全次最多 256 次本机请求、120 秒后不发新请求、systemd 150 秒超时。旧 Relay 忽略窗口、分页不全、超限或异常均返回非零，不重试。
5. 只有足够的授权证据才可能每个配置每类提交至多一个 `pending_review`；没有证据不写候选。多个提交不是跨配置事务，出错前已提交的候选可能保留。显式提交模式在专有 0700 状态目录独占创建 `YYYY-MM-DD.claim`，即使无证据也保留。同日重跑拒绝（退出码 3）。只有首行 `started` 或末行不完整表示需要核对；成功末行仅是本地扫描摘要，不是审核、上线或灰度成功证明。失败或中断时先核对私有待审队列与已有版本；不删认领文件强制重跑。内容相同的跨日候选沿用原有确定性 ID，已拒绝内容不会靠定时器重生。
6. 机主在独立审核侧使用 `mika_teacher_review.py` 预览，与可核实的当日证据对账再决定。该脚本的指标是历史聚合，不能充当单日或某版本的成功率。定时器不接收审核票据、没有 `--apply`、没有外部 AI。上线前另验真实授权、回环角色、定时触发、灰度回执和回滚。高置信知识连发失败及单独授权的一种策略受控回退，不代表所有灰度或策略已具备自动回滚。

离线回归（本目录，进程级真实回环 HTTP，受控响应、合成凭据，无 VPS 数据）：

```sh
python3 -B -m unittest -v test_mika_teacher_daily test_mika_teacher_cron test_mika_teacher_review
```

### 定时触发到独立待审队列：证据门槛（默认关闭）

这是现有服务的**可选**参数，无新服务、数据库连接或第三方模型。先以原样 dry-run 核实监听器、权限、时区和已批准应用清单。仅在确认宿主 systemd 支持传入 `TRIGGER_UNIT`、`TRIGGER_TIMER_REALTIME_USEC`、`INVOCATION_ID` 且机主批准生成候选后，才可使用受保护的服务 drop-in：

```ini
[Service]
ExecStart=
ExecStart=/usr/bin/python3 -B -E -s /opt/mika-teacher/mika_teacher_daily.py --profiles-file /etc/mika-teacher/submit/profiles.json --submitter-token-file /etc/mika-teacher/submit/submit-only.token --state-dir /var/lib/mika-teacher --submit --require-timer
```

1. `--require-timer` 在创建日期认领文件或发请求前，检查本服务对应的 timer、非空启动 ID、触发时间距启动不超过 150 秒。若宿主缺少字段或错过时段，停止，不手填环境变量补证。该参数不启用定时器；去掉 drop-in 后仍是只读样板。
2. 管理员独立核对宿主本日 timer 触发、该服务实际 ExecStart、ConditionResult、退出码和系统日志中受信任的 `_SYSTEMD_INVOCATION_ID`。取同次日志的计数摘要，与本机 0700 状态目录里同日 `.claim` 的第二行逐字比对。只把这一行 JSON 通过标准输入交给独立审核账户，不给它访问提交令牌、状态目录、日志或 SQLite 的权限。环境变量本身不是 systemd 签名。
3. 独立账户使用现有审核命令，附加 `--verify-daily YYYY-MM-DD INVOCATION_ID`（前一上海自然日、日志核实的 32 位小写十六进制启动 ID）。它只调用待审 metrics，核对日期与 UTC 回显窗口、时间顺序、请求与配置数量、新增条数及逐条内容承诺，重新检查服务器的 `content_digest` 和提交时间。无新增、仅历史重复、摘要不完整、非同次启动、队列已变或内容不符均不通过；不要强行重发。每次最多 64 页，30 秒后不再发新请求。
4. `pending_queue_matched` 只表示新候选与独立队列吻合，**不证明**宿主调度、人工审批、灰度发布、真实样本结果或回退。此模式禁止 `--apply`；后续审核仍按原流程逐张核对。旧认领记录不能倒推新证据。已预授权自动退回的极窄策略条件见 [Trainer 合约](../TRAINER_API.md)，本服务从不启用它。
