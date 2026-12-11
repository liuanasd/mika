# B01.1 — 声明级依赖基线（非完整 SBOM）
固定源码 0a6c8d77580945da497fa43308f9a59312000abf；证据 gradle/libs.versions.toml、app/build.gradle.kts、core/build.gradle.kts、companions/relay/go.mod、sandbox-server/go.mod、companions/mika/pyproject.toml、licenses/THIRD_PARTY_NOTICES.md 与完整树枚举。这里只记录声明与仓库自述许可，未解析 transitive dependency graph 或验证二进制/实际打包清单；不宣布合规通过。

| 类别 | 已核实声明版本 |
|---|---|
| Gradle / AGP / Kotlin | 8.11.1 / 8.7.3 / 2.1.20 |
| Compose BOM / Activity Compose / Window / Metrics | 2024.12.01 / 1.9.3 / 1.3.0 / 1.0.0-beta01 |
| Protobuf / 插件 / OTel proto | 4.36.2 / 0.9.5 / 1.11.1-alpha |
| OkHttp / Kotlin serialization / coroutines | 4.12.0 / 1.7.3 / 1.10.2 |
| Commons Compress / XZ / Conscrypt（测试） | 1.28.0 / 1.10 / 2.7.0 |
| AndroidX WebKit / CommonMark | 1.12.1 / 0.30.1 |
| ML Kit OCR（中/英） / ZXing / Shizuku | 16.0.1 / 3.5.3 / 13.1.5 |
| Konfetti / JSch / Bouncy Castle / Haze | 2.0.5 / 2.28.9 / 1.87 / 1.5.2 |
| Media3 / ONNX Runtime | 1.5.1 / 1.20.0 |
| JUnit / AndroidX Runner / Ext JUnit / Espresso | 4.13.2 / 1.7.0 / 1.3.0 / 3.7.0 |
| Relay | go 1.23; coder/websocket 1.8.15; modernc.org/sqlite 1.34.5（go.mod 标为 indirect，但 control_store.go 直接 blank import）；另有 humanize 1.0.1、uuid 1.6.0、go-isatty 0.0.20、go-strftime 0.1.9、bigfft 0.0.0-20230129092748-24d4a6f8daec、x/sys 0.22.0、modernc libc 1.55.3 / mathutil 1.6.0 / memory 1.8.0 |
| 沙箱 Go / CLI | go 1.22 / Python >=3.10（CLI pyproject dependencies=[]） |

版本清单不能证明依赖仍受支持、无漏洞或已解析成功。未运行网络漏洞扫描、依赖解析、许可证扫描。
## 仓库中需要额外验证的二进制
按 Git tree 报告字节数，未下载或校验内容。
| 文件 | 字节 |
|---|---:|
| app/libs/sherpa-onnx-2.0.3-static.aar | 39999115 |
| app/src/main/assets/runtime/rootfs.tar.xz | 59144348 |
| app/src/main/jniLibs/arm64-v8a/libmikarun.so | 20312 |
| app/src/main/jniLibs/arm64-v8a/libproot.so | 181824 |
| app/src/main/jniLibs/arm64-v8a/libproot_loader.so | 17672 |
| gradle/wrapper/gradle-wrapper.jar | 43583 |

另有测试音频、终端 JS 与图标等资源，未完整逐项核验。此表非二进制穷举。
## 许可与待核验
- 根 LICENSE Apache-2.0；NOTICE、companions 对应 LICENSE 均保留。
- 仓库 notices 声明 Kotlin/Coroutines/Serialization、AndroidX、OkHttp、Commons、ZXing、Shizuku、sherpa-onnx 等 Apache-2.0；Protobuf BSD-3-Clause、CommonMark BSD-2-Clause、XZ 0BSD、xterm.js MIT。来源是仓库自述，需以真实 artifact 许可交叉验证。
- PRoot GPL-2.0-or-later，talloc LGPL-3.0-or-later，Alpine rootfs 各软件包许可证；notices 声称提供补丁及对应源码包。实际源码供应、链接方式、发行物一致性仍未验证。保留 licenses/GPL-2.0.txt、GPL-3.0.txt、LGPL-3.0.txt 和第三方 notices；禁止仅用根许可证覆盖二进制及其义务。
- 资源许可：现有 MCP 品牌 logo notices 包含 CC0/MIT 声明，品牌标志另有权利边界。Apple 专有字体/SF Symbols/音效不直接纳入 Android；原生自有/经审开源资源待 B19 逐项核对。
## SBOM/签名交付门禁（待执行）
1. 在隔离构建环境从固定 SHA 解析 app releaseRuntimeClasspath/debugRuntimeClasspath、core runtimeClasspath 与构建插件，记录组件坐标、版本、来源、散列、SPDX 标识及传递边；如无法解析标 BLOCKED。
2. Relay、sandbox-server 分别 go list -m -json all（按模块），核对 go.sum、实际构建产物及工具链；Python connector、插件和嵌入资源另列。
3. 计算仓库二进制 SHA-256，对 app/libs/README.md、实际 rootfs 包清单、源包与补丁、发布物内容做交叉验证；生成 SPDX 或 CycloneDX 实际清单及 notices 差异；不要把声明级表命名为已验证 SBOM。
4. 用户持有已安装原版证书、签名工具及候选构建，使用 apksigner verify --print-certs 和包信息工具本地比较 applicationId/versionCode/证书及构建 SHA；报告仅比较结论、必要证据在私有存储。不要将密钥、指纹或设备标识写进公开仓库。
5. 失败/未知阻止公开发布，不阻止安全隔离的静态设计；修订 B01.2/B09/B27 记录。当前状态 NOT_RUN/BLOCKED（没有完整构建/设备证据）。
