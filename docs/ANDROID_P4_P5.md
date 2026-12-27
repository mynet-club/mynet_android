# Android 解耦回归与 utcd 嵌入验证

> [移动端开发约束与 P5–P9 规划](../../mynet_ctl/docs/knowledge-base/spec/opengnb-extension-architecture.md)。平台独立、扩展独立、承载可替换。公共 UTC 范围仅限客户端，MyNet 受管策略继续生效。

## Android 10738 起的暂停语义

Android 明确暂停 UTC 后，下次连接使用普通组网。保留受管历史、配对、实例锁和持久状态。仅在 Agent 校验当前身份、节点目录、单对端配置、状态目录和显式暂停记录后，向 JNI 返回 2。GNB 在启动工作线程前停止本实例的 UTC 策略轮询，清理旧的运行状态快照。普通索引与安全索引仍按原名单选择，Probe 仍要求本地启用与网关授权。

重新启用时使用原受管启动流程。桥未就绪、租约失效、暂停记录损坏或配置缺失均不等于用户暂停。UTC 接管或阻断的对端不得安装 Probe 票据。下文各版本记录只描述当时行为。

## P4 真机对照

小米 25042PN24C，Android 17，ARM64。原版 1.7.31-ui.4，测试版 1.7.31-p4，Android ce28879，GNB 2e9c4eb。沿用同一应用数据，覆盖安装后校验原版 APK 的 SHA-256。记录只保留汇总，不保存节点身份和设备日志。

| 验证 | 结果 |
|---|---|
| 仅内网、智能分流、全局 | 两版分别连通同一组网 IPv4 对端，域名可解析，断开后无活动 VPN |
| 智能分流连续启停 | 测试版 30/30，同 PID，180 次 UDP protect 成功。每轮启用智能 DNS 和代理，断开后 TUN、VPN 和虚拟 DNS 均清理，系统解析 30/30 |
| 服务日志启动 / 停止 | 测试版中位 226 / 169 ms，P95 275 / 311 ms，最大 278 / 499 ms。原版两轮启动 278、280 ms，停止 149、130 ms，样本不足以比较性能 |
| 连接后首次域名探测 | 在 TUN 出现约 650 ms 后发起。首轮序列 26/30，第 27–30 轮失败，单独复测这四轮 4/4，原版四个域名 4/4。仅验证得到解析结果，可能命中缓存 |
| 对端发现与双向通信 | 两版均有刚连接时对端未就绪。测试版一次约 10 秒窗口内未通，另一次从 TUN 出现到首次探测成功约 21.7 秒，随后双向各 5/5。服务启动耗时不含对端发现 |
| 资源快照 | 30 轮前后线程 48 → 57，Native Heap PSS 18408 → 27240 KiB，总 PSS 128309 → 136540 KiB。无法据此排除长期增长 |

失败复查时到主解析器 ICMP RTT 为 1267–1454 ms，超过 agent_bridge/smart_dns.go 原有单上游 1000 ms 截止时间。随后延迟回落，同一隧道内三个域名均恢复。ICMP 不能证明 DNS 包的时延或丢失，弱网问题待复现。

两版智能分流下 TUN 仅有 IPv6 链路本地地址，没有组网 IPv6 路由。尚未验证开启 IPv6、强制中继、代理热更新、长期 FD 趋势或跨网络切换。P4 结论限于上述实测路径。

## P5 本地嵌入

在 Linux 编译机的隔离目录，按工作区规则同步本地 Android、Agent、GNB 和 UTC 源码。沿用 Android 的 sync_gnb.sh 和固定 GNB 提交。本次验证使用 mynet_utc c7551ce。UTC 需要 Makefile、Makefile.guard、apps、include、src、libs/ed25519 和 scripts/dev/build-android-utcd.sh。编译机需能取得 SHA-256 固定的 OpenSSL 3.5.10 源码，或预置该归档至 mynet_utc/obj/android。

```sh
cd mynet_utc
sh scripts/dev/build-android-utcd.sh
cd ../mynet_android
MYNET_GNB_ROOT="$PWD/.gnb-source" MYNET_UTC_ROOT="$(cd ../mynet_utc && pwd)" make build
make verify-16k APK_TO_CHECK=gnb_android/app/build/outputs/apk/debug/app-debug.apk
```

不传 MYNET_UTC_ROOT 时普通 APK 不含 libutcd.so。启用后由 JNI 在 GNB 创建后、worker 启动前检查已受管状态，并从当前私有节点配置目录下的 utc/utcd.conf 启动。外部配置目录、未受管、无效配置和本地初始化错误均阻断启动。每个 IPv4/IPv6 socket 创建时调用 VpnService.protect，拒绝则关闭。停止时先停 GNB，再等待 utcd 线程退出，最后释放平台回调。状态轮询发现 utcd 已退出时停止该隧道。

本地初始化成功只表示线程和 TLS 上下文已准备好。尚未接入 Android Agent 的首次受管引导、租约同步和运行代次校验，不能以此判断 UTC 已经传输数据。这里采用节点私有目录，后续 Agent 必须显式传入同一路径，不能复用跨节点状态。

## P5 验证范围

