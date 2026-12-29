# AGY + Neon 移动端切网交接 · 2026-12-28

## 优先复现 · iOS dev 全部节点显示直连、161 ms

用户确认单位为 ms，iPhone 当前连着 dev，未升 beta。保留连接，先核对实际安装的 App、PacketTunnel 构建号和原生库来源。历史报告把底层公共核心标为 beta，设备为 iPhone Debug Build 9，不能据此判断当前手机渠道。

[历史逐包计时实测报告](../../beta-audit-20261226/android-pause-HMN03X9F/gray/clock/REPORT.md) 记录于 12 月 27 日凌晨。旧 worker 每轮共用 now_time_usec，约 150 ms 休眠使同批节点 RTT 雷同。修复保留 37 秒常规心跳，独立给每次 PING 取微秒时间，NODE 入队即记 received_usec，按节点匹配 PONG 回显戳后用到达时间减发送时间，分别写回 IPv4/IPv6。iPhone 实测 47/48/53/58/72/75/214/226 ms。该报告没有通过全网连通验收。

1. 核对 mynet_gnb_integration 的 e21bb0c 和 feb157b。后者 src/gnb_node_worker.c 第 198、610–612、636、674 行，src/gnb_primary_worker.c 第 434 行及 src/gnb_worker_queue_data.h 必须一起检查。旧队列布局曾导致增量构建丢 PONG，重编需清理相关原生对象。
2. iOS 1bed73c Build 25 的 gnb.revision 为 ab97301，其干净提交仍用旧计时。同一 mynet_gnb_beta 本地工作树有未提交的逐包改动。iOS a573c98 改锁 feb157b，11647dd 更换取源路径，当前锁仍含修复。mynet_gnb main d2c1fa1 的工作树仍可见旧计时。先核对构建日志、MYNET_GNB_ROOT、归档和实际链接对象。手机是否用旧库未证实。
3. 先取匿名逐节点发送戳、回显戳、入队戳、原始 RTT、JSON 和 UI，跨两轮心跳比较，检查入队戳为零时回退到线程时间的路径。允许毫秒取整偶尔同值。另查直连标签，b6827b3 加实测与时效判断，afbb035 优先更新的中继证据。同步 RTT 不能证明路径相同。当前原生 JSON 缺 transport 另查，未证明与 161 ms 有关。

## 停机交接结论

**10770 已装机，切网稳定性未通过。** 第二轮回 Wi-Fi 时出口约 6 秒首回，Mac 双向约 35、36 秒。优先追踪同一目标的去程、回程和中继选择。计时从各段探测开始。详见[真机报告](ANDROID_MOBILE_PATH_10770.md)和[逐包数据](MOBILE_10770_SAMPLES.csv)。

独立 Wi-Fi 熄屏静置 100 秒后三路均为 20/20，仅覆盖短时静置。测试结束时小米 Wi-Fi 开启，VPN 保持连接，已恢复亮屏，停在锁屏界面。iOS 本轮未装机验证。调试到此结束，未发布。

## 可直接复制的接手提示词

> 请接手 MyNet Android、iOS 切网恢复与中继回程问题。先读本文件及同目录 ANDROID_MOBILE_PATH_10770.md、MOBILE_ROAM_BASELINE_20261228.md，再按父目录 AGENTS.md 和各仓规则办。AGY 负责定位、方案取舍、代码和最终判定，Neon 负责按同一份冻结输入做复现、测试和整理证据，执行分工以用户授权和环境规则为准。当前 Android 10770 已在小米覆盖安装，保留数据。不改 iPhone，直到确认当前安装版并有真机操作授权。不要从 main 干净检出覆盖现场，不要先重新安装、改节点、重置手机、切 UTC 或升级服务端。先核对工作区与附带摘要，复用现有证据，把“出口可用而 Mac 双向不通”与“所有目标无回包”分开。优先补每个目标选路与回程的匿名时间线，确认丢失在哪一跳，再一次只改一个变量。不要用重启整条隧道掩盖单对端失联。只做本地开发验证，不发布、不推送、不对外发送日志。设备切换期间若人工操作、权限弹窗或锁屏干扰，标明无效窗口。结束时恢复 Wi-Fi、原 VPN 配置和屏幕状态，报告实际版本、首包、连续恢复、恢复后丢包、未通过项和证据路径。

