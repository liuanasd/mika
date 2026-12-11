# P0 首批：v1 领取投影在进入任务入口前拒绝错配

开发依据：[端云统一重设计](MIKA_END_TO_END_REDESIGN.md)，[审计](AUDIT_FINDINGS_02A.md) 的 B03 入口核对；关联 MIKA-CLOUD-G04、CL-R01/09、QA-A10/I05/I06。状态 **CODE_CANDIDATE / BUILD_NOT_RUN / DEVICE_NOT_RUN**。

- 线上代码的 v1 领取成功路径表示 RUNNING，返回 task_id、内外 workflow identity/version；原 Android 使用忽略未知键的解码直接传书签给任务入口。本批先检查协议字段、任务格式、运行状态，不允许协议 2 信封混进旧入口；外层 workflow ID 与版本出现时必须精确等于内层，不拒绝无关扩展。HTTP 204 仍直接返回无任务。拒绝码仅为固定 `INVALID_CLAIM_PROJECTION`，不输出载荷。
- 新增解析回归用例；覆盖当前协议形状、旧可选字段、无关扩展、两个 v2 字段标记、错误/缺少状态、坏 task ID、外层 identity/version 不符、错误 JSON。没有改 Relay 端、Caddy 和旧 APK。最终统一构建时跑 `./gradlew :core:test -x repoTest --tests 'com.wangzan101.mika.core.cloud.LegacyClaimProjectionTest'`，本批未执行。
- 不声称历史不含 status 的旧实现兼容性已实测；这类回复现在安全拒绝。暂没有对实际真机端 v1 兼容样本取证，也没有引入真实 v2、授权、设备凭据代次或唯一租约；老链里可能缺失票据绑定和前置读屏/预启动旁路，必须下一小批分开解决，旧待决不重放。
- 后续：把待执行票据绑定设备当前认证代数，身份切换/撤销/迟到回复立即丢弃。再收口前置观察与动作路径、拒绝默认的新入口；没有权限、账本和原生安全实测就不开放。回退仅 `git revert` 本提交，不回滚任何生产配置或数据。