- ARM64 API 26 编译并检查 APK。开启时 libgnb.so 依赖 libutcd.so，后者仅导出 mn_utcd_start、mn_utcd_running 和 mn_utcd_stop，所有 LOAD 段对齐 0x4000。关闭后重新构建，普通 APK 只含 libgnb.so 和 libmynet_agent.so。
- 小米真机覆盖安装 1.7.31-p5 后，未受管启动两次均返回 -6，同 PID，未残留 TUN 或 VPN。随后恢复 1.7.31-ui.4 并再次校验 SHA-256。
- Linux 运行 make test-utcd-embedded。真机另用 NDK 构建的 tests/test_utcd_device.c 加载从 P5 APK 提取的 libutcd.so。各 100 轮，覆盖无效 TLS 身份、重复启动、拒绝保护、重复停止及状态锁再次获取。前后线程数、FD 数及 SIGINT、SIGTERM、SIGPIPE 处理函数相同。真机原生用例在 adb shell 独立进程执行，未经过 VpnService 或真实 Edge，测试后清理临时目录。
- UTC 的 make guard、配置测试、RTT 和 START 顺序测试通过。尚未验证真实租约下的数据面、实际拨号中断和 Android 网络切换。

真机原生用例的编译命令在 mynet_utc 下执行，沿用上述脚本的 NDK 和 OpenSSL。

```sh
ssl=obj/android/openssl-3.5.10
"$NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang" \
  -Iinclude -I"$ssl/include" tests/test_utcd_device.c -Llib/android -lutcd \
  "$ssl/libcrypto.a" -ldl -Wl,-z,max-page-size=16384 -o lib/android/device-test
```

在设备上创建独占的 0700 临时目录，将 device-test 和 APK 中的 libutcd.so 放入其中。在该目录执行 `LD_LIBRARY_PATH="$PWD" timeout 95 ./device-test "$PWD"`。无论成功或失败，结束后均删除本次创建的临时目录。

## P5.2–5.5 嵌入式租约协调与验证

本节取代上文 P5 第一阶段的“全部未受管启动拒绝”限制。Android f5d6dc8、Agent 7aae0de、GNB 6a3b24d（功能 f9511bc）、UTC c7551ce。长期架构约束见知识库 8c23899。仅验证一对一 utc-v2 A-D，未做公开插件或替代承载。

### 接入与启动契约

- 产品宿主读取当前在线节点的私有 conf/online/<node>/utc/utcd.conf。Agent 校验在线模式、租户、节点目录、开关、单个回环出口。为满足 Linux sockaddr_un 的 108 字节限制，配置里的 state_dir 必须使用 endpoint.EmbeddedStateDir(dir, tenant)，即 MYNET_HOME/u/ 加 SHA256(tenant + NUL + 节点绝对目录) 前 10 字节的小写十六进制。此前开发草稿的 utc/state 不再是备用路径。不得自动迁移其他身份的材料。运行文件在 files/run/nodes/ 下按配置目录区分，UI 状态仍在 files/run。GNB 的 utc.conf、utc.managed、状态副本及运行身份仍在节点目录。Agent 使用目录外的既有 MarkUTCManaged 历史记录。
- VpnService 持有 TUN 与 protect 回调，JNI 拥有核心和嵌入式 utcd。创建核心后先核对历史，缺失历史恢复材料时拒绝。无受管历史且无配置的普通节点不启动 utcd。关闭特性的构建不含 libutcd.so，仍检查历史。Android 未传桌面 --utc-managed 参数，释放时 restarting=0，不写进程级热重启断言。
- 首次 NEVER_ENABLED 只提供 boot_id、PID 和本地身份。PrepareEmbedded 获取独占锁并退役旧 bridge.status。utcd 校验材料、获取租约并建立认证桥。Agent 读取已安装的双向租约，核对对端、代次、有效期与桥状态，先记受管历史，再 bootstrap 和 reconcile。双 epoch 沿用 endpoint 的新行初值及现有行字段，由 GNB 校验持久水位。历史重启依赖本次 utc.identity 重绑，缺失配置不重建第一代。
- 启动阶段由 JNI 在 worker 启动前轮询，等待上限 30 秒（不含原生初始化及 join）。等待时释放全局锁，停止请求推进取消代次。只有同代 APPLIED、目标 policy、POLICY_LOADED、出口及 manifest 匹配才启动 worker。运行后 GNB primary 负责加载，宿主沿用前台 2 秒、后台 10 秒状态任务调用 Tick。续租确认等待超过 5 秒在下一次 Tick 检出。GNB 独立执行有效期检查。桥失效、身份变化或承载退出触发停机，严格协调不写 DIRECT。先停核心，再 join utcd，最后释放协调锁与宿主资源。
- 平台驱动未新增业务依赖。Agent 负责产品策略，GNB 负责执行受管映射，utcd 提供具体承载。通用扩展独立发行和其他 Transport 尚未验证。

### 分层证据与缺口