## 接手的工作区

根目录为 `/Users/arthur/Devel/WorkSpaceAI/mynet-club`。以下仓库独立管理。**这一轮没有提交**，HEAD 不能代表手机上运行的源码。先用各仓的 `git status --short` 和局部 `git diff` 核对，禁止 reset、清理未跟踪文件、整仓覆盖或提交无关改动。Agent 主工作区另有桌面、网关、好友网络等并行工作。

| 仓库 | 本次基线 | 需要保留的内容 |
| --- | --- | --- |
| mynet_android | 51fb577 | JNI、handoff_watch.h、GnbNative.kt、GnbVpnService.kt、MobilePath.kt、两组测试、复测脚本和报告。安装包在 dist/10770.apk |
| mynet_agent | 485c32d | shared/mobilegnb/endpoint.c、mobile_handoff.h、tests/handoff_test.c，mynetd/embedded/runtime.go、isolation_test.go，mynetd/transport/client.go、client_test.go |
| mynet_gnb_beta | 6e119c2 加原有本地修改 | 本轮未编辑该仓。核对 mynet、src、Makefile.inc 与 e21bb0c 一致。Android 和 iOS 的 gnb.revision 都指向 feb157b，复现这批特意显式选用旧测试快照 |
| mynet_ios | 3f3675b | 本轮未修改 iOS 仓、未装机。10770 修改了 iOS 也引用的共享 mobile_handoff.h，下一次构建 iOS 时需要独立验证。参考 Build 25 的 1bed73c 和迁移共享工具的 4ee771d |
| mynet_ctl | 知识库 | 先读 docs/knowledge-base/AGENTS.md §1.10、spec/opengnb-extension-architecture.md、spec/node-dual-status-model.md、spec/gnb-beta-migration-results.md 的双机换网章节 |

[本轮核心文件摘要](MOBILE_10770_INPUTS.sha256)按根目录相对路径生成，只涵盖重点文件，不是完整构建锁。根目录执行 `shasum -a 256 -c mynet_android/docs/MOBILE_10770_INPUTS.sha256` 可检查后续漂移。

## 证据导航

1. [合并前的版本与 iOS 迁移对照](MOBILE_ROAM_BASELINE_20261228.md)。09:43 的 Agent 合并未改这几处移动模块。10764 旧包自身已有约 30 秒的回程缺口。两机互测和 Mac 三向互测目标不同，LTE 与 5G 也不同，不能直接把差异归于一次合并。
2. [Android 10764](ANDROID_MOBILE_PATH_10764.md)、[10765–10767](ANDROID_MOBILE_PATH_10767.md)、[10769–10770](ANDROID_MOBILE_PATH_10770.md)。10768 跳过。10769 安装后第一次漏连 VPN，整批作废。
3. [双机旧版与早上候选的验证](../../mynet_ctl/docs/knowledge-base/spec/gnb-beta-migration-results.md)。iOS Build 25 旧测试与 3f3675b 候选要分开。未找到昨晚 iPhone 每轮完整原始序列，不能补造数据。
4. [本轮去标识化回包序列](MOBILE_10770_SAMPLES.csv)只含阶段、方向、成功序号及汇总。原始临时目录会被系统清理，禁止把截图、设备标识、凭据、控制块原文或完整日志发给外部模型。

## 优先排查的三条路径

### A. 完全无回包

从系统默认物理网络改变记 t0，同时保留发出 Wi-Fi 命令的时刻。核对当前 Android 网络 ID、验证状态和 IPv4 变更，逐个 UDP protect 和 bind 是否成功，再看原生启动、Agent 网络重绑、首个成功心跳、Probe 授权到达、普通或安全索引请求、PUSH、DETECT、签名 PING/PONG、首个 TUN 交付。新包只打出了其中一部分，缺失点要补匿名计数。用 monotonic 时钟，在同一重绑代次内相减。不要记录请求载荷或身份材料。

