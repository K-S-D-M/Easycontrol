# 易控集成组网交接文档

本文档记录「易控集成应用内组网」项目的目标、现状证据、设计方案与开发步骤，供后续接手的开发者或 AI 助手直接开展工作。接手时先完整阅读本文档，再查看上游仓库 yutils/Easycontrol 的最新提交。

## 1. 项目目标

用户外出时，使用主力机（REDMI K90 Max）上的易控连接家里的备用机（SP300，华为 EMUI、Android 10、常开插电），实现远程投屏与控制。

约束条件：

- 主力机日常运行 FlClash（代理与组网一体化），安卓只有一个 VPN 槽位，不能再长期开启官方 Tailscale 客户端抢占槽位。
- 易控被排除在 FlClash 的 VPN 之外时，私网流量不进组网，连接失败；纳入 VPN 时又受 FlClash 配置规则与分应用设置影响，链路不稳定。
- 因此决定将组网能力集成到易控应用内部：易控自身作为一个 Tailscale 节点入网，只有易控的流量走隧道，不占系统 VPN 槽位，不受 FlClash 分应用设置影响。

## 2. 现状与实测证据

设备与网络现状（2026-12-25 实测）：

- SP300 已安装官方 Tailscale 并入网，常开 VPN 与电池白名单已设置；其私网地址、节点名等具体信息记录在用户私有共享记忆库中，不写入本公开仓库。
- SP300 曾出现 Tailscale 显示已连接但路由失效的问题：私网流量未进入组网而走家庭网关，易控连接报「网络不通」。将 SP300 的 Tailscale 开关关闭再打开刷新路由后恢复，私网入站 ADB 随之恢复。此为已知故障模式，再次出现时优先按此处理。
- 主力机 FlClash 组网节点在线，能 Ping 通 SP300（经 DERP 中继，延迟约 500ms），但私网 TCP 入站连接不通，ADB 无线调试配对无法经私网完成。

易控连接测试矩阵（2026-12-25，控制端 → 被控端）：

| 方向 | 参数 | 结果 |
|---|---|---|
| SP300 → K60（红米 K60 至尊版） | 默认（音频开、H265 开、最大大小 1600、60 fps、码率 4） | 远程窗口建立，持续白屏，不自动断开 |
| SP300 → K60 | 降参数（音频关、H265 关、最大大小 1024、30 fps、码率 2） | 仍持续白屏 |
| K60 → SP300 | 默认参数 | 正常出画面，不自动断开 |
| K60 → SP300 | 降参数 | 正常出画面，不自动断开 |
| K90 → SP300 | 默认与降参数，悬浮窗等权限已全部授予 | 白屏后断开 |

结论：

- SP300 编码输出正常，K60 两种参数均可正常解码显示；SP300 作为控制端白屏是其老设备解码或渲染兼容问题，与本项目目标无关。
- K90 白屏断开的问题在控制端一侧，需结合日志定位；易控当前日志只写系统 logcat（标签 Easycontrol_ 开头），应用内无日志导出入口，这是本次改造要补齐的功能之一。
- 连接超时当前为 15 秒（`ClientStream.java:42`），私网经 DERP 中继延迟高时，ADB 握手加服务端推送与启动容易超时，需延长。

## 3. 方案设计：应用内用户态 Tailscale

采用方案 A：内嵌 tsnet（Tailscale 用户态网络库，Go 实现），经 gomobile 绑定生成 AAR 供 Android 应用调用。

方案对比结论：

- 方案 A（内嵌 tsnet，用户态）：不占 VPN 槽位；家里无需新增服务端，SP300 现有 Tailscale 节点直接可用；登录可用 auth key 或浏览器交互登录；包体积每 ABI 约增加 8MB（压缩后）；许可证 BSD-3，与本项目 GPL-3 兼容。已有多个真实项目验证此路线。
- 方案 B（内嵌 WireGuard）：家里需要 WireGuard 服务端（公网 IP、DDNS 与端口转发），SP300 无 root 无法做服务端，只能依赖电脑或路由器常开；外出网络 UDP 可能受限。不采用。
- 方案 C（集成官方 Tailscale VPN 服务）：占用 VPN 槽位，与 FlClash 冲突，违背项目初衷。不采用。