- 本机 make guard（UTC 无变更），GNB make -C tests check，Agent endpoint、driver UTC/Embedded、Bridge 测试通过，含 Go race 检查。覆盖旧桥、重复 writer、旧 boot、过期、错误端口、续租确认超时、停止后写入、目录重建和跨节点历史。Mac 不支持 Linux iphdr，Smart DNS 宿主测试改在 Linux 通过。
- 隔离联测用真实 GNB service 与 Go endpoint 同进程运行，测试夹具提供租约和桥状态。首次 NEVER_ENABLED → APPLIED，同 PID 重启 IDENTITY_MISMATCH → APPLIED。没有真实签发或业务载荷。
- Linux 隔离构建目录 p52.RoFpkwJd，NDK 27.2.12479018、API 26、固定 OpenSSL 3.5.10。UTC 配置、RTT、START 顺序、嵌入式 100 轮通过。两种 APK 通过 16KB 对齐检查。使用非调试 regression 测试变体，签名证书与原版一致。小米 25042PN24C Android 17 ARM64 原生独立测试中途 USB 断开，重跑 100 轮通过，拒绝 protect、重复启动和停止、线程/FD/信号稳定，清理测试目录。
- 手机 10.182.236.187、Mac 10.182.236.181。测试日志明确为 UTC startup=ordinary。启用构建最终双向 ICMP 各 2/2。开发过程中三种模式建立及释放 tun0，智能分流出现 198.18.0.53，域名探测通过，Proxy 启用，TCP 和 UDP 各 8 字节请求、8 字节回包均匹配。一次智能分流前/中/后线程 49/59/54，PSS 121764/134698/120772 KiB，FDSize 均 256（容量，非打开数）。未证明长期无泄漏或代理热更新。
- 关闭构建初测手机 0/1，重连等待 6 秒后双向各 3/3，加入历史检查后手机 0/2、Mac 1/2。未定位丢包原因。
- 关闭构建追加同一隧道两轮并发 ICMP，首轮两个方向各 5/8，第二轮各 8/8。随后覆盖恢复 1.7.31-ui.4 (10731)，SHA256 be7c6a46f0247a245d44708171d86a2584460b11ee5a124c0bb4f21bb635d19a。UI 智能分流、未连接，未见 tun 或虚拟 DNS 残留。
- P5.5 开始前尚未验收。当时手机节点未启用 UTC，没有可确认的已授权 Android–Mac 配对和对应私有配置。需经现有合法交付渠道为双方提供匹配材料和可用 Edge。Android 本次接入从已配置节点开始，未移植桌面注册及材料交付入口。未获得真实 UTC 会话、两端 export 字节增量或排除原生路径的证据。受管等待中取消、异常退出、切网、换账号和换节点仍需真机验证。

### P5.5 接入与真机记录（2026-12-24）

- 依赖 Android c896963、Agent daa2c8c、GNB 6a3b24d、UTC c7551ce、API b5d8342（仅本地）。界面位于网络策略的「UTC 加速」，断开时勾选并选同租户已启用的一个对端。复用桌面 CSR、注册响应安装、引用文件、V3 渲染与原子写入。只更改当前节点开关。暂停保留受管历史，不能恢复为普通连接。
- 实际入口依次为 acceleration、client-enroll、开启 acceleration、pair-requests、client-config。节点默认启用不能替代注册、双方批准、Core 同步和配对额度。手机首次注册后遇到 503，仅处理该节点待投递的启用事件后界面重试成功。Mac 通过既有同步接口保留旧对端并增加手机。双端有效但缺策略时 Core 返回 DENIED。获授权后用 PairPolicyService 新建本配对 revision 1，10 Mbps、100000000 字节，保留。
- 匹配 START 后内层 mTLS 失败，手机 verify=19。生产注册接口仅返回服务 CA，缺少签发对端证书的节点 CA。本地 API 改为按顺序仅导出并去重公共证书，SQLite 注册测试 56 个断言通过，跳过 1 项。未部署。回归用临时构建核对原根后补齐与 Mac 相同的双 CA 公共证书，未复制节点身份，未关闭 TLS 校验。Mac 随即显示手机 tcp、bridge_up、lease_valid，尚不能单凭这些判定业务成功。
- 首次历史标记写入后，向上 fsync 越过应用沙箱，被 Android 拒绝。再次启动 history=1、rc=13，未回退。修复后 Android 持久化到应用 home 为止。Agent、Bridge、端点测试通过，包含路径隔离、暂停、帐号变更与配对失败脱敏。Linux 签名回归包 10731 通过 zipalign -P 16，libutcd.so 的 LOAD 均为 0x4000。
- 正常构建重试确认 history=1、rc=13，无 TUN。不能以外部标记存在而 GNB 从未发布为由自动重建。一次性恢复尚待授权。未取得同代 APPLIED、POLICY_LOADED 和双端业务计数增量，本轮不计为 UTC 双向通过。
- 已恢复原 APK，SHA256 与上文原版一致，智能分流、未连接，无 TUN 或虚拟 DNS 残留。手机保留配对、信任包和受管历史。Mac 已恢复独立 P10，持有单实例锁，原 UDP 19103、两条 ESTABLISHED，原对端重新 START。托管配置保留新增配对。未推送或发布。

### P5.5 四层接口评审（后续迁移建议，未冻结 ABI）

目标是底层实现兼容升级时，上层调用代码和业务判断保持不变。四层是职责划分，产品组装层负责注入能力，不要求平台驱动依赖扩展或产品。遵循知识库 spec/opengnb-extension-architecture.md。

| 层 | 建议稳定的边界 | 兼容性验证 |
|---|---|---|
| OpenGNB 基线 | 经适配器提供实例生命周期、包收发和状态快照，隐藏内部结构布局 | 替换上游版本，仅调整适配器，原宿主测试保持通过 |
| 平台适配 | 注入 TUN、socket 保护、取消和释放能力，约定线程与 FD 所有权 | 不链接 Agent 或 UTC 仍能运行普通组网 |
| 公共扩展 | 声明可选能力、就绪事件、收发统计和失效通知，隔离具体承载 | 同一宿主分别运行关闭扩展、启用扩展、替代承载用例 |
| MyNet 产品 | Agent 提供配置操作和与当前节点及运行代次绑定的受管状态，产品适配器执行授权与防回退 | 改动落盘格式或租约来源时，界面和公共扩展无需修改 |