- Android 源目录 `gnb_android/app/src/main/java/club/mynet/gnb/`。GnbVpnService.kt 约 430 行在启动前设置底层网络，514 行起处理 UDP 绑定，528 行起选择网络，611 行起安排重绑，646 行起检查空路径。GnbNative.kt 先保护 socket，再对描述符副本调用 bindSocket。失败保留受保护的 socket，要核对警告。
- Agent 的 mynetd/embedded/runtime.go 中 NetworkRebound 有代次、VPN 运行态与 5 秒限频。Android 会取消旧心跳和 Probe 同步、关闭专用池空闲连接、唤醒 WebSocket。mynetd/transport/client.go 由唯一 Run 循环重拨。切网后立即通知和首轮状态上报之间有合并，4 秒补救时要核对第二次心跳何时真正发出。
- 重点检验 4 秒空路径补救是否中断进行中的首次发现。10769 已观察到三次触发。用同一构建、同一目标和可关的诊断开关对照，先记录有无已验证进展。不要无限重启或增加包预算。原生普通地址查询间隔 39 秒、登记间隔 60 秒、UF 通告间隔 35 秒，周期相近只能提出假设。
- wwan1 到已授权出口物理地址的 ICMP 常为零，虚拟地址却有回包。不可直接判定运营商断网，也不要把其他公网服务当作测试入口。

### B. 出口正常，Mac 失联

优先复现此项。保持出口有回复，同时单独发手机到 Mac 的请求，再加入反向主动请求，区分反向流量是否促进映射学习。把 Mac 的 utun 请求与回复、物理接口收发、手机 GnbPath 和实际 TUN 写入按秒对齐。曾见 Mac 收到 5 次请求并生成 5 次对应回复，手机该窗 1/6。可确认部分缺口位于生成回复之后，不能单靠 Mac 证明中继丢弃。

- 重点核对 shared/mobilegnb/mobile_handoff.h 的 mobile_save_hops、mobile_restore_hops、mobile_select_measured_hop 和 endpoint.c 的 mobile_return_path。记录候选数量、当前代次匿名槽位、入选依据、是否实测双向、地址族、距离上次接收秒数、实际发送结果。切网不能带回旧地址、PONG、票据、授权、UDP socket 或虚构在线状态。
- 10770 的多候选保存上限为每目标 8、全局 128，恢复后仍需当前承载可达。每 4 个有请求但无回复的计数可尝试替代候选。检查同一秒内多个请求、仅有一个候选、两个强候选交替、第三候选被饿死、没有候选时的原生回退。新逻辑只在 Android 终端过滤器中介入，其他平台编译共享头时注意保存语义变化。
- 复查 mynet_gnb_beta/src/packet_filter/gnb_pf_route.c 中 PING 位优先直连，src/gnb_unified_forwarding.c 的下一跳选择与来源核验，src/gnb_node.c 的 gnb_forward_via，以及 src/gnb_node_worker.c 对 PONG、socket 索引与 UF 通告的处理。旧快照的某些发包路径无有效地址也返回 0，不能把函数成功作为实际送达。若需对端日志，先取得对应设备授权，不改生产配置。
- handoff_watch.h 有两个不同范围。全隧道恢复最多 8 个目标，匹配回包或溢出停止；单目标观察是 32 槽表，按源地址消除等待，碰撞会淘汰记录。只识别 IPv4 ICMP Echo 和 TCP SYN。匹配源的数据未必是同一个会话的回复。IPv6、纯 UDP、已有 TCP 流和业务代理需另测。

### C. 熄屏及 iOS

Android 的 Dozing 是屏幕电源状态，USB 连接下不能等同深度 Doze。切回 Wi-Fi 曾自行亮屏。逐秒核对屏幕、电源、PID、TUN 序号和 VPN 前台服务，分开标注熄屏切网、稳定熄屏静置和重新点亮。不要修改电池白名单、系统休眠策略或锁屏安全策略。

