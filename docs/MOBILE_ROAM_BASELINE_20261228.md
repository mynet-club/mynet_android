# 合并前移动端切网优化与实测基线

## 源码定位

| 时间（北京时间） | 仓库及提交 | 可复核的改动 |
| --- | --- | --- |
| 12 月 27 日 20:11–21:13 | mynet_ios 的 afbb035、7149b9f、6e5b42b、e770aa7、5a34947、1bed73c | Build 20–25，蜂窝租约变化、失联恢复、监听器移交、区分隧道与出口、提前测量 RTT、默认出口发现 |
| 12 月 27 日 22:50 | mynet_android 9f30c86，mynet_ios 4ee771d，mynet_agent 534f403 | Android 10764 现场记录，复用 TUN、切网通知、移动端只做终端、两端共享出口发现和路径观测 |
| 12 月 27 日 23:00–23:12 | GNB e21bb0c → feb157b，Android 6908155，iOS a573c98 | e21bb0c 保存旧 Beta 快照的移动改动，feb157b 再加入 Proxy、PONG 和路由改动。10764 真机包使用 6e119c2 加本地修改，不能直接把后来锁定的 feb157b 当作原包 |
| 12 月 28 日 00:46–00:55 | Agent 50b7251、1ac8c8d，Android 4834729、78d662d，iOS 45258e2、a738daf | 公共桥接、网关、DNS、UTC 的生命周期整理 |
| 12 月 28 日 08:49 | Agent 32cdfa6，Android 51fb577，iOS 3f3675b | 15 秒内实收中继回程选择保留，按单目标统计，Wi-Fi 和蜂窝均可触发一次恢复。多目标交替会重置计数，Android 在 10767 已修改，iOS 仍需单独回归 |
| 12 月 28 日 09:43 | Agent 5fbae77，GNB d2c1fa1 | 对比 32cdfa6 和 5fbae77，shared/mobilegnb、mynetd/embedded、mynetd/nodehttp、mynetd/transport 内容相同。Android 和 iOS 两仓当天在 08:49 后无新增提交。GNB 需按实际打包来源判断 |

## 证据与限制

- [10764 真机报告](ANDROID_MOBILE_PATH_10764.md)记录两轮正常切到 5G，手机到出口连续成功分别从 5.7、4.7 秒开始，手机到 Mac 分别为 3.7、4.6 秒。第一次回 Wi-Fi 手机到 Mac 要 30.6 秒，最后一轮仅 3/34。快速切换第二次到 Mac 为 12.3 秒。
- [双机实测记录](../../mynet_ctl/docs/knowledge-base/spec/gnb-beta-migration-results.md#两台在用手机的-vpn-换网)记录原版 Android 10764 和 iOS Build 25。两机互测时 Android 切蜂窝首包约 58.72 秒，iPhone 切蜂窝 0/36。前者基线 2/5，后者 0/14，不能据此单独归因于换网。
- [早上最后的候选](../../mynet_ctl/docs/knowledge-base/spec/gnb-beta-migration-results.md#最后一次本地候选验证)在 Wi-Fi 20/20 后，Android 切蜂窝 38/54，首包 16.81 秒，iPhone 切蜂窝 0/53。测试后两部手机都装回原包。本次 Android 升级前提取的 APK SHA-256 也是 332fff4f1c70f33e361af18748db7bdc0c8e732b0291a38826e07364b74662b0。
- [本次 10765–10767](ANDROID_MOBILE_PATH_10767.md)使用本机 Beta 工作树。其 mynet、src 和 Makefile.inc 与 e21bb0c 无差异。手机端合并覆盖不是目前证据能确认的原因。对端软件、网络运营商、LTE 与 5G、不同目标和发包方向均会影响结果。
- 若要精确对照，需保留同一手机、同一出口和 Mac、相同网络与节奏，同时记录主动请求、出口确认、Mac 隧道应答及双向实际收包。不能只依据 VPN 状态、首包或单一出口通过率签收。

## iOS Build 25 向 Android 10769 的迁移对照

以 iOS 提交 1bed73c 的源码为准，保留 iOS 仓工作区原状。

| iOS 实现 | Android 实现与差异 |
| --- | --- |
| PacketTunnelProvider.swift 第 456–539 行，区分当前物理承载和蜂窝租约 | GnbVpnService.kt 监听网络能力、可用性和 LinkProperties，单独跟踪蜂窝 IPv4 集合。已验证网络切换等待 600 ms，租约变化等待 300 ms，启动期仍有保护时间 |
| PacketTunnelProvider.swift 第 564–650 行，停止内核、应用网络设置、启动后触发 NetworkRebound，4 秒检查零在线对端和零收包 | Android 保留已有 TUN，显式声明底层网络，保护 GNB UDP 套接字后逐个绑定已验证的物理网络。重绑后立即推送状态与网络变化。4 秒检查要求目标总数非零，有新增请求且累计至少 3 个，避免空闲会话被重启 |
| PacketFlowBridge.swift 的 TunnelProgress、CellularRecovery | Android 每 2 秒采样，40 秒内持续至少 5 秒无回复才补救。收到匹配目标的数据、网络再次变化、代次变化、受管 UTC 活跃时抑制重启。与 4 秒检查共用一次恢复机会。保留 10767 的多目标计数 |
| gnb_ios_bridge.c 中前 30 秒的出口发现、查询重试与已发现出口 RTT 测量 | 共享 mobile_exit.h 已覆盖，保留 Android 显式暂停 UTC 时的独立探测分支。未改变授权、请求预算或受管路径策略 |
| iOS 设备唤醒后主动重绑 | Android 不对每次亮屏强制重启。按物理路径变化和新请求判断，测试熄屏时单独验证真实收包 |

额外改动包括 Android 嵌入式 Agent 的旧心跳和同步请求取消、连接池清理、WebSocket 重拨，以及已获得有效通告的中继按当前承载实测路径优先选择。上述为代码对照，真机恢复时间另记。