### 3.1 关键设计：只让 ADB 一条连接进隧道

易控已有 ADB 中转回退机制：直连被控端服务端口失败时，音视频流改走 ADB 端口转发。因此隧道模式下只需让 ADB 连接进入隧道，服务端口流量全部经 ADB 中转，无需逐个改造 Socket 创建点，改动面很小。

具体落点（行号以 fork 时上游最新提交为准，改动前请重新核对）：

- `adb/TcpChannel.java:14-16`：唯一的 ADB Socket 创建点。隧道模式时改为连接本地回环代理端口，由 Go 侧监听 127.0.0.1 并转发到被控端私网地址的 ADB 端口，Java 侧几乎零改动。
- `adb/Adb.java:31-32`、`client/tools/AdbTools.java:26-33`：连接入口，在此判断设备是否启用隧道模式，并确保内嵌节点已启动。
- `client/tools/ClientStream.java:120-129`：服务端口直连逻辑；隧道模式下跳过直连，直接走 `ClientStream.java:151-154` 的 ADB 中转（`adb.tcpForward`）。
- `client/tools/AdbTools.java:133-134`（isPortOpen）、`helper/PublicTools.java:198-199`（局域网扫描）：隧道模式下跳过或改走本地代理端口。
- `client/tools/ClientStream.java:42`：连接超时 15 秒，隧道模式下延长（建议 60 秒），并区分超时与拒绝的错误提示。
- 新增 Go 桥接包：tsnet 节点 Start/Stop/Status、本地回环转发、登录链接回调。
- 新增设置页：隧道开关、auth key 输入、交互登录链接、节点状态显示。
- 新增前台服务：连接期间保活，并提示用户加入电池白名单；节点仅在易控使用时启动，不常驻。
- 新增日志导出：应用内日志落盘并可导出分享，替代当前仅 logcat 的方式。

### 3.2 其他注意事项

- `easycontrol/app/build.gradle:10` 当前 minSdk 23，gomobile 绑定通常要求 androidapi 26，需将 minSdk 升至 26 或使用 flavor 区分；目标设备均满足 Android 8.0 以上。
- Android 应用无 netlink 权限，网络切换时需将接口变化喂给 tsnet 的 netmon，已有项目趟过此坑，照做即可。
- DERP 中继时延迟高，视频流再经 ADB 中转叠加，画质参数需调低（建议默认最大大小 1024、30 fps、码率 2、关闭 H265 与音频）；能直连时无此问题。
- 同步上游：开发前先同步 yutils/Easycontrol 最新提交，之后定期同步；上游原项目 mingzhixian/Easycontrol 已于 2024 年停更，不以其为基线。

## 4. 开发步骤

1. 新建 Go 桥接模块，gomobile bind 生成 AAR；在测试工程中验证本地回环转发能拨通被控端私网 ADB 端口。
2. 易控新增隧道设置页与节点启停，`TcpChannel` 按设备开关切换连接目标地址。
3. 隧道模式强制 ADB 中转，延长连接超时，新增日志导出。
4. 构建测试包安装到主力机，在外出流量环境（关闭 Wi-Fi）下实测连接 SP300；FlClash 分应用设置保持原样，不依赖其排除或纳入配置。
5. 验证通过后同步上游最新提交，再决定是否公开 fork 与提交上游 PR。

## 5. 验收标准

- 主力机在外出流量环境下，FlClash 正常开启，易控经内嵌隧道连接 SP300 成功出画面，可触控操作，连接保持 10 分钟不断开。
- 断开后重新连接成功；切换 Wi-Fi 与移动数据后可恢复连接。
- 日志可从应用内导出，连接失败时日志能区分网络不通、超时、未授权三类原因。
- 局域网直连原有功能不受影响。

## 6. 安全要求