iOS 先核对实际 Build、PacketTunnel 扩展、GNB 和 Agent 来源。比较 1bed73c 与 3f3675b 的 PacketTunnelProvider.swift、PacketFlowBridge.swift、native/gnb_ios_bridge.c。Build 25 已有租约变化、空路径补救、40 秒观察及 wake 重绑。3f3675b 仍采用单目标，交替发包会重置观察。可先补宿主测试，再决定是否迁移 Android 多目标记录。参见 [Roam 测试说明](../../mynet_ios/tests/roam-ui/README.md)、tests/packet_flow.sh 和 tests/exit_paths.sh。先固定另一端，逐端切网，复测双向，最后再做双机组合。不能凭模拟器测试或控制面已连接宣布真机稳定。

## 可复现入口和权限边界

以下供后续执行者使用。当前交接不再开新一轮。先读工作区根规则，执行者分工按用户明确授权。源码只在本机编辑。测试限已获准设备、已有租户、现有节点与本地客户端。不得发布、推送、扫描、改中继或擅自提高权限。不要读取签名配置内容、密钥、令牌、控制块完整转储。只让既有签名流程在编译机内部使用已配置的签名材料。

### 1. 回归

```bash
cd /Users/arthur/Devel/WorkSpaceAI/mynet-club/mynet_agent && MYNET_GNB_ROOT="$PWD/../mynet_gnb_beta" sh shared/mobilegnb/tests/run.sh
cd /Users/arthur/Devel/WorkSpaceAI/mynet-club/mynet_agent && go test -race -count=1 ./mynetd/transport ./mynetd/embedded ./mynetd/nodehttp
cd /Users/arthur/Devel/WorkSpaceAI/mynet-club/mynet_android
out=$(mktemp -d)
cc -std=c11 -Wall -Wextra -Werror -fsanitize=address,undefined -I../mynet_agent/shared/mobilegnb tests/handoff_watch_test.c -o "$out/watch" && "$out/watch"
```

Android 目标构建和 Kotlin 用指定编译机。把当前 MobilePath.kt 与 tests/MobilePathTest.kt 同步到独立测试目录后，在该目录执行以下命令。

```bash
lib=/opt/gradle/gradle-8.9/lib
java -cp "$lib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -classpath "$lib/kotlin-stdlib-1.9.23.jar" MobilePath.kt MobilePathTest.kt -d tests.jar &&
java -cp "tests.jar:$lib/*" club.mynet.gnb.MobilePathTestKt
```

### 2. Android 本地测试包

编译机为 `root@192.168.100.20`，根目录 `/opt/mynet-club`。10770 使用的临时父目录为 `/opt/mynet-club/android-test.Gg6Dwc/10769-r2`，该目录名沿用上一轮，版本以 APK 元数据和 SHA-256 为准。下一轮新建私有目录放三个同级仓库。用 rsync 从本机单向上传冻结的工作区文件，包含相关未提交变更。先审查文件清单，排除 secure-backup、secrets、凭据、.git、dist、.cxx、build、.gradle、local.properties、旧 jniLibs。Android 必需的 zxing-core-3.5.3.jar 需单独核对。禁止整树盲传、反向复制源码或在编译机改源码。构建机不可用先报告。

在编译机新父目录中的 mynet_android 下执行。下列变量要求后续执行者先选择新的本地测试版本，必须高于手机现有 versionCode。不要把示例当作自动授权发布。UTC 是上轮实际依赖的编译机本地产物；若该目录失效，先查找同摘要可验证输入，禁止静默禁用 UTC 或替换 GNB。

