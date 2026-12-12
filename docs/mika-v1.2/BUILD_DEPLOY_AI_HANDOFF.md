# Mika：编译与部署 AI 交接（滚动草案）

状态：**SOURCE_ONLY / BUILD_NOT_RUN / DEVICE_NOT_RUN / DEPLOY_NO_GO**。此文件不是上线授权。源码小批提交不触发全量编译；在用户指定的最终源码签收点一次性执行构建，再单独过真机与生产变更门禁。不得将历史隔离测试、历史设备记录、开发分支存在或构建成功记为新版验收。

## 1. 入口与交接的输入
- 权威工作分支 `dev/mika-v1.2-ota-p0`；先读 [PROJECT_INDEX](PROJECT_INDEX.md)、[PROGRESS](PROGRESS.md)、[AUDIT-01](AUDIT_FINDINGS_01.md)、[REQUIREMENTS_TRACEABILITY](REQUIREMENTS_TRACEABILITY.md)、[QA_BASELINE](QA_BASELINE.md)；规划尾部的旧 NEXT 不覆盖实际断点。
- 源码交接点见本文件最后一节。实际构建只使用用户确认的最终不可变 Git SHA，不以可变分支名或仅文档提交自动启动流水线；若 HEAD 已前进，列差异与新增阻塞后重锁。
- 清洁 checkout，不覆盖用户工作区；`git rev-parse HEAD`、`git status --porcelain`、`git ls-remote origin refs/heads/dev/mika-v1.2-ota-p0`；取得完整提交图与 `e18164b4` 对象，再运行 `git merge-base --is-ancestor e18164b4 HEAD`。仅退出码 1 表示非祖先；0 与 128 都停。保留固定 v83 源码快照。
- 输出前扫描提交及产物日志，不展示签名密码、私钥、设备凭据、访问 token、原始系统提示词、生产环境文件、真实页面敏感数据。公开 Git 不用作私密构建环境或资产库。

## 2. 最终集中编译（没有运行）
Android：JDK 17、Gradle Wrapper 8.11.1、SDK compile 36/target 35/min 29、按仓库配置准备 build tools。以下命令须对最终 SHA 再核实，与 [CI 配置](../../.github/workflows/ci.yml) 对齐。Windows 不执行无过滤全量；Linux/WSL 一个工作目录只运行一个 Gradle 进程，不以空缓存重建充当编译优化。
```sh
./gradlew :core:repoTest --rerun :core:test --rerun --stacktrace --profile
./gradlew :core:cliContractTest --rerun :core:cliTest -PmikaPython=python3 --stacktrace
./gradlew :app:testDebugUnitTest --rerun :app:assembleDebug :app:compileDebugAndroidTestKotlin --stacktrace --profile
./gradlew :core:relayTest --rerun --stacktrace
./gradlew :app:assembleRelease
```
源码中当前 identity 是 `com.wangzan101.mika` / `0.6.3 (83)`；不凭此发布新 OTA，发布前须有经批准的更高 versionCode。检查 APK 文件名、版本、ABI、SHA-256 和签名证书；目前 Gradle 的目标为 `app/build/outputs/apk/release/app-arm64-v8a-release.apk` 与 `app/build/outputs/apk/release/app-universal-release.apk`，按最终产物实查；用 `aapt dump badging` 核对元数据。`apksigner verify --print-certs` 仅输出公钥证书摘要。缺私有签名配置时 `assembleRelease` 可能成功但无可交付签名；拒绝把 debug/perf/log 包当正式升级。签名材料由所有者通过既有受信凭据路径提供，绝不写 Git、日志或报告。

发布前由发布负责人独立核准该次的 `MIKA_RELEASE_VERSION_CODE` 仓库变量与签名证书摘要 `MIKA_RELEASE_CERT_SHA256`，不得自动从产物反填。缺失、不是正整数、与源码或任一 APK 不符均阻断。标签必须与 `v<versionName>` 完全一致。新版本的 code 必须高于冻结基线 83，并另核对后续渠道已发版本单调递增；旧 0.5.0 仅保留历史专用分支或精确标签的 68 和固定证书双重约束。两种 APK 的身份与签名无条件校验后方可上传。以上是发布条件，不构成发布授权。
 
Relay：仓库根以下 `companions/relay`，用匹配生产目标的 Go OS/arch 及模块依赖。先在最终干净 checkout 内测试，二进制输出到工作树外的构建产物目录。
```sh
cd companions/relay
go test ./...
go test -race ./...       # 受支持的 Linux/CGO 环境；不在生产服务上运行
go build -buildvcs=true -trimpath -o "$ARTIFACT_DIR/mika-relay" .
go version -m "$ARTIFACT_DIR/mika-relay"
sha256sum "$ARTIFACT_DIR/mika-relay"
```
核 `vcs.revision=最终源码 SHA`、`vcs.modified=false`、目标 OS/arch、SQLite 迁移与旧客户端兼容。没有对应的平台/环境则标 BLOCKED，不编造输出。补跑 CI 中 Python/Node 子测试及许可证和敏感扫描；`relayTest` 涉及回环集成，不能当线上；若执行批准排除了替代环境则跳过并标 NOT_RUN。记录真实退出码和通过/跳过数。不要触发 `.github/workflows/release-apk.yml` 或创建 `v*` 标签来替代只读构建，它们可能发布实际资产。