本轮遗留的具体依赖包括 MainActivity 读取 utc/paused 和 utc/utcd.conf、匹配 rc=-6，以及 JNI 直接读取 GNB 服务字段。优先在 P6 将配置状态和错误原因收口到 Agent 查询接口，P8 再让宿主消费版本化快照。区分用户意愿、配置就绪、承载连通、当前策略确认及实际流量。仅当前实例、对端、策略和有效租约全部匹配才允许受管业务。可选字段允许缺省，缺少必需能力、代次不符或未知安全状态一律拒绝受管启动。以旧调用方对接新实现的契约测试验收，另行验证二进制兼容性。

### P5.5 续测结果（取代上文等待恢复的结论）

2026-12-24，Android 2445009、GNB 80c00fa、Agent daa2c8c、UTC c7551ce。API b5d8342 仍仅本地，本次使用已补齐双公共 CA 的同一台手机，未验证生产接口从零开通。

1. 用户授权仅恢复本次首次引导中断。临时回归构建核对外部历史、本机和对端、指定配对、配置代次为零、无 utc.conf、utc.managed 和三份状态副本。Core 匹配代次由 1 更新到 2、3，前两次旧代次预检未通过。最终限定不低于已观察的第 3 代，仍要求当前有效租约与本次活动桥代次完全相同。以排他创建记录限制一次，沿用原 Agent 写入和 GNB 验证流程。没有删除历史或伪造租约、桥、状态。history=1，NEVER_ENABLED → APPLIED，2644 ms 启动。两端 ICMP 各 12/12，TCP 和 UDP 各 8 字节请求与回包匹配。恢复代码未进仓库。
2. 正常签名构建不含一次性恢复逻辑。history=1，IDENTITY_MISMATCH → APPLIED，1858 ms 启动。Agent 比对本次 boot、进程、对端、租约、出口和 POLICY_LOADED 后返回 1，GNB worker 才启动。Mac 对应节点处于 tcp，桥和租约均有效。Android 10.182.236.187 与 Mac 10.182.236.181 均主动发起 ICMP，各 12/12。启动中点击取消，rc=125，未启动 worker，TUN 回收。同 PID 6908 再连，2266 ms 进入 APPLIED。
3. 下表为正常构建两次会话分别采样的 UTC 导出字节。每组由指定隧道地址发起 TCP 8192 字节、UDP 1024 字节随机数据，检查完整回包。手机发起时 Mac 回独立随机数据，Mac 发起时手机仅在隧道地址临时监听并回显。两方向计数精确交叉匹配，计数含协议开销。首次正常构建停止耗时 173 ms，重连后停止 208 ms。

| 发起端 | Android TX | Android RX | Mac 对该节点 TX | Mac 对该节点 RX |
|---|---:|---:|---:|---:|
| Android | 1228→11948 | 1228→12032 | 15023→25827 | 10701→21421 |
| Mac | 816→11456 | 412→10976 | 34733→45297 | 30403→41043 |

两处具体依赖已收口。MainActivity 通过 Agent 本地状态查询和服务提供的节点失败状态展示，不再解析 UTC 配置文件或错误字符串。JNI 通过 GNB 产品集成接口查询启动信息、要求本地出口、轮询和读取同步计数，不直接读写 UTC 服务及策略表字段。平台驱动无新增产品依赖。未冻结公共 ABI。GNB 测试、Bridge race 通过，开关两种签名包 16 KB 对齐，关闭包不含 libutcd.so。真机长周期续租、主动吊销、切网及跨帐号切换仍未验收。

最终 2445009 清洁构建复测（前表采样于取消提示修正前）。取消后 UI 为等待连接，重连 2447 ms 生效，双向 ICMP 各 12/12，双方分别发起 8192 字节 TCP 和 1024 字节 UDP 均匹配。Mac 发起阶段 Android TX/RX 为 11948/11952 → 22588/22516，Mac 对端 TX/RX 为 59537/52175 → 70101/62815。停止 172 ms，三库 LOAD 对齐均为 0x4000。已移除临时恢复包及本地覆盖源码，原包 1.7.31-ui.4 哈希再次一致，智能分流、未连接，未见 TUN 或虚拟 DNS。保留受管历史和已授权策略，原包未测试受管重连。P10 恢复并独占锁，19103、两条 ESTABLISHED 和原对端 START 已复核。

### P5.5 新节点开通与公共 Agent（2026-12-24）

依赖 Agent 8a9e739，Android 1dabadb，API b5d8342、52a3ff3，沿用 GNB 80c00fa、UTC c7551ce。详见 API 的 app/Modules/Utc/PROVISIONING.md。

**开通和承载的分界**

- 宿主提交启用意愿和目标对端。Agent 通过既有网关和登录会话调用 API。新节点本地生成 CSR，API 签发节点证书并返回公共 CA 链。Agent 安装本机身份，申请启用和配对，读取已批准的对端及 Ctrl 候选地址和 pin。已有身份不重复注册。公共入口为 mynet/utc/provision.Client.Open，存储由 Identity 适配，嵌入宿主保留单对端约束。
- API 复用能力继承、启用事件队列、Core 生成的配对 ID 和 PairPolicyService。授权及数值仅由服务端决定。Core 同步策略、选择承载并签发。utcd 连接 Ctrl 取得签名材料，连接 Relay 承载数据。Agent 观察本机桥接与租约，协调 GNB 出口并等待当前实例确认。Agent 不代发租约，不计算额度。
- 桌面 Agent 在配置变更通知和重连时通过同一 Client 查询授权拓扑，仅补充当前已启用且未明确拒绝的新对端，保留已有绑定。显式端口先保留，新端口从可用位置分配。后台读取不会注册身份或修改开关。

**真机与隔离验证**