- auth key 使用限时或一次性、带标签的密钥，配合后台 ACL 仅允许访问指定设备指定端口；密钥不进入本仓库、不写入文档与提交历史。
- 节点状态文件存放在应用私有目录，不导出、不共享。
- 交互登录链接仅在用户本人浏览器打开授权。
- 公开仓库隐私红线：提交邮箱使用 noreply；真实邮箱、手机号、IP 地址、设备序列号、密钥不得进入代码、文档、截图与提交历史；推送前先做隐私扫描。
- 界面文案、文档、注释与提交信息使用标准书面语，术语统一。

## 7. 仓库与本地路径

- 上游仓库：https://github.com/yutils/Easycontrol（易控雨季版，活跃维护，支持安卓 17，scrcpy 协议同步至 v4.x）
- 本 fork：https://github.com/K-S-D-M/Easycontrol
- 本地克隆：`~/workspace/Easycontrol-fork`（origin 为 fork，upstream 为 yutils/Easycontrol）
- 原版克隆（仅作参考）：`~/workspace/Easycontrol`（mingzhixian/Easycontrol，已停更）
- 设备私网地址、节点名、auth key 等具体信息在用户私有共享记忆库中，接手时向用户索取，不写入本仓库。

## 8. 开发进度

### 2026-12-25 第一轮（进行中）

已完成：

- Go 桥接模块 `tailnet/bridge/bridge.go`：tsnet 节点 Start/Stop/Status/AuthURL、本地回环转发 Forward/CloseForward、交互登录链接轮询回调；`tailnet/build-aar.sh` 经 gomobile 生成 AAR（arm64/arm，androidapi 26，Java 包名 `top.saymzx.easycontrol.tailnet`）。AAR 不入库，构建前先运行该脚本。
- Java 集成：`tunnel/TunnelManager.java` 管理节点启停与转发；`AdbTools.connectADB` 隧道模式改连本地回环端口，缓存键含模式，在线探测对隧道设备不做直连误判；`ClientStream` 隧道模式跳过服务端口直连、强制 ADB 中转。
- 连接超时改为设置项可调（隧道设置页，0 为自动：直连 15 秒、隧道 60 秒），不再写死。
- 日志落盘：`PublicTools.logToast` 同时写应用外部文件目录 `easycontrol.log`（带时间戳、1MB 滚动截断），经 ADB 读取，不做应用内导出界面。
- 设置界面：新增隧道设置页（总开关、登录密钥、节点名、连接超时、启动节点、节点状态），入口在设置页；设备编辑页参数组新增「经隧道连接」开关，Device 新增 `useTunnel` 字段，数据库版本 25 升至 26。
- minSdk 23 升至 26，ABI 收窄为 arm64-v8a 与 armeabi-v7a。

待完成：

- Go 依赖下载与 `go mod tidy`（tailscale.com v1.106.8），gomobile 生成 AAR 并核对生成类名与 TunnelManager 调用一致。
- 构建 debug APK，装到备用机验证不崩溃、设置页可用；主力机无法远程安装，APK 交付用户安装。
- 使用限时带标签 auth key 实测节点入网与经隧道连接被控端私网 ADB 端口（密钥由用户在后台生成，不入库）。
- 前台服务保活与电池白名单引导（当前节点随应用进程运行）。

### 2026-12-25 第一轮续

- Go 依赖已下载完成（tailscale.com v1.106.8），桥接包本地 `go build` 通过。
- 新增 CI 工作流 `.github/workflows/build-debug.yml`：gomobile 生成 AAR 后构建 debug APK 并上传产物。本地 gomobile bind 因算力受限耗时较长，构建以 CI 为准；本地已装 Go 1.25.5、NDK r27c、Android SDK 35。
- CI 构建成功（运行 51775440871），debug APK 约 78MB（双 ABI 内嵌 Go 运行时），产物已下载至本地 `build-output/`（不入库）。
- 备用机远程安装该 APK 时 ADB 通道挂起、随后设备离线，安装与启动验证未完成；下次先恢复备用机私网路由（Tailscale 开关关开一次）再重试，或直接交付用户在主力机安装验证。
- 待办不变：auth key 实测入网与隧道连接、前台服务保活、APK 体积优化（可考虑只保留 arm64）。

