# Mika Dev OTA：双入口、单一原子版本

## 边界

- 现有固定 OTA 入口保留：`https://mika.152.32.201.122.sslip.io:8091/api/v1/app/latest`。
- 第二个公网入口走现有 Relay origin：`https://mika-relay.tail049c43.ts.net/mika-relay/ota/latest.json`。8091 上的同名路径不在已有 Caddy 路由中，返回 404 不属于第二入口。无需改变 Caddy 配置、443 或 Funnel。
- 两个入口的 `versionCode`、`sha256`、`size`、`apk_download_url` 必须逐字段一致。兼容既有 APK 下载地址。历史 v81/v82 文件不参与此布局。
- 唯一可变的发布指针为 `/mika-relay/ota/current`。每代的 APK 与清单落在 `releases/<versionCode>-<sha256>/`；相同目录不可被写成不同内容。Relay 读一次指针，再用捕获的同一代目录读取清单和 APK，不在同个请求中混读。
- 固定公网目录中的现行清单与固定 APK 名均为指向 `current` 下相应文件的链接。只有文件内容、大小、摘要、设备同签检查与前置权限均满足，才执行同文件系统的符号链接原子替换。下载与清单之间恰遇切换时，客户端必须重新读清单并验证下载摘要，不能继续使用旧下载与新摘要的组合。

## 首次初始化

先完成 Relay 全量测试、SQLite 在线备份、版本替换、活跃任务与数据库校验。基线 VC88 必须从现网 APK 核实签名、摘要、版本、大小。

1. 完整记录现网静态两个文件的摘要、所有者、模式和链路；校验均为普通文件。确认 Relay 目录不是软链接、两个旧目录权限仍在，只变更本次 OTA 数据路径。不得访问或修改 SQLite 权限。
2. 在 OTA 目录内准备仅供发布账号写入的 `releases` 和 `.promotion.lock`。Caddy 对 OTA 根目录和 releases 父目录仅需要遍历，不需要列目录或写权；每代目录仅遍历，清单与该 APK 只读。Relay 保留已有权限。任何 ACL 更改限于本次 OTA 树和指定账户，不改服务配置。
3. 由已有受控发布账号调用 `companions/relay/ops/dev_ota_pointer.py ... bootstrap --expected-sha <实测 VC88_SHA>`。先完整暂存现行 VC88，并验证实际字节后才切换链接；旧文件在同一静态目录中以硬链接留存。未有完整结果时，不运行 VC89 发布。
4. 用 `verify_dev_ota.py` 从外部公网检查两个清单对现行 VC88 的四个字段一致，核对固定路径下载完整摘要；Relay 读通兼容版本后再触发 Dev 构建。

## 构建与推广

`.github/workflows/dev-ota.yml` 只允许目标分支，要求已经上线的 Relay SHA-256。它在签名构建前通过固定主机身份的 SSH 核对服务处于 active 且磁盘二进制 SHA 正确。固定 VC88 签名指纹必须同时匹配仓库保护值、既有秘密配置和实际 APK；没有可信签名不创建临时签名。

显式传入版本号。只编译可用 `publish=false`；推广时还验证现有两个公网入口的基线、已部署 Relay 再核、同签名 APK 重读、版本单调递增、服务器上的暂存 SHA，以及上一代回滚包的完整 SHA。推广后先从两个公网入口复核四个字段，然后从固定 HTTPS URL 流式下载并核对完整字节数与 SHA-256，不跟随重定向。失败只允许将仍然指向本次候选的指针回切至上一代；不覆盖其他并发推进，不删除历史 APK。

资源 Layer-A 的 Ed25519 签名与 Android Dev APK 证书是两条独立信任链。Layer-A 未具备真实批准的信任根时保持关闭，不影响同签 Dev APK OTA。