- 新节点尾号 01986（10.182.236.192），Mac 尾号 50630（10.182.236.181）。创建后确认无 UTC 注册。小米登录态经测试网关、USB 和 SSH 隧道进入隔离 API，仅将新节点注册及指定配对请求指向该 API。生产服务未部署、未改配置。一次勾选、选择 Mac、保存，真实注册、双 CA、启用事件、配对、默认策略自动完成。未手工补发材料或直接写策略。新旧测试配对均为 revision 1、10 Mbps、100000000 字节。历史节点身份未覆盖。
- 首次 history=0，NEVER_ENABLED → APPLIED，1895 ms。旧版 Mac 同步曾因 19104 冲突而失败，测试通过本地 sync 接口保留已有端口并按空闲顺序分配，再用 config pull --force 获取新节点路由。此前手机 ICMP 0/2。新版端口分配、通知和对端自动刷新经本地测试，尚未在新版 Mac 联合验证全自动流程。
- 初次 Android 随机 UDP 探针使用管道，收到 671 字节，不能确认单报文完整性。改用完整文件作为单次输入后通过。普通包重连 2460 ms，公共模块重构后重新构建的无测试覆盖包重连 2525 ms，两轮双方主动发起 ICMP 各 12/12、TCP 8192 字节和 UDP 1024 字节逐字节匹配。末轮 Mac 发起阶段，Android TX/RX 11948/11712 → 22588/22596，Mac 对端 TX/RX 90723/85167 → 101607/95807，两个方向分别增加 10640 和 10884 字节。手机 313 ms 停止。
- 真实首次开通在抽取公共包之前完成。公共包另用隔离测试证书验证缺节点 CA 拒绝、双 CA 首次注册、重复开启不重新注册，以及旧代次与策略失败。API 测试 134 项，1339 个断言，跳过 1 项。Agent 定向 race 和 Bridge 测试通过。Linux 编译机对 provision 与 localapi 执行 Go 包编译，覆盖 android/arm64、ios/arm64、darwin/arm64、windows/amd64、linux/amd64、linux/arm64、linux/mipsle。只说明公共包可编译，未验证所有客户端或 OpenWrt 固件。Android 签名及 16 KB 对齐通过。
- 已还原原节点 70581 和 APK 1.7.31-ui.4，SHA256 同前。智能分流、未连接，TUN 和虚拟 DNS 残留为 0。Mac P10 已恢复锁、19103、原对端 START 和两条 ESTABLISHED。关闭测试 API、网关及 USB 转发，保留新增测试节点和配对。隔离 API 的租户默认值未写入生产环境。

### P5.5 生产 API 与公共 Agent 首次联测（2026-12-24）

- API 0.1.0-rc.9，0f5668a，部署记录 20261224_091453，制品 SHA256 716fbfb57257e3d1e81e2e8acacf07b66f3a34f8c17a3d600bbf22b1b5b8eafc。make check 共 801 项，7643 断言，跳过 3。生产 /up 200，仅本测试租户新增配对默认 10 Mbps、100000000 字节。未改 Core、Ctrl、Relay。
- Mac 50630 临时运行 mynet_agent 8a9e739 的 mynetd，沿用已安装 GNB、utcd。小米用临时切换工具经正常 claim 绑定新节点 87276（10.182.236.195），换回没有测试入口的本次构建再验收。开通前无 UTC 注册。手机公共 provision.Client.Open，Mac 既有节点经通知使用公共 Config/Acceleration。选 Mac 并启用一次，自动注册、双 CA、配对、策略 revision 1、同步和启动。没有手补材料、强拉配置、人工重载或再次点击连接。
- history=0，NEVER_ENABLED → APPLIED，OpenGNB 启动 4272 ms。Mac 新对端 tcp、bridge_up 和 lease_valid 为真。双方分别发起 TCP 8192 和 UDP 1024 字节随机数据校验成功，ICMP 各 12/12。流量探测期间 Android TX/RX 从 816/412 到 31572/31584，Mac 对端两列从 0/412 到 31172/31572，采样时间不同，未做逐字节计费对账。
- 收尾期间手机记录停止 327 ms，随后 history=1、tick=-14、IDENTITY_MISMATCH，未观察到该次重连完成。Mac 同期切回 P10，尚未定位原因。强停测试应用后切回 70581，恢复 1.7.31-ui.4，SHA256 同前，智能分流未连接，TUN 和虚拟 DNS 残留 0。原 Mac Agent 和独立 P10 已恢复，锁、19103、START、两条 ESTABLISHED 已核验。保留业务记录。下轮保持新版 Mac 在线，独立复测停止及已有历史重连，禁止清历史、手补材料或绕过身份检查。

### P5.5 已有受管节点、切网与冷启动（2026-12-24）

手机 87276，Mac 50630，Agent 8a9e739 全程在线，沿用生产 API rc.9 和原配对。测试切换工具最初仍在 70581，误连一次后正常断开。经设备列表对本机已有 87276 执行普通 claim，换回普通回归包并核对 ID。未清历史、补材料或修改授权。

