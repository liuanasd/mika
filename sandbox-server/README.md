# Aura BYO-VPS Sandbox Server (`aura-sandboxd`)

`sandbox-server` 是 Aura（mika）用户自配 VPS 计算沙盒的服务端组件，采用 **「SSH 仅做加密本地端口转发隧道 + Loopback Go 守护进程 + 受限容器」** 架构，零公网端口暴露、零模型密钥注入。

## 安全边界设计

1. **零公网暴露**：`aura-sandboxd` 强制校验并仅监听 `127.0.0.1:18765`（拒绝绑定非回环地址），不需要域名、HTTPS 证书或开放入站防火墙端口。
2. **SSH 无 Shell 最小权限**：
   - 专用账号 `aura-tunnel` 设为 `/sbin/nologin` 并锁定密码；
   - `authorized_keys` 强制附带 `restrict,port-forwarding,permitopen="127.0.0.1:18765"`；
   - `/etc/ssh/sshd_config.d/99-aura-tunnel.conf` 通过 `Match User aura-tunnel` 锁死 `AllowTcpForwarding local`、`PermitOpen 127.0.0.1:18765`、`X11Forwarding no`、`PermitTTY no`、`PasswordAuthentication no`。
3. **受限容器运行时**：
   - 优先使用 **gVisor (`runsc`)**，宿主内核不支持时平滑降级为标准加固 Docker；
   - 容器参数：`--read-only`、`--user 1000:1000`、`--cap-drop=ALL`、`--security-opt=no-new-privileges`、`--tmpfs /tmp:size=64m`、仅挂载单会话 `/workspace`；
   - 隔离网卡（`aura-sb-<sid>-iso`, `--network=none`）与可选联网网卡（`aura-sb-<sid>-net`, `--network=aura-sandbox-net`）严格分槽；
   - `-net` 专用网桥 `aura-sandbox-net`（`br-aura-sb`）挂载 `DOCKER-USER`（`AURA-SANDBOX-FWD`）与 `INPUT`（`AURA-SANDBOX-IN`）iptables 规则：禁止访问宿主机、回环与内网保留段（`10.0.0.0/8`、`172.16.0.0/12`、`192.168.0.0/16`、`169.254.169.254` 等），仅放行公网出站 DNS(53) 与 HTTP/HTTPS(80/443)；
   - 预装工具（`python:3.11-slim` 五脏俱全精简版）：APT 含 `jq`、`sqlite3`、`zip`/`unzip`、`git`、`curl`、`procps`、`poppler-utils`、`tesseract-ocr`、`tesseract-ocr-chi-sim`、`fonts-wqy-zenhei`、`fontconfig`；Python 含 `numpy`、`pandas`、`sympy`、`pillow`、`matplotlib`、`qrcode`、`openpyxl`、`python-docx`、`python-pptx`、`pypdf`、`pdfplumber`、`reportlab`、`requests`、`httpx`、`beautifulsoup4`、`lxml`、`pyyaml`；配置 `HOME=/workspace` 与 `PIP_TARGET=/workspace/.pylib`，联网时可直接临时 `pip install` 且随会话重置一并清理；
   - 根据宿主机内存自动配额：1G 级 VPS 限制 `384m` / `pids-limit=64`；2G+ VPS 限制 `768m` / `pids-limit=128`；空闲 15 分钟自动回收容器（保留 `/workspace` 文件）。

## 工作区与任务回执边界

