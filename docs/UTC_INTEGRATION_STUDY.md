# Android UTC 终端接入评估

统一基线已落地，配套 mynet_gnb 提交为 `2e9c4eb`。Android 原生驱动位于 `mynet/platform/android/`，UTC 和 Proxy 分别位于 `mynet/utc/`、`mynet/proxy/`。ARM64 调试构建和 16 KB 对齐已通过。真机回归与嵌入进度见 [P4 和 P5](ANDROID_P4_P5.md)。下文保留迁移前的源码差异与行号。

## 迁移前的调研范围

静态快照为 mynet_android f20cfb1、mynet_gnb 03fe6fc、mynet_agent cd32221、mynet_utc 028b3f8。以下行号相对各仓根目录。未执行 NDK 构建或设备验证。

## 基线选择

建议以固定提交的 mynet_gnb 为唯一核心源码，在该仓实现 Android 平台分支。Android 仓继续维护 Kotlin、JNI、TUN 驱动与构建入口。CMake 显式传入源码根并校验版本。验证期间保留旧源码用于构建对照，禁止运行时在 UTC 初始化失败后切回旧驱动。确认跨仓构建可复现后再移除副本。

按 src 下同路径 .c/.h 逐字节比较，83 个相同、35 个不同、Android 独有 0 个、GNB 独有 9 个。Android 的 gnb_android/app/src/main/cpp/CMakeLists.txt 中以 GNB_ROOT 引用的 65 个 C 文件含 libs，44 个相同、21 个不同，全部在 GNB 存在。两个口径有重叠。新增文件为 gnb_route_frame.h 及 gnb_utc、gnb_utc_service、gnb_utc_hub、gnb_utc_hub_exec 四组 C 和头文件。按 mynet_gnb/Makefile.inc:63–66 补四个编译单元，所有使用核心结构的 JNI 与驱动一起重编。

### 21 个编译单元的合并清单

文件名省略 gnb_ 前缀和 .c 后缀。

| 范围 | 文件 | 合并要求 |
|---|---|---|
| 生命周期 | core、worker、primary_worker、pf_worker | 保留 Android 的驱动选择、可唤醒等待、eventfd、join、释放顺序，同时接入 UTC attach、poll、detach |
| 节点与发现 | node、node_worker、detect_worker、index_worker、index_service_worker、secure_index_worker、secure_index_service_worker | 逐个合并 Android 停止检查及唤醒逻辑，保留 GNB 对受管节点的发现和发送限制 |
| 数据路径 | pf、packet_filter/gnb_pf_route、unified_forwarding、proxy | 采用 GNB 的受管判定和帧处理。Android 无直连 PONG 时的 relay 行为仅在原生策略允许时保留 |
| 参数和基础设施 | argv、conf_file、address、udp、mmap、ring_buffer_fixed | 逐项核对 JNI 参数、地址族、映射释放和队列容量。头文件与实现成对迁移，避免带回旧实现 |

优先验证 primary_worker。Android third_party/opengnb/src/gnb_primary_worker.c:798,997,1027–1030 使用 poll、eventfd 和 join，GNB src/gnb_primary_worker.c:766 在 select 前推进 UTC。合并后在 Android poll 循环同一线程推进策略，空闲超时和持续流量两种情况下都要测试。JNI 停止顺序见 gnb_android/app/src/main/cpp/gnb_android_jni.c:358–378。不能在工作线程退出前释放 UTC 表。

## 终端接入方式

首选在现有 :vpn 进程用 JNI 调用独立 libutcd.so。保留 GNB 与 utcd 既有本地回环端点和文件协议，首轮只验证 utc-v2 A-D 单对端。GNB 管 TUN，utcd 管终端会话，Go 管配置协调。避免复制桌面进程启动器 mynet_agent/mynet/utc/endpoint/runtime.go:49。若原生故障隔离成为硬需求，再评估独立 Android Service 进程及跨进程 socket 保护。

1. 从 mynet_utc/apps/utcd/main.c:1508–1624 抽取阻塞 run 和可并发调用的 request_stop，由 JNI 管理线程及 join。CLI 保留参数解析、信号处理和退出码。首版单实例，配置变化走完整停止再启动。
2. 将 stopping、runtime、RTT 表和版本号收进实例，见 main.c:34,251,599–603。当前退出写 runtime.quit，直接重复调用 main 无法保证重启。停止必须唤醒 poll 和条件变量、取消拨号、回收各线程和状态锁，完成后才允许下一次启动。禁止嵌入层改 JVM 进程信号处理。
3. 依 apps/Makefile.inc:67–70 核对完整依赖，包含 bootstrap、材料读取、TLS、AUTH、UTC_CLIENT 和核心库。src/transport/tls/channel.c:3–7 使用 OpenSSL。验证 ARM64 PIC、符号可见性、16 KB 页对齐和 APK 内依赖闭包。
4. 在外连 socket 创建后、connect 前调用 Android 保护回调，失败则关闭并报告。main.c:707,710,1053 是审计起点，还要覆盖依赖库的探测、材料、数据连接与重拨。区分本地回环监听、Unix 控制 socket 和外连。切网后重建外连。

## 冷启动和恢复

- 为每个节点固定应用私有配置与持久状态路径。GnbVpnService.kt:75–91 支持外部配置回退，受管路径须显式选择。GNB src/gnb_utc_service.c:439–449 对独立状态目录检查属主及权限，并隐含 REQUIRED。首次启用不能无条件传 --utc-state-dir。建议首版使用固定私有 GNB 配置目录并原位保存其状态，配置同步不得清空该目录。utcd 使用独立私有状态目录。
- 首次启动由 GNB 发布 NEVER_ENABLED 和 boot_id、PID，utcd 建立有效租约，Go 调用 mynet/utc/endpoint/lease_sync.go:618,757 的 BootstrapUTCConfIfMissing 和 ReconcileUTCConf，生成并更新 utc-v2。单写者显式传路径，核对 bridge 状态、导出端口、双 epoch、过期时间和应用结果。若首连前即要求强制受管，应先限制业务流量，不能把 NEVER_ENABLED 当作已授权。
- 历史受管实例启动前校验独立历史记录。配置丢失进入恢复流程，禁止重建第一代配置。src/gnb_utc.c:507–519 的 managed_required 是进程级标记，Android 同进程切换节点时有污染风险。将启动断言按实例绑定，并验证重启后同 PID 新 boot_id 的重新绑定。不能通过简单清空标记解除历史约束。
- Go 侧不能只用 PID 判活。嵌入式 utcd 停止后 :vpn 可能仍存活，需结合本次运行代次和 JNI 状态排除旧 bridge.status。复用 endpoint 包，单独适配 cmd/mynetd 中管理器与 Android 的跨进程通知。

## 验收顺序

1. 旧版与统一版对照，同一设备验证三种路由模式、IPv4/IPv6、代理热更新、无直连时中继、断开重连。检查内存、FD 和线程变化。
2. 单独验证 utcd 加载、错误配置返回、拨号中停止、同进程连续启停 100 次、状态锁重新获取。检查进程信号及线程没有残留。
3. 单对端验证实际双向业务流量和 UTC 数据计数。注入过期租约、旧状态文件、缺失配置、保护回调失败、进程被杀、切换账号及 Wi-Fi/蜂窝切换，确认无未授权原生回退。

以上为拟定验收条件。未验证前不承诺兼容性或性能。