## 9. scrcpy 上游同步评估（2026-12-26）

### 9.1 版本现状

- Genymobile/scrcpy 最新正式版为 v5.2（2026-12-22 发布，master 提交 `ac19d5f`）；v5.1 为 2026-12-11，v5.0 为 2026-10-05，v4.1 为 2026-07-12。
- 本 fork 继承 yutils 雨季版，其说明为「scrcpy 协议同步至 v4.x」。但需注意：易控服务端并非 scrcpy 上游服务端代码的直接副本，而是借鉴其原理的自研实现。服务端位于 `easycontrol/server/`，共约 20 个 Java 文件：`Server.java`（双 Socket 主通道与视频通道）、`entity/Options.java`（自定义键值参数，如 `serverPort`、`maxSize`、`supportH265`）、`helper/VideoEncode.java`（MediaCodec 编码，协议字节 0=H264、1=H265、2=AV1 保留）、`helper/AudioCapture.java` 与 `AudioEncode.java`、`helper/ControlPacket.java` 及各系统服务包装类。协议为易控自定义协议，与 scrcpy 官方协议不兼容，不能通过合并上游提交直接升级。

### 9.2 并入方式与改动面

「并入最新提交」实际是选择性移植上游服务端改进到自研服务端，并同步改造安卓客户端解码与控制通道，涉及文件：

- 服务端：`Server.java`（连接与心跳）、`VideoEncode.java`（编码参数与关键帧配置包）、`AudioCapture.java`（音频采集范围）、`entity/Device.java`（显示与分辨率）、`wrappers/` 下各包装类（Android 17 接口适配）。
- 客户端：视频解码、控制包解析、设备参数设置界面与数据库字段。
- 风险：协议字段变更必须服务端与客户端同版本发布；旧设备（Android 10）对新编码与虚拟屏特性的支持有限，移植时须保留降级路径，并以 K60 与 SP300 双机矩阵复测。

### 9.3 v4.1 至 v5.2 变更的实际价值

v5.0 至 v5.2 的多数变更面向桌面客户端（FFmpeg、SDL、UHID 键盘、Windows 构建、硬件解码），对安卓控制端无直接价值。与本项目相关的服务端侧改进仅有：关键帧前置配置包（录制与中途接入更稳）、音视频 Socket 发送超时（慢链路下更早发现断开）、音频采集覆盖全部 usage、虚拟屏桌面模式与命名、Android 17 虚拟屏启动应用修复。其中对当前目标（外出经隧道连接 SP300，Android 10）有实际价值的主要是 Socket 发送超时与关键帧配置包两项；虚拟屏与桌面模式对 SP300 无效，对 K90 作为被控端时才有意义。

### 9.4 结论与建议时机

- 可以并入，但形式是选择性移植而非合并上游代码，工作量估计：仅移植 Socket 超时与关键帧配置包约 1 至 2 天含双机复测；全面对齐 v5.2 服务端能力（含虚拟屏、AV1 编码）约 1 至 2 周，且协议变更风险高。
- 建议时机：先完成组网验收（auth key 入网、K90 外出流量连接 SP300 出画面），再做选择性移植。理由：当前阻塞点是组网登录与 K90 白屏定位，与 scrcpy 版本无关；先同步上游会扩大变量，不利于定位。组网验收通过后，按「Socket 超时 → 关键帧配置包 → 音频采集范围」顺序逐项移植，每项单独提交并双机复测。

## 10. 交互登录修复（2026-12-26）

- 根因：内嵌节点在 Android 上报 `tsnet.Up: tsnet: route ip+net: netlinkrib: permission denied`。应用 UID 无 NETLINK_ROUTE 权限，Go 标准库 `net.Interfaces()` 失败，netmon 无法启动，节点在生成登录链接前即退出，故浏览器从未被调用。
- 修复：桥接包引入官方 Android 适配包 `tailscale.com/feature/androidbin`（接口列表回退、Android DNS、系统 CA 证书）；登录链接三重捕获（tsnet UserLogf/Logf 解析、状态轮询、回调），状态新增 `waiting-login`，登录链接写入日志；日志文件改放公共下载目录 `Download/easycontrol.log`（MediaStore 写入）。
- 提交：`9f347a3`（登录回调与日志目录）、`dbd5134`（androidbin 适配），CI 51831359217 构建成功。