- 宿主要求 Linux 5.6+ 的 `openat2`、支持 `renameat2` 的文件系统，以及可信、不可由被挂载会话改写的工作区父目录。需要固定版本 `golang.org/x/sys`（见 go.mod / go.sum）。不支持目录句柄约束时拒绝服务，不回退到字符串路径检查。宿主只对新建文件与目录的描述符设定所有者，不修复已有文件的所有者。
- `POST /sandbox/reset` 必须且只能含显式、规范的 `session_id`（1–64 位 ASCII 字母、数字、下划线或连字符），包括默认会话也要明写。异常请求在触发任何清理前拒绝。目录过深或条目超限时报告失败，不保证已开始的清理可逆。
- `POST /exec` 只提交一次。缺失有效回执为 `UNKNOWN`，不得自动重发；只按已验证的原任务与会话标识对账。`kill_requested/requested` 只说明请求已发起，客户端只在原观察预算内以同一任务和会话继续 GET，不再发送执行或终止请求；不能证明进程退出时返回 `termination_unknown/unconfirmed`。只有对原容器 ID 独立确认退出后才能报告 `killed` 或 `timed_out` 和 `termination=confirmed`，绝不将 CLI 退出视为命令退出或已撤销副作用。
- 追加文本仍使用已授权的 `GET /files/download`、`POST /files/upload`。只接受同一会话、同一路径、完整的至多 2 MiB 旧内容，或已核验父目录下明确的 `404 LEAF_MISSING`。仅后者可使用独立字段 `create_only_path`（不含普通 `path`）并经 `RENAME_NOREPLACE` 发布；父目录缺失、读拒绝、截断、旧协议或响应歧义均不回退为覆盖写。已存在文件仍是读改写，不保证与其他并发写入者之间的原子追加；回执不明时须先核对文件，不能自动重传。
- Android 插件和本机沙箱要求与源码同步重建 `libmikarun.so`（`tools/sandbox/build-native.sh`）。不支持 `--require-owned-lifetime` 的旧库应拒绝启动；插件不回退到裸 shell，禁用网络。以上是接口约束，不代表已完成设备或线上验收。

## 一行安装（Linux VPS，root 执行）

```bash
curl -fsSL https://raw.githubusercontent.com/liuanasd/mika/main/sandbox-server/install.sh | sudo bash
```

安装完成后终端会打印：
- `aura-sandbox://v1?...` 加密配对串（包含 VPS IP、SSH 端口、Bearer Token、Ed25519 私钥与主机指纹）；
- 终端 ASCII 二维码（在 Aura App「设置 → 高级与实验功能 → 计算沙盒」直接扫码或粘贴即可）。

### 卸载

```bash
curl -fsSL https://raw.githubusercontent.com/liuanasd/mika/main/sandbox-server/uninstall.sh | sudo bash
```

## 本地构建与单元测试

```bash
cd sandbox-server
go vet ./...
go test -race -v ./...
CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -trimpath -ldflags="-s -w" -o aura-sandboxd ./cmd/aura-sandboxd
```

## HTTP 接口一览（均需 `Authorization: Bearer <token>`）

| 接口 | 说明 |
| :--- | :--- |
| `GET /health` | 返回在线状态、隔离模式（`gvisor` / `docker`）、剩余/总内存、单容器限额与活跃容器数 |
| `POST /exec` | 执行命令；8 秒内返回 HTTP `200`，超时切换后台异步并返回 HTTP `202` + `task_id` |
| `GET /tasks/{task_id}` | 轮询异步任务状态与输出（断网重连后不丢结果） |
| `POST /tasks/{task_id}/kill` | 强制中止运行中任务并清理容器内对应子进程 |
| `POST /files/upload` | 写入 `/workspace` 文件（防 `..` 及 symlink 越界） |
| `GET /files/download` | 读取 `/workspace` 文件 |
| `POST /sandbox/reset` | 销毁并重建当前会话容器与 `/workspace` |

## 常见问题排查

1. **三项自检第 1 步（SSH 隧道连通性）失败**：
   - 检查 VPS 安全组/防火墙是否放行 SSH 端口（默认 22）；
   - 检查 `sshd -T -C user=aura-tunnel` 确认 `allowtcpforwarding local`、`permitopen 127.0.0.1:18765` 生效；
   - 若 VPS 重装系统导致主机密钥变化，在 VPS 重新运行 `install.sh` 或清除后重新扫码配对。
2. **第 2 步（容器内 `echo ok` 执行）失败**：
   - 执行 `systemctl status aura-sandboxd` 与 `journalctl -u aura-sandboxd -n 50` 查看容器启动报错；
   - 若启用了 gVisor 后个别云主机内核不兼容 `runsc`，可在 `/etc/docker/daemon.json` 移除 `runsc` 运行时后执行 `systemctl restart docker aura-sandboxd`，将自动降级为标准 Docker。
3. **手机端开启了代理/VPN 后连接超慢或失败**：
   - Aura 内置回环客户端已配置 `Proxy.NO_PROXY` 绕过本地代理，SSH 公网握手仍受手机到 VPS 的网络链路质量影响。