- 上轮 PID 19529 在 09:16:41.841 正常完成停止（327 ms），无 queued stop，停止线程与状态轮询一致。09:16:43.483 adbd 记录 input tap 510 1430，随后触摸事件、43.671 queued start。该次是测试点击重新启动。原日志没记录运行中失败阶段，无法唯一确定首次停机原因或断言由 Mac 恢复 P10 引起。
- history=1 表明必须执行受管检查。GNB gnb_utc_service.c:285 对旧投影 boot 或 PID 不匹配给出 IDENTITY_MISMATCH。Bridge utc.go:62 返回 -10-Stage，endpoint/embedded.go:141 的 -14 覆盖桥读取、新鲜度、进程存活、配对代次、租约有效期、清单摘要格式和端点匹配。两个信号独立。启动时最多等 30 秒，-14 → 0 → 1 且 APPLIED 才启动 worker。持续失败必须拒绝。PID 25892 首连 2673 ms，手停 173 ms，桥降为 0，未自行重启，同 PID 点击后 2452 ms。
- 原版 09:23:43.161 切网排队，44.224 健康检查先执行 stopGnb，取消 1500 ms 定时任务。改为 VPN 串行队列复核隧道和停止意图，有待执行的物理网络切换时立即消费该任务，释放旧隧道并走完整启动校验。无切换仍停机。JNI 只记录运行状态与 tick。中间包一次蜂窝 APPLIED 后约 6 秒健康失败，ICMP 0/3，尚无当次 tick，不能判为蜂窝长期稳定。
- 最终签名 regression 包 PID 29618，Wi-Fi 226 → 蜂窝 126，09:26:13.341 running=1 tick=-14，pending handover=true，旧隧道停止 1023 ms，桥 1→0→1，18.322 APPLIED，手机 ICMP 4/4。回 Wi-Fi 229 由定时任务触发，2266 ms 启动。手停 258 ms，强停应用后重开，PID 31234 手动连接 1682 ms。各轮保留 pair_gen=1、expires_at=1798161333，证明有效租约恢复，未跨到期续租或测试吊销。
- 最终包 SHA256 8c470bdbcec400415b8257b0062b02b0793b04400cb94c48a22d3baf43cb02f6。签名、APK zipalign 通过。verify-16k 误查 debug 路径，另用 llvm-readelf 检查 regression 三库 LOAD 全部 0x4000。公共 endpoint Embedded 用例与 provision 全包 race 通过。
- 回 Wi-Fi 后和冷启动后双向主动 ICMP 各 4/4、TCP 8192、UDP 单报文 1024 字节随机回显逐字节通过。冷启动首轮 Mac 计数采样包含之前的流量，稳定后同场复测。09:27:36–54 Android UTC TX/RX 23072/22676 → 45740/45916，Mac 对端 112152/102068 → 135392/124736，交叉增量 22668 和 23240。Mac tcp、bridge_up、lease_valid，POLICY_LOADED，策略端口 19106 对应 utcd 监听。末次手停 239 ms。
- 经设备列表切回 70581，原 APK 1.7.31-ui.4 哈希一致，智能分流未连接，Wi-Fi 恢复，TUN 和虚拟 DNS 残留 0。原 Mac Agent 和独立 P10 已恢复，锁、19103、原桥、START 和两条 ESTABLISHED 通过。未发布。

#### 四层复核和 P6 顺序

1. API 的 PairProvisioning::prepare/defaults 负责账号资格、额度和配对默认值。公共 Agent 的 utc_embedded.go Configure 调 provision.Client.Open，桌面 localapi/utc_topology.go 接同一客户端。配置同步与当前身份检查留在 Agent。Core/Ctrl/utcd 管策略、租约和承载，GNB 校验投影并执行出口。Android 本次仅改 VPN 生命周期与诊断。
2. P6 先将 agent_bridge/utc.go 的会话、当前账号节点与目录检查、阶段结果封成公共运行时，向宿主返回可区分的等待、就绪和拒绝原因。GnbVpnService 仍定位 utc/utcd.conf，下一步改由 Agent 返回校验后的启动参数。异步回调绑定会话代次，停止后禁止旧写入。切账号、切节点、延迟回调、无切网健康失败、过期与吊销均做反例。
3. Android VpnService 和 iOS Network Extension 适配 TUN、网络回调和进程生命周期。macOS、Windows、Linux 复用 mynetd，OpenWrt 复用公共控制面并适配 procd、资源与裁剪。先做相同契约测试，再分别验真机、关特性和普通节点。此次只验证 Android 和 macOS。后续按[单包批量验收交接](LUNA_P55.md)执行。

### P6 公共运行时接入

详见 [公共 Agent 生命周期与六端边界](../../mynet_agent/docs/EMBEDDED_RUNTIME_P6.md)。Android 基线 22efdeb，GNB 80c00fa，UTC c7551ce。API、Core、Ctrl、Relay 和 GNB 源码不变。

- GnbVpnService 不再查找 utc/utcd.conf。JNI 从 GNB 读取目录、boot 和 managed，调用 Agent 决定普通、受管或拒绝。关闭 UTC 的构建也执行历史检查。受管启动先要求本机出口，再启动 utcd，30 秒内必须同时取得 Agent Ready 和 GNB APPLIED。停止、取消和启动失败按本次代次释放。
- 私有 C 接口 MynetUTCPrepareV2 返回 -1 拒绝、0 普通、1 受管。路径写入调用方缓冲区，容量包含结尾零，容量不足释放会话并拒绝。MynetUTCTickV2 返回 -1 拒绝、0 等待、1 就绪，另传 stage。旧日志 tick=-14 在启动等待桥时对应 tick=0 stage=4，运行中失桥对应 tick=-1 stage=4。MynetUTCStopV2 只接受匹配代次。JNI 与 Go 桥必须成套重建，缺符号拒绝，不承诺跨版本 ABI。
- 配置页面回送查询时的账号、租户和节点，旧页面不能直接提交到另一个账号。四层判断分开记录，启动状态、桥状态、策略确认和业务计数不可互相代替。后续真机回归复用 [批量验收提示词](LUNA_P55.md)，按本节更新日志断言。
- 本轮依赖 Agent 3225c3d。Luna 同批完成 Go race、公共包六目标编译、make agent-bridge 和 UTC 开关两种 assembleDebug。首次构建的 GNB 路径和默认 NDK 不匹配，隔离配置指定只读 GNB 依赖及 NDK 27.2.12479018 后通过。两包均导出三项 V2 符号，zipalign -P 16 通过，关闭包不含 libutcd.so。记录了 LOAD 段数，未逐段确认 p_align。本轮未安装到手机或重跑生产流量，P5.5 数据只作旧版基线。

