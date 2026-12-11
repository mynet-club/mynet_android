# MyNet Android 产品化规格与开发路线（ANDROID_PRODUCT_SPEC）

- **状态**：Approved（Phase 1 & Phase 2 基础底座已完成实机连通）
- **目标版本**：`v0.1.0-beta`（产品化首发）
- **仓库位置**：`github.com/mynet-club/mynet_android`（私有）
- **构建边界**：所有 Android SDK / NDK 27 / Gradle / Go Android 交叉编译均在构建机 `root@192.168.100.20:/opt/mynet-club/mynet_android` 执行；本地 macOS 仅作源码同步与 `adb` 装机实测。

## 1. 产品定位与设计原则

MyNet Android 是 MyNet 统一组网体系的移动端正式客户端，面向日常移动办公、远程回家访问内网服务（NAS / 影视 / 开发机）与跨网协作场景。

- **品牌与命名**：应用对外名称统一为 **MyNet**，退场所有 PoC / 调试文案（如 `GNB Android PoC`、`node.conf`、`64:ff9b::/96` 路径提示等）。
- **单域名心智**：对齐 `mynet_gui`，用户只需记住自己的网络区网关域名（`<slug>.mynet.club`）；若使用通用网关（`gw.mynet.club`），引导选择租户/网络区，绝不直接向用户暴露原始 403 JSON。
- **技术细节收纳**：普通用户主流程零配置、零专业术语；MTU、IPv6 路由开关、自定义 DNS、实时 `std.log` 与诊断导出统一收进 **专家模式**（默认折叠）。
- **零外部进程依赖**：数据面使用内嵌 `libgnb.so`（上游 OpenGNB 1.6.9 + `b6eaa21` 队列修复），控制面使用内嵌 `libmynet_agent.so`（Go `-buildmode=c-shared`，复用 `mynet_agent` 的网关中继、密钥生成、配置投影、WS 长连接与 30 秒节点面签名心跳），与 `GnbVpnService` 同进程由前台服务保活。

## 2. 信息架构与核心功能

### 2.1 首次引导（Onboarding）
未检测到有效节点配置时自动进入引导视图，提供两条零门槛上线路径：
1. **扫码 / 配对码免登录直连（主推）**：扫描或粘贴控制台生成的 64 位配对码 / 二维码链接 → 自动解析网关与 Token → 本地生成 Ed25519 私钥（私钥绝不离机）→ 完成认领并拉取配置包 → 直达首页一键连接。
2. **账号登录**：输入网络区网关 + 邮箱密码（严格密文）→ 拉取账号下节点列表 → 点击认领已有设备或绑定本机。

### 2.2 主界面（3 Tab）
1. **首页（连接）**
   - 顶部状态卡：设备名称 / 节点 ID、虚拟 IP、网关、控制面在线状态圆点（WS 与心跳正常时静默绿色，异常时才展开提示）。
   - 居中大开关：一键连接 / 断开，显示连接持续时长。
   - 路由模式切换：**智能分流**（默认，按 `route.conf` 仅接管私网子网） / **全局模式**（`0.0.0.0/0`）。
   - 实时摘要卡：在线设备数（如 `3/12 在线`）、实时上下行速率（`KB/s` / `MB/s`）与累计流量。
2. **设备（Peers）**
   - **同网设备列表**：直接从 native `gnb` 运行态读取所有 Peer，展示节点 ID / 名称、虚拟 IP（点击一键复制）、在线状态、`Direct`（直连）/`Relay`（中转）徽章、延迟（ms）与累计收发流量。
   - **配置同步**：顶部提供「同步最新配置」与「切换云端设备」操作；后台收到 `bundle_changed` 推送后显示非打断式更新提示条，由用户决定何时重连生效。
3. **设置**
   - 账号与网络区管理（登录、切换网关、退出登录、配对码重新认领）。
   - **分应用代理**（Sprint 2）：带 App 图标与搜索的勾选器，支持白名单 / 黑名单（复用 `GnbConfigParser` 已实现的 `allowed_apps / disallowed_apps`）。
   - **保活与权限引导**（Sprint 2）：电池优化白名单快捷入口（适配 HyperOS / MIUI 后台心跳保活）。
   - **专家模式（默认折叠）**：IPv6 路由开关、自定义 DNS、MTU、`std.log` 实时日志与诊断信息导出。

### 2.3 系统级体验
- **通知栏快捷开关（Quick Settings Tile）**：实现 `MyNetTileService`，下拉状态栏一键开关 MyNet 并展示当前连接态与虚 IP。
- **Wi-Fi ↔ 5G 切网自愈**：监听底层物理网络切换（过滤 `TRANSPORT_VPN`），检测到物理网络变更且稳定 1.5s 后自动重建 GNB UDP socket / 隧道，避免切网后隧道假死。
- **常驻通知操作**：通知栏展示连接模式与虚 IP，支持直接点击「断开」。

## 3. 工程质量与发布门禁

| 检查项 | 要求与实现方式 |
| :--- | :--- |
| **Android 15/16 16 KB 对齐** | `libgnb.so` 开启 NDK 27 `-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON` + `common-page-size=16384`；`libmynet_agent.so` 传入 `-extldflags "-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384"`；`Makefile` 集成 `verify-16k`（`llvm-readelf` + `zipalign -c -P 16 4`）自动门禁。 |
| **安全边界隔离** | `AdbControlReceiver` 仅声明于 `src/debug/AndroidManifest.xml`，Release 构建彻底剥离。 |
| **Edge-to-Edge 安全区** | 隐藏重叠原生 ActionBar，统一使用 `WindowInsetsCompat.Type.systemBars()` 适配状态栏与底部手势条。 |
| **包体与签名** | Release 开启 R8 混淆与 ABI 分包（`arm64-v8a` 单包约 13 MB）+ Keystore 签名。 |
| **仓库卫生** | `.gitignore` 排除 `*.so`、`*.apk`、`dist/`、`build/`、`.cxx/`，源码在 `.20` 与本地仓库保持同步。 |

## 4. 迭代排期

- **Sprint 1（核心体验闭环）**
  - `AdbControlReceiver` 迁至 `src/debug/AndroidManifest.xml`；`Makefile` 落地 `verify-16k` 门禁。
  - `GnbVpnService` 实现 Wi-Fi ↔ 5G 物理切网防抖自愈重建 + 通知栏断开操作。
  - 新增 `MyNetTileService` 下拉通知栏快捷开关磁贴。
  - `gnb_android_jni.c` + `GnbNative.kt` 导出真实同网 Peers（虚 IP、在线态、Direct/Relay、延迟、流量）。
  - `MainActivity.kt` 升级为正式产品 UI：去调试文案、Onboarding 首次引导、实时速率、Peers 列表卡片（点击复制 IP）、专家模式折叠。
- **Sprint 2（完整交互）**
  - 内置相机扫码 + 分应用代理选择器 UI + 通用网关租户选择引导 + 电池优化保活引导 + 诊断包导出。
- **Sprint 3（发布工程化）**
  - Release 签名配置、ABI 拆分瘦身、对接 `mynet_release` 发布流水线，打 `v0.1.0-beta` Tag。