## 11. 四家审查 P0 修复与启动阶段日志（2026-12-28）

- 节点启动失败清理：`tailnet/bridge/bridge.go` 的 `Start` 在 `s.Up` 失败时关闭节点与全部转发、清空登录链接、状态回 `stopped`，可直接重试，不再误报「节点已启动」；`Stop` 同步清空登录链接。
- 交互登录与连接超时解耦：无 auth key 时 Go 侧入网超时独立为 10 分钟；`TunnelManager.ensureStarted` 不再以方法锁阻塞整个登录过程，并发等待上限 11 分钟；`ClientStream` 在隧道节点就绪后才启动连接超时计时，登录耗时不误触发连接超时。隧道生效判断统一为设备勾选且总开关开启。
- 登录链接脱敏：链接只打开浏览器，不写入公共下载日志；桥接层阶段日志与 tsnet 内部日志回传前均将登录链接替换为脱敏标记，日志只保留 `waiting-login` 等阶段信息。
- 启动阶段日志：桥接层新增 `OnLog` 回调，记录创建节点、开始入网、状态轮询、后端状态变化、LocalClient 与状态获取失败（同类错误 15 秒节流）、获取登录链接、入网成功或失败清理；tsnet 内部日志脱敏后一并回传，Java 侧以 `tunnel-stage` 标签写入 `Download/easycontrol.log`，用于定位停在 `starting`、profile migrate 后未进入登录流程的挂起。
- 附带修复：隧道设置页节点状态文字改用主题主文字色并定时刷新；日志文件 MediaStore 查询只按文件名并校验下载目录前缀、复用已有条目，MIME 改为 `application/octet-stream`，避免重名为 `easycontrol.log (N).txt`，滚动计数以已有文件大小初始化。

## 12. 开发期热更新方案（2026-12-28）

- 目的：开发期频繁迭代隧道桥接与连接逻辑时，不重装应用即可换代码。不是应用内更新，不面向正式用户。
- 机制：测试包（`ENABLE_DEBUG_FEATURE=true`，包名带 `.debug`）启动时由 `hotfix/HotModuleLoader.java` 从应用外部文件目录 `hotfix/module.dex` 经 `DexClassLoader` 加载模块（接口 `hotfix/HotModule.java`，实现类 `top.saymzx.easycontrol.hotfix.ModuleImpl`，示例源码在 `hotfix/module/`）；推送经 ADB 或局域网文件传输到该目录，重启进程后生效。加载结果与模块标记写入日志（`hotfix` 标签），隧道设置页状态区同步显示标记。
- 脚本：`scripts/hot-build.sh` 编译模块 dex（需 JDK 与 SDK build-tools 的 d8）；`scripts/hot-push.sh [adb-serial] [dex 路径]` 推送并重启应用。
- 边界：仅 Java/Kotlin 逻辑可热替换；Manifest、权限、资源、原生库（含 Go 桥接 AAR 的 .so）改动仍需重装。正式版 `ENABLE_DEBUG_FEATURE=false`，不加载任何外部 dex，不带热更新通道。
- 后续：隧道与连接逻辑中需频繁迭代的部分逐步收敛到 `HotModule` 接口之后，届时改逻辑只推 dex；接口变更本身仍需重装一次。

## 13. profile migrate 挂起修复（2026-12-28）