### P6.2 节点控制面与异步任务

- Agent Bridge 移除自有 WS 监督循环、节点签名 HTTP、心跳、设备上报和 bundle 下载。由 [公共 Runtime](../../mynet_agent/docs/EMBEDDED_RUNTIME_P6.md) 负责。Android 提供设备名、android、tun0、投影执行入口及本地 API 装配。代理配置、VPN 生命周期和平台网络回调仍归宿主。
- 登录、登出、认领和网关更换进入同一个切换入口。认领后的同步绑定原代次，拉取失败报告错误，不再直接应用旧 bundle。不能将认领成功等同于配置已经可用。
- nativeGetState 返回 generation。VpnService 为本次隧道捕获匹配的控制面代次，定时任务、停止上报通过 MynetAgentUpdateVpnStatsV2 传回。旧代上报被忽略。切换身份后需由新隧道绑定新代。与 UTC PrepareV2 的代次不可混用。更新时须成套构建 Go 桥、JNI 和 Kotlin。
- 公共 DNS 基线与账号无关，单独使用 Agent 任务组。定时刷新可取消，手动刷新也纳入停止等待，重新启动后重新加载当前目录。DNS 规则和报文路径仍留给 P7。
- 真机回归需观察下载中切换、同节点重新认领、停止后重启、控制面与 VPN 状态分别变化，并重新核对 UTC 双向流量。不得拿编译通过代替以上验收。
- 2026-12-24，依赖 mynet_agent 98f79b3。Luna 批量验证通过。Bridge race 2 项，Agent 侧 race 43 项。移除迁移后未使用的导入，重新构建 make agent-bridge、UTC 开关两个 debug APK。两包均导出 MynetAgentUpdateVpnStatsV2，开启包含 libutcd.so，关闭不含。zipalign -P 16 及包内全部 arm64 SO 的各 LOAD 段 0x4000 对齐通过。未发布、未装机、未实测生产 WS。

#### 2026-12-24 P6.2 真机回归与 Android 路径修复

- mynet_agent 98f79b3，Android 5626463 基线。手机已有 70581、87276，辅助包只通过 config use 和 ChangeGeneration 选择已有本地节点，未走接管或重新认领。PID 8764 完成正向切换。原始回归包 4ed846d4… 在 87276 上 WS 已连、心跳正常，启动直接拒绝（launch=-1 history=1 rc=13），未进入 tick。
- 隔离诊断包将拒绝点细分，确认 ActiveEmbeddedUTC 成功，GNB realpath 返回 /data/data 下的目录，Agent 使用 /data/user/0，两者 os.SameFile 为真，路径串不等。Android Go 桥仅在应用根解析后、conf/online/节点后缀及规范路径完全匹配、目录身份一致时还原应用路径。其他输入原样交给公共 Agent 校验。保持历史检查、账号和节点检查、状态目录派生以及策略执行边界。诊断代码和切换入口不进入产品。
- 桥 go test -race -count=1 -v . 实际 PASS 3 项，含 TestAgentLaunchDir。签名回归包 1.7.31-p62fix，SHA256 b7761e8005254238e029d9622b984f3543bed70ee7002beee69c3732ee82e550。PID 13033 和强停重开后 14135 都从 history=1 经等待进入 stage=12 APPLIED（2239、2034 ms）。手停 224、289 ms。冷启动后停止 12 秒仍未连接，WS 已连、心跳正常，Mac 对端桥回落到 fallback，租约有效。
- 初次 UI 自动采集报 missing UI，独立探测完成，冷启动改用已核验的断开按钮截图匹配。两轮 87276 ↔ 50630 均双向主动 ICMP 各 4/4，TCP 8192 和 UDP 1024 字节随机回显一致。Mac 对端 tcp、bridge_up、lease_valid 均正常。冷启动 10:17:33、40 基线相同，10:18:09 手机 UTC TX/RX 1228/1228 → 24712/24960，Mac 171316/148564 → 198048/172048。手机发与 Mac 收同增 23484，Mac 发比手机收多 3000（首轮多 3600）。已确认 UTC 承载，反向计数差异待按对端和报文类型核对。
- 本轮手动同步抓到进行中提示，未取到成功版本。下载中切换、同节点重新认领、跨账号隔离、停止后旧任务落盘检查仍缺真机证据。后续用隔离账号和可控延迟响应验证，不以 VPN 停止替代 Agent 停止。
- PID 15101 切回 70581。原 APK 1.7.31-ui.4 哈希与基线相同，智能分流未连接，Wi-Fi 开，TUN 和虚拟 DNS 残留 0。原 Mac Agent 与独立 P10 已恢复，锁、19103、两条 ESTABLISHED、START、bridge_up=1 已核验。未发布。

#### 2026-12-24 P6.2 真机补验与 UTC 反向计数