```bash
set -eu
export ANDROID_HOME=/opt/android-sdk
export PATH=/opt/gradle/gradle-8.9/bin:$PATH
export MYNET_GNB_ROOT="$PWD/../mynet_gnb_beta"
export MYNET_UTC_ROOT=/opt/mynet-club/luna-freeze-ucfYga7I/mynet_utc
export MYNET_ANDROID_KEYSTORE_PROPS=/opt/mynet-club/secrets/android/keystore.properties
export MYNET_ANDROID_VERSION_CODE="${NEXT_CODE:?set a new local versionCode}"
test -f "$MYNET_UTC_ROOT/lib/android/libutcd.so"
gradle --offline -p gnb_android clean
sh scripts/release_build.sh "${NEXT_NAME:?set a local test versionName}"
apk=gnb_android/app/build/outputs/apk/release/app-release.apk
make verify-16k APK_TO_CHECK="$apk"
/opt/android-sdk/build-tools/35.0.0/apksigner verify --print-certs "$apk" | grep 'certificate SHA-256'
/opt/android-sdk/build-tools/35.0.0/aapt dump badging "$apk" | head -1
sha256sum "$apk"
```

`release_build.sh` 在此只构建本地签名 APK。不要调用发布、上传或分发入口。证书 SHA-256 必须为 `14b8d542cdb65bdddfc56b9a929504792d6248b521ac85ac7a2355016a1dded3`。签名、应用 ID、版本、三个原生库、桥接导出和对齐未通过时停止。跨快照时确认 CMake 对象重建，曾出现队列布局不一致导致完全不收包。只取回 APK 与校验信息，在本机重算摘要。

### 3. 设备和复测

- 只操作 USB 连接的小米测试机。确认用户同意短暂断网、移动流量及熄屏。先记录设备版本、屏幕、联网、VPN 状态和本地回退制品。用 `adb -d install -r "$APK"` 同签名覆盖，禁止卸载、清除数据、强制降级。启动 `adb -d shell am start -n club.mynet.gnb/.MainActivity`。覆盖安装会停止旧 VPN，核对 MyNet 前台后找到“一键连接”，横屏需滚动；底部“连接”是页签。遇锁屏或权限弹窗交用户处理。
- 先检查 VPN 服务、tun0 /32、启动成功、默认出口、UTC 暂停状态与进程。检查手机 10.182.236.187、Mac 10.182.236.181、出口 10.182.236.188 是否仍对应原节点。Mac utun 号按路由查，不能固定。手机 LTE 接口可能不再是 wwan1。地址或设备变化先更新脚本，确认测试范围。
- 在 Android 仓使用 `bash scripts/handoff_mobile_test.sh 10770 1.7.38-local.19` 可复测**已安装**版本。该脚本操作 Wi-Fi 和屏幕，使用 Mac 本地 sudo 非交互抓取指定 GNB 端口头部。脚本先等待系统默认网络切换再发包，恢复秒数只从本段第一次探测算，不能同 10764 从切换命令计时的数字直接相减。它校验基线发包数量，需人工复核成功率。简版 `scripts/handoff_test.sh` 仅做亮屏快速切换，不能代替熄屏验证。
- 不要只看 index.txt。按原始 *.state 中 `mWakefulness=(Awake|Dozing|Asleep)` 搜索，字段前可能有下划线。按包含 `bytes from` 且带 icmp_seq 的行去重，Android 1 起，Mac 0 起。若最后一包无回复，连续至末包的成功序列记空。记录总丢包及首次成功之后的缺口。切回 Wi-Fi 可能触发亮屏，分段单列，不要把 Dozing 记成深度休眠。
- 后续建议单独规定验收门槛并让用户确认。本轮用全窗零回复、恢复后再次长断、进程或 TUN 丢失作为明确失败信号。下轮可在稳定基线上做至少三次双向切换，分别给出首包、连续回包时间、恢复后 30 秒丢包和最长无回包；再测熄屏长时静置和一项获准的实际业务。不要靠重复刷成功结论。
- 异常先恢复 Wi-Fi，核对默认网络、屏幕、隧道与残留抓包进程。保留失败证据。若应用无法连接，先排查系统授权与对应代次日志。同签名旧 APK 可能因 versionCode 较低被 Android 拒绝，不能直接承诺回退。经用户同意后可按已验证旧源码、相同签名和更高本地版本码重建，并核对数据兼容性。保留当前账号和节点，禁止以卸载恢复。