- 现象：SP300 与 K60 启动内嵌节点后，阶段日志停在 `pm: migrating "ipn-android" profile to new format`，之后无 `waiting-login`、无浏览器弹出；状态文件仅为 `{}`，默认路由为空。
- 根因判断：Android 无 `/etc/resolv.conf`，Go cgo 解析器解析控制面域名挂起，后端停在 profile 迁移之后、进入登录流程之前；同时状态轮询经 LocalClient 与 `Up` 并发触发 `doInit`，且 tsnet 内部日志在持有 ipn 锁时同步回调 Java 写文件，均有阻塞后端风险。
- 修复（提交 `5aa5901`）：桥接包 `init` 设置 `GODEBUG=netdns=go` 强制纯 Go 解析器；`Start` 先显式 `s.Start()` 再启动状态轮询与 `s.Up`；阶段日志改为队列异步回传，队列满丢弃不阻塞；状态轮询单次超时 5 秒。
- 构建：CI 52189642831 成功，预发布 `test-20261228b`。真机验证待补：SP300 装包后启动节点应进入 `waiting-login` 并弹出浏览器，日志无登录链接原文，失败可重试。验证时 SP300 休眠离线，未能完成装机实测。

## 14. arm64 精简包与 SP300 实测（2026-12-28）

- 构建精简为 arm64 单架构：`tailnet/build-aar.sh` gomobile 目标只保留 `android/arm64`，`easycontrol/app/build.gradle` 第 15 行 `abiFilters` 只保留 `arm64-v8a`（提交 `236805c`）。CI 52192058198 成功，debug 包由约 81MB 降至 38MB，预发布 `test-20261228c`。
- SP300 分片推送安装成功（MD5 一致），启动正常，热更新标记 `hotfix-v1` 仍生效。
- 节点登录仍未越过挂起：阶段日志在 Engine created 后报 DNS 解析走 `[::1]:53` 被拒绝并尝试 bootstrap，随后停在 `pm: migrating "ipn-android" profile to new format`，等待约 2 分钟无 `waiting-login`、无浏览器弹出，日志无登录链接原文。纯 Go 解析器未解决，DNS 服务器地址注入为下一步排查方向。

## 15. 节点登录挂起真根因与修复（2026-12-28）

- 现象复盘：节点停在 `pm: migrating "ipn-android" profile to new format` 并非挂起，而是进程随即崩溃重启，日志文件只记录到崩溃前一行。logcat 原文：`panic: no safe place found to store log state`，SIGABRT。Android 应用进程无 HOME、缓存与临时目录环境，logpolicy 找不到日志状态存放位置而 panic。
- DNS 侧结论：gomobile 为 android+cgo 构建，解析应走 cgo/bionic 系统 dnsproxyd；此前强制 `GODEBUG=netdns=go` 反而切到无 `/etc/resolv.conf` 的纯 Go 解析器，默认向 `[::1]:53` 查询被拒绝。已移除强制纯 Go（提交 `7718eb5`，`tailnet/bridge/bridge.go` 第 42 行起注释说明）。
- 修复（提交 `32215ed`）：`Start` 启动前把 `TS_LOGS_DIR`、`HOME`、`TMPDIR` 指向应用私有状态目录；附带修复崩溃重启后设置页 `ViewTools.setLocale` 空指针。另加启动看门狗（提交 `c927a2f`）：后端启动 20 秒未返回时记录 goroutine 栈。
- 真机验证（SP300，arm64 精简包分片安装）：节点越过 profile migrate，后端状态 `NeedsLogin`，进入 `waiting-login`，浏览器自动弹出 Tailscale 登录页，控制面注册请求成功返回 authURL；日志中登录链接已脱敏。未完成登录批准，待用户在主力机授权后验收跨网络连接。

## 16. 热更新动态 UI 扩展位（2026-12-28）