## 3. 先验收，不跨安全门禁
1. 源码审查：P0 永久拒绝、所有新旧执行入口、隐私采集前拦截、停止/撤权、动作账本、租户隔离、版本兼容；未接线或未知效果默认关闭，不回退到旧派发。停机、配置、模型、凭据确认都不解除硬闸。
2. 真机另行授权：受控 iQOO / Android 13 + 刚构建的 APK + 实际 Relay/云端模型；ADB 只安装、观测、监控和经授权的故障注入，不替 Mika 执行。依现行红线，设备脚本必须先静态核对；不使用会代点击、自动解锁、外发、采集敏感画面或碰 `uiautomator dump` 的脚本。严禁真实财产操作、BOSS 自动外发及以模拟替代线上/真机结论。
3. 逐条回填 QA ID、客户端/服务器 SHA、模型/策略版本、独立脱敏证据、实际任务 ID 与 PASS/FAIL/BLOCKED/NOT_RUN/UNVERIFIED。真实 429、现场 CAPTCHA、并发/长稳没发生或没达到规定强度，分别记未实测。停止状态必须能证到设备围栏，不能拿 Relay 收到请求当已停。
4. 不改变公共经验自动晋升=0、黄金快栈关闭、第三方普通写关闭、最高敏感/财产硬闸永久禁用。任何 P0 破坏、迁移不可逆或回退会复活撤销均为 NO-GO。

## 4. 经授权后的生产交接与退路
仅在用户单独批准具体目标、版本和维护窗后操作。备份现有二进制、SQLite 一致性快照、受影响配置及旧 APK；`PRAGMA quick_check`、SHA-256、恢复验证及撤销水位分别核对。数据库变更前检查幂等、双端版本兼容、可回退性；磁盘不足或备份不可验证就停。先受控租户验证，不开放陌生设备注册，不改 Caddy、443、Funnel、其他站点。Relay Go 软限 44 MiB、硬限 64 MiB、控制/STOP 优先。上线后核服务、禁止路径、鉴权/兼容、资源、OOM/panic/locked 与稳定性，不能把闲置峰值当承压。异常先停止新增派发与上传，保留脱敏证据；只有备份与撤销链安全才走批准的回退；不强推、不恢复已撤销能力、不以 APK 降级当数据回退。

## 5. 操作回执模板
`source_sha | clean_tree | ancestry_exit | artifact_sha/signing_pub_digest | command/exit | evidence IDs | actual QA status | backup/restore proof | approved scope | what changed | what remains blocked`

## 6. 下一位 AI 的第一个动作
读取固定源码、本轮 [AUDIT-02A](AUDIT_FINDINGS_02A.md)和 [150 项需求追踪](AUDIT_02_TRACE_AND_QA.md)，核对是否有后继业务修复与新授权。若仅收到交接链接、不具备最终源码签收 SHA，停在预检：不要用旧 v83 或候选分支打包冒充新版本，更不要提前改线上。部署前提供分阶段候选、回滚和验收回执，待明确批准。

## 7. 本轮已提交的接续点（不是最终版本）

