# Android 解耦回归与 utcd 嵌入验证

> [移动端开发约束与 P5–P9 规划](../../mynet_ctl/docs/knowledge-base/spec/opengnb-extension-architecture.md)。平台独立、扩展独立、承载可替换。公共 UTC 范围仅限客户端，MyNet 受管策略继续生效。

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