- 目的：以后新增按钮、开关、文本或列表项时只推热更新模块 dex，不再重装底包。底包预留挂载点，模块声明控件，底包按声明动态渲染为与内置设置项一致的卡片。
- 挂载点（`hotfix/HotMount.java`）：`main` 主页标题栏下方、设备列表上方；`set` 设置首页入口下方；`general_set` 通用设置页内置项下方；`tunnel_set` 隧道设置页运行日志入口下方、节点状态上方。模块缺失、未声明或声明异常时挂载点隐藏且不占位，页面与无模块时一致。
- 声明方式：模块实现 `HotModule.uiItems(mountPoint, host)`，按挂载点返回 `HotUiItem` 清单。工厂方法：`button(id, title, subtitle, onClick)`、`listItem(...)`、`switchItem(id, title, subtitle, checked, onCheckedChange)`、`text(id, title, subtitle)`。回调经 `HotHost` 使用宿主能力：`toast`、`log`、模块私有持久化 `getBoolean/putBoolean/getString/putString`，以及 `context()` 转型为 Context 调用 Android API（模块编译需 android.jar，`scripts/hot-build.sh` 在设置 ANDROID_HOME 时自动加入）。控件文案由模块直接提供字符串，不走底包资源文件。
- 接口版本化：`HotModule.API_VERSION=2`；版本 1 仅标记，版本 2 增加动态 UI。新增能力以默认方法追加，旧模块无需改动继续加载；模块以 `apiVersion()` 声明编写版本，加载日志同步记录。
- 示例与空模块：`hotfix/module/` 示例模块标记 `hotfix-v2-ui`，在四个挂载点各声明一个控件；`hotfix/module-empty/` 空模块标记 `hotfix-empty`，不声明控件，用于验证动态控件消失。`scripts/hot-build.sh` 同时产出 `hotfix/module.dex` 与 `hotfix/module-empty.dex`，CI 产物一并附带。
- 边界：全新页面类型（新 Activity）、新挂载点、Manifest、权限、资源文件与原生库改动仍需重装底包；已有挂载点内的控件增删改与回调逻辑只推 dex。

## 17. 被控端入站转发（2026-12-28）

- 现象：K90 与 SP300 易控内嵌节点均 running 后，K90 经隧道拨 SP300 易控节点私网地址 5555 被拒绝（connection was refused），拨 SP300 官方 Tailscale 节点地址超时。tsnet 节点本身不把入站连接转发到本机端口，被控端必须显式监听。
- 实现（`tailnet/bridge/bridge.go`）：节点入网成功后 `startInbound` 在 tsnet 节点上监听 tcp 5555（ADB）与 25166（易控服务），入站连接转发到本机 `127.0.0.1` 对应端口；监听、入站连接与本机连接失败均写阶段日志。`Stop` 与启动失败清理时关闭全部入站监听。
- 用法：主控端设备地址填被控端易控节点私网地址（非官方客户端节点地址），勾选「经隧道连接」。

## 18. 日志脱敏补强与进程退出记录（2026-12-28）

- 现象：tsnet netmap 日志含账号邮箱（`u=` 字段）与公网 IP 端点，用户复制日志转发时会带出个人信息。此前脱敏只覆盖登录链接与 auth key。
- 修复：Go 桥接 `sanitizeLog` 与 Java `AppLog.sanitize` 双层脱敏账号邮箱与公网 IPv4/IPv6；私网、CGNAT 组网段（100.64.0.0/10）、回环、链路本地、ULA 与基准测试段（198.18.0.0/15）地址及 peer 短 ID 保留。历史日志文件在读取展示与复制前再脱敏一次。桥接层新增 `bridge_test.go` 覆盖上述规则。
- 闪退排查：2026-12-28 19:25 主力机节点启动后约 7 秒进程重启，日志无 Java 未捕获异常记录，属原生层崩溃或系统杀进程，Java 处理器无法捕获。`AppLog.init` 新增读取系统 `ApplicationExitInfo`（API 30+），下次启动时把上次异常退出原因、状态码与说明写入日志，便于区分原生崩溃、内存不足与信号终止。

## 19. 隧道连接卡在 ADB 阶段深查（2026-12-28）