| 类别 | 固定提交 | 状态 |
|---|---|---|
| Android 旧策略措辞与定向回归 | [1b08822](https://github.com/liuanasd/mika/commit/1b08822ab890d01dfbca7eb07071a902a6c76425) | 远端 2 文件读回；回归未跑，硬闸接线未完成 |
| 需求与调用链审计 | [9fc94fa](https://github.com/liuanasd/mika/commit/9fc94fa9ef571dcf0f95daea6c5419b197a4b698) | 已补两份主稿差异和 P0 链路；原 E、旧宿主与运行时实证仍开放 |
| 云端 B14 | [f2d4bfa](https://github.com/liuanasd/mika/commit/f2d4bfa827231b9e2e53e9f335800f1b0faed070) | 静态读取投影 schema 与验收追踪，没有管理 API、部署或模型调用 |

此表是上一交接点，不代表最新代码；新的源码检查点见末节。最终源码尚未签收，本文件截至当前不是编译/上线指令。当前分支尚未完成 B03.3c–B27，真机验收仍 NOT_RUN。

### 额外入口风险（审查发现，未部署修复）
旧领取收据解析容忍未知扩展；v2 协议头不得混入 v1 后被宽松解析。下一批先列真实兼容样本，再实施保留普通扩展、拒绝协议头和冲突身份/版本的定向修补，另行解决任务票绑定凭据代次的问题。不要在未验证旧设备前擅自启用全量字段严格相等。

## 8. 最终签收必须满足需求，并用 Codex 完整审查

2026-12-12 用户追加的交付门禁：**最终实际效果达到需求文档；功能完成后，用 Codex 原生代码审核功能审查完整项目。** 现时仅登记要求，审核与验收都没开始，不是发布授权。

1. **需求验收不是“代码写完”。** 使用固定 V1.2 总规、工程方案、J.1 新旧冲突裁决以及 [需求与 QA 对照](AUDIT_02_TRACE_AND_QA.md)。每项记需求 ID、代码入口、版本、前后行为、用例和可独立复核证据；150 项是现有显式标识的下界，120 项是现有正式 QA 基线，不相互替代。缺失来源、未解决冲突、未实测或不具备条件的项目分开列；不得自行改低需求、用旧回执补齐或把局部通过包装成完全满足。
2. **功能实现收齐后，以干净固定 SHA 启动 Codex 的代码审核。** 要求只读；不能只选 GitHub 最近一笔提交或默认 PR diff。审核以最终源码树为目标，分域覆盖 Android / core（真实运行入口与历史旁路）、Go Relay / SQLite 迁移与租户隔离、Web/Python/运维、构建/签名/OTA 和 CI 供应链、测试与边界文档；记录每域实际读取范围、排除的生成产物、未审文件与原因。结合整段开发 diff 看回归，不以 diff 审核冒充全仓。若 Codex 只能单次审 diff，须用它分域追加对固定源码的审查后汇总；没有可用的 Codex 审核或证据不足就记 BLOCKED，不用普通聊天或其他子代理结果代签。
3. **审核发现须可追踪。** 记录严重级别、具体文件/行、用户真实影响、证据、要求对应项、修复 SHA 和复审；最高敏感/凭据、财产、权限或租户越界、停止失效、不可逆动作重放、回退或证据造假等高优问题均阻止签收。任何修复改变源码 SHA，须复审差异与受影响域并使用新的最终 SHA；旧 SHA 的审查不能给新产物背书。
4. **执行顺序。** 逐项实现 → Codex 独立全仓审核及整改、重审 → 锁定最终代码 SHA → 一次集中执行完整构建 → 在用户授权的真实设备/线上范围逐项验收 → 交付需求证据矩阵、Codex 审核范围/结论、版本与产物摘要，并单独请求部署批准。编译、报告、真机、生产发布是独立门禁。凡仍缺关键功能、现场证据或 Codex 覆盖，标 NO-GO，不触发发布。

文档总入口：[DOCUMENTATION_CLOSEOUT](DOCUMENTATION_CLOSEOUT.md)。新增 [E-v2 云端设计](APPENDIX_E_V2_CLOUD_REDESIGN.md)、[25 项现场验收](APPENDIX_E_V2_QA.md)和[最终证据签收](FINAL_EVIDENCE_SIGNOFF.md)，全为设计/登记；不能作开始构建、发布或部署的授权。

## VNext 设计与首个源码检查点
- 新的设计基线 [6958fe1](https://github.com/liuanasd/mika/commit/6958fe183333b16d2dee1ef5fb19bec1805f8639)：[端云重设计](MIKA_END_TO_END_REDESIGN.md)，采用远端模型提议、端侧最后闸、三类独立权威及兼容矩阵。
- 当前最新代码提交 [6cb2eaf](https://github.com/liuanasd/mika/commit/6cb2eaf939391398a3baf0e6121e819ea38dcb81)：仅收紧旧 claim 的协议族、任务格式、状态和工作流身份；[未执行回归与迁移边界](P0_LEGACY_CLAIM_PROJECTION.md)。尚不具备最终源码签收 SHA，不能编译装机发布来补齐本次文档。以后依据实际最终 SHA 和审批确定集中全量构建范围。

## VNext 并行批次 01 源码检查点
- 最新已合并源码 [3dfe30f](https://github.com/liuanasd/mika/commit/3dfe30f975af6a82a00e9b73a6bc1545bce78a25)：[并行批次差异与待验](VNEXT_PARALLEL_BATCH_01.md)；Relay 另见 [领单租户隔离](P0_RELAY_CLAIM_TENANT_FENCE.md)。旧 `6cb2eaf` 仅是前一源码检查点，**两者都不是最终构建授权**。
- 完整构建、Codex 全仓审查、真实真机验收均尚未执行。后续必须核对旧状态查询端点以及从 accept 后直到真实原生动作的 STOP/撤权，不能将本批局部加固作为隐私、租户、或已在途运行全链验收。

## VNext 并行批次 02
参见 [运行时撤权、状态读取与轨迹准入](VNEXT_PARALLEL_BATCH_02.md)，仍是开发候选；不是最终冻结 SHA。开发执行者按用户最新指示只做源码与汇报，不编译、不派单或部署；完整构建由另行指定执行者接手。实际触屏在途、未知对账与旧入口证明须独立审查。