- Android de86802、Agent 98f79b3、GNB 80c00fa。临时签名 1.7.31-p62trace，SHA256 `a6cc3ef68b2f39f9e9724c05ad4f639a20a76c49f5f33877af2f8d27bb633a8c`。在源码副本中为已有节点提供本地 config use 入口、记录同步结果、UDP 帧长及类型和通过策略检查的长度。未记录载荷。测试入口和采样代码不进入产品。
- 生产网关，PID 12616，70581 → 87276 后点击同步。10:49:29.810 的 nativeSyncBundle(true) 回执为 switch=false、ok=true、节点尾号 87276、updated=true、rev=2。rev 是该会话的 BundleRevision，表示成功应用次数，不能当作服务端版本号。隔离目录中的下载中换账号、换节点、Stop 及重启真机反例见 mynet_agent 3d5e24a 的 docs/EMBEDDED_RUNTIME_P6.md。未操作第二个生产账号。
- 两次双向主动 ICMP 各 4/4、TCP 8192 字节及 UDP 1024 字节随机回显均通过，Mac 对端为 tcp，桥和租约有效。第一次业务窗口手机发/收 22256/22264，Mac 发/收 22264/22256，空闲期均增 1228。无通知帧，差异复现断言失败，保留该对照。
- 增加 Mac 本地出口 19106 的长度采样，按 UDP 载荷头偏移 2 的类型和子类型 0x0905 单独统计。手机 PID 15442 在 19100 收到两批 300 字节帧，类型 9、子类型 5。10:53:28 Mac 发出 12 帧，手机收到但未计入 RX，差 3600。10:54:12 两端各见 10 帧，差 3000。旧轮未逐帧采集，本轮重现两种差额。

| 10:53:44 至 10:54:20 | 起点 | 终点 | 增量 |
|---|---:|---:|---:|
| Mac 对 87276 TX | 223180 | 249912 | 26732 |
| 手机该端口原始收包字节 | 4828 | 31560 | 26732 |
| 手机 UTC RX | 1228 | 24960 | 23732 |
| 转发通知 | 3600 | 6600 | 3000 |
| 手机 UTC TX | 1228 | 24712 | 23484 |
| Mac 对 87276 RX | 197172 | 220656 | 23484 |

GNB 的 src/gnb_node_worker.c 在 unifield_forwarding_notify 中按可用转发节点发送 NODE_UNIFIED_NOTIFY。src/gnb_uf_node_frame_type.h 中帧体 296 字节，加 4 字节帧头。mynet/utc/gnb_utc.c 的 gnb_utc_send 在本地 sendto 成功后计 TX。接收端 handle_uf_node_notify_frame 对非原生路径提前返回，不采纳转发建议，也不进入 gnb_utc_receive_sized 的 RX 统计。该窗口 26732 − 23732 − 10 × 300 = 0，另一方向也无剩余差额。保留受管限制和原计数语义。后续比较先按同一对端、稳定窗口分开统计原始收包、接纳字节和通知，不按固定差额补数。

- 复核窗口内 Mac 本地出口和手机原始入口均为 61 帧，按长度分组的数量逐项相等。手机接纳 51 帧，仅少 10 帧 300 字节的通知。窗口延长到 10:55:04 后两方向扣除通知的剩余差额仍为 0。
- 本轮进入时 70581 已连接。10:56:17 核对原 1.7.31-ui.4 哈希、节点、智能分流、已连接界面与 TUN，Wi-Fi 开。原 Mac Agent 和独立 P10 已恢复，锁、19103、两条 ESTABLISHED、START 与 bridge_up=1 已核验。手机临时测试目录及探测文件已清理，未发布。

#### 2026-12-24 P6.3 六端共享配置下载

Agent fcd3b11 将 embedded.Runtime 的下载校验与桌面 daemon 统一到 mynetd/bundle.Cache。Android 无需再加下载逻辑。生产接口、身份校验、UTC 与 GNB 不变。桥接代理测试与 iOS 并行时原先争用 18096，现由系统分配回环端口，测试退出关闭服务。修复后 Android 3 个、iOS 4 个桥接 race 顶层用例并行通过。

编译机生成 Android arm64 Go 桥。手机独立执行公共 embedded 测试，8 个顶层用例通过，含下载中换账号、换节点、停止后重启的 3 个子用例。旧代无新写入，临时目录已清理。此次未替换手机 APK，未重新跑生产 VPN 业务。六目标构建和下一阶段验收见 mynet_agent/docs/EMBEDDED_RUNTIME_P6.md。

#### 2026-12-24 P6.4 公共运行时回归

Android 继续复用 embedded.Runtime 与 bundle.Cache，不启用 iOS 的进程交接适配。编译机 arm64 Go 桥构建通过，Mac 桥 race 3 项。Android 17 独立测试制品 SHA256 ce53da871b3e45f2da51cdcfe2d0f1db67e82a5a3699ef9703696d73b8d76bcb，10 个顶层用例和 5 个下载中断子例通过。32 字节处切账号、换节点、停止、同身份重认领和 A→B→A 均未改变旧文件、mtime 或 Apply 次数。后两项使用隔离共享代次夹具。另测控制权交接前心跳排队，以及模式存储切换后拒绝旧代同步和统计。未覆盖真实账号切换，未替换 APK，已清理测试目录。详见 Agent 的 EMBEDDED_RUNTIME_P6.md。

### UTC 设置操作与公共 Agent 边界

MynetUTCSettings 只做入参、回参和本地状态适配。云端设置读取与变更经 embedded.Runtime.WithSession 加入当前会话，公共 Agent 负责核对账号、租户、节点、设置事务代次与网络请求取消。停止或更换会话会等待已接纳的任务退出，旧结果不可交给新会话。local_status 为只读快照。既有运行中的受管路径仍容忍同一身份的凭据轮转。本次不改变 JNI 数据面、开通资格或多对端能力。详见 mynet_agent/docs/UTC_AGENT_BOUNDARIES.md。