- 证据链（SP300 logcat）：20:50:41 adbd 对主控端密钥 `adb client authorized`（授权已通过，无授权框）；20:51:00 adbd 尝试连接 tcp:25166 被拒绝（服务端尚未监听）；20:51:01 服务端 `Server` 主入口启动；20:51:21 服务端进程 `System.exit(0)` 自行退出。期间 25166 无入站连接，主控端音视频流从未连上。
- 根因三叠加：1）服务端等待客户端连接的看门狗仅 20 秒（`Server.java` timeoutDelay），中继抖动下客户端来不及连上音视频流即被误杀；2）调试包每次连接都重推服务端 jar（约 650KB），中继下耗时十余秒，挤占连接超时窗口；3）隧道模式音视频流走 ADB 中转，ADB 多路复用在 peer 握手不稳时打开流耗时长。局域网直连（K60 控制 SP300）三者均不触发，故成功。
- 修复（提交 8334c11）：服务端连接等待看门狗独立放宽至 120 秒（心跳超时仍 20 秒）；服务端 jar 远端大小与本地一致时跳过推送；隧道模式音视频流经隧道直连被控端 25166 入站转发，不再走 ADB 中转，单次拨号超时 10 秒、重试用满连接超时窗口。
- 验证：CI 52299146614 成功；新服务端 jar 664754 字节，SP300 旧 jar 664742 字节，首次连接重推一次后跳过。整包经中继推送速率过低未装完，待主控端装新包实连验收出画面。

## 20. 应用内热更新拉取（2026-12-29）

- 背景：热更新模块此前只能经 ADB 推送，主力机无 ADB 通道，每次改 Java 逻辑仍要装包。改为应用内拉取后，装一次带此功能的底包，后续逻辑与动态控件更新只点「检查热更新」。
- 发布侧：CI 每次 push 构建后，把 `hotfix/module.dex` 与 `hotfix/module.json` 覆盖发布到预发布标签 `hotfix`（`.github/workflows/build-debug.yml`，`contents: write`）。清单由 `scripts/hot-build.sh` 生成，含 marker、apiVersion、sha256、size。
- 应用侧（`hotfix/HotUpdateManager.java`）：设置页「检查热更新（当前标记）」拉取固定地址清单，比对标记与接口版本；确认后下载 dex，SHA-256 校验并试加载（标记一致、接口版本不高于底包）通过才替换，旧模块备份为 `module.dex.bak`；任一步失败删临时文件、旧模块原样保留。下载经隧道代理设置（auto 探测 127.0.0.1:7890），无代理直连。重启进程后生效，弹窗可立即重启。
- 回滚：`HotModuleLoader` 加载 `module.dex` 失败时自动回滚 `module.dex.bak`，再失败回退内置逻辑。
- 边界不变：Manifest、权限、资源、原生库与新挂载点仍需装底包；仅测试包启用，正式版不带此通道。模块逻辑需逐步收敛到 HotModule 接口之后才能热替换，底包内未收敛的 Java 改动仍需装包。
- 验证（SP300）：装新底包后当前标记 `hotfix-empty`，点「检查热更新」发现 `hotfix-v3-pull`，下载校验通过、旧模块备份 916 字节，立即重启后设置页显示 `检查热更新（hotfix-v3-pull）` 且动态示例条目出现。提交 `ed6d123`，CI 52355380037 成功。

## 21. 日志自动清理（2026-12-29）

- 现象：旧版本把日志写公共下载目录，MediaStore 重名生成 `easycontrol.log (1).txt` 等副本长期积存；应用专属日志目录虽有轮转（3 份 × 1MB），超份数残留无清理。
- 实现（`helper/AppLog.java`，提交 ce9ead2）：启动时后台清理一次。下载目录遗留副本（`easycontrol.log`、`.txt`、` (N).txt`、`.N` 形态）经 MediaStore 删除本应用条目、直接文件兜底，只保留最新 1 份；专属目录删除超出保留份数的轮转文件与未知后缀残留，总量超过 3MB 时从最旧轮转文件起删除（当前文件不删）。清理结果写入日志。
- 验证（SP300）：预置下载目录副本 3 份（归属改本应用模拟旧版本写入）加原有 1 份共 4 份，专属目录预置 `.3`、`.5`、`.bak` 残留 3 份；装新包启动后下载目录剩最新 1 份，专属目录残留清零，日志记录两次各删除 3 份。CI 52355807980 成功，产物 `Yikong-Yuji_v1.6.3_20261229-42.apk`。
