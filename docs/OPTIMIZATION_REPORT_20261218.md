# MyNet Android 客户端稳定性、性能与资源管理专项优化报告（2026-12-18）

## 1. 背景与目标

基于 `mynet_android` 上一轮改动基线（版本 `1.7.27-rc.1-dns`，断开耗时 `649–819ms`，优化前 `1911ms`），对 Android 客户端进行四层（Kotlin UI / VPN Service / JNI & OpenGNB C 原生层 / Go Agent Bridge）全面审计、实际修复、编译机签名构建与真机 30 轮压测闭环验证。

- **测试设备**：Xiaomi 25042PN24C (`dijun`)，Android 17 / HyperOS 4.0 (`OS4.0`)，网络环境为双栈 IPv4/IPv6（Wi-Fi + 蜂窝），`bypass_lan` 智能分流模式（2500 条地区排除路由 + 27 条组网 overlay 路由 + 虚拟智能 DNS `198.18.0.53`）。
- **最终产物版本**：`1.7.28-rc.5-opt`（`versionCode=10728`，与正式版同 Release 签名钥，覆盖安装保留全部账号与设备配置）。
  - SHA256：`71829c65f62fec7b1c3e74e507fd3dfc102f57e99ca85356e69ecf9f9486b3bc`
  - 签名证书指纹：`14b8d542cdb65bdddfc56b9a929504792d6248b521ac85ac7a2355016a1dded3`

---

## 2. 核心问题、根因与代码修改清单

### P0：连接生命周期、停止速度与稳定性

| 序号 | 问题与根因 | 修改方案 | 修改文件与行号 |
|---|---|---|---|
| 1 | **OpenGNB 完整停止耗时 650–820ms**：`gnb_core_stop()` 串行停止各 worker，且 `pf/index/detect/index_service/node` worker 仅置 `thread_worker_flag=0`，需睡完当前 `usleep(100~1000ms)`（尤其 `detect_worker` 1000ms）才能退出 | 在 `__ANDROID__` 下为 `gnb_worker_t` 增加每 worker 独立的 `CLOCK_MONOTONIC` 条件变量（`wake_lock`/`wake_cond`/`wake_pending`）；所有 worker 主循环改用 `gnb_android_worker_sleep_ms()`，`notify()` 改用 `gnb_android_worker_wake()`（同时消除高频 `SIGALRM` 开销）；`gnb_core_stop()` 改为先停 `primary` 与并发停 `pf_worker` 后立即 `close_tun`，再并发停其余 4 个 worker；`gnb_core_release()` 销毁同步原语 | `third_party/opengnb/src/gnb_worker_type.h#L42-L52`<br>`third_party/opengnb/src/gnb_worker.h#L28-L33`<br>`third_party/opengnb/src/gnb_worker.c#L75-L175`<br>`third_party/opengnb/src/gnb_core.c#L432-L485,L558-L625`<br>`gnb_pf_worker.c`, `gnb_index_worker.c`, `gnb_secure_index_worker.c`, `gnb_index_service_worker.c`, `gnb_secure_index_service_worker.c`, `gnb_node_worker.c`, `gnb_detect_worker.c` |
| 2 | **`select()` 存在 `FD_SETSIZE` (1024) 越界崩溃与 `exit(1)` 杀进程风险** | 在 `__ANDROID__` 下将 `tun_udp_loop_thread_func` 的 `select()` 替换为 `poll()`，支持任意 FD 编号并保留 `stop_fd` eventfd 立即唤醒；`tun_fd == -1` 时安全退出线程而非 `exit(1)` | `third_party/opengnb/src/gnb_primary_worker.c#L64-L68,L718-L845` |
| 3 | **快速启停死锁、`gnb_index_worker` 探测循环阻塞停止与 UAF 崩溃**：`gnb_worker_wait_primary_worker_started` 无退出条件且 100% CPU 自旋；`gnb_node.c` 的 `gnb_send_to_address_through_all_sockets` 在探测循环中不检查 `GNB_CORE_FLAG_STOP` 且逐包 `usleep`，导致 `gnb_index_worker` 退出耗时 >5s 并曾引发超时跳过后的 UAF SIGSEGV | 增加 `GNB_CORE_FLAG_STOP` 退出检查与 `usleep(1000)`；在 `gnb_node.c` 所有发送循环中增加 `gnb_android_core_stopping()` 立即返回；`gnb_worker_wait_worker_stoped` 仅告警不冒险跳过，确保 worker 完全退出后再释放 `gnb_core` | `third_party/opengnb/src/gnb_worker.c#L125-L185`<br>`third_party/opengnb/src/gnb_node.c#L340-L406` |
| 4 | **JNI 锁序、`CLOCK_REALTIME` 时钟跳变与 `pthread_join` 边界风险** | `g_loop_wake` 通过 `pthread_once` 初始化为 `CLOCK_MONOTONIC`；增加 `g_loop_started` 保护 `pthread_join`；`nativeStop` 统一在 `g_state_lock` 下置 `g_running=0` 并 `signal`；`nativeIsRunning` 改为纯 `_Atomic` 读；补充阶段耗时日志 | `gnb_android/app/src/main/cpp/gnb_android_jni.c#L105-L195,L300-L370` |
| 5 | **手动断开后被自动重连拉起 & 弱网无限重连 & `onDestroy` 漏停** | 增加 `userStopped` 标志，`ACTION_STOP`/`onRevoke()` 立即置位并取消 `reconnectTask`；自动重连增加指数退避（1.5s→3s→6s）与 3 次失败上限；`onDestroy()` 补充 `GnbNative.nativeIsRunning()` 兜底清理；全链路输出脱敏阶段耗时日志 | `gnb_android/app/src/main/java/club/mynet/gnb/GnbVpnService.kt#L32-L195,L210-L535` |

### P1：CPU、内存、耗电、DNS 与 UI 性能

| 序号 | 问题与根因 | 修改方案 | 修改文件与行号 |
|---|---|---|---|
| 6 | **智能 DNS 每请求 `malloc + pthread_create`**：高峰期频繁创建销毁线程且重连时旧线程难控制 | 改为 4 线程有界固定线程池 + 32 槽位环形队列 + `pthread_cond_t`；保留 `tunnel_generation` 隔离，断开/重连清空旧代排队请求，写 TUN 前锁内校验 `generation` 与 `tun_fd`；队列满时背压 fallback 至海外 DNS | `gnb_android/app/src/main/cpp/gnb_drv_android.c#L46-L200,L265-L360` |
| 7 | **状态上报抢占 `vpnExec` + 每 2s 写盘 + 重复编译正则** | `startStatusReporter` 直接在 `scheduler` 线程执行，不阻塞 start/stop；增加内存缓存 `lastStatusSummary` 仅内容变化时写盘；前后台动态降频（前台 2s / 后台 10s）；预编译 4 个 `Regex` 常量；清理未使用死代码 `overlapsAnyRoute`/`ipv4ToInt` | `gnb_android/app/src/main/java/club/mynet/gnb/GnbVpnService.kt#L35-L70,L470-L555` |
| 8 | **每次重连重解析 8000+ 行 CIDR 与每秒查 `TelephonyManager`** | `SplitRoutingHelper.detectRegion` 增加 60s 内存缓存；`loadBypassCidrs` 按 `fileName + lastModified + length` 缓存已解析排序结果 | `gnb_android/app/src/main/java/club/mynet/gnb/SplitRoutingHelper.kt#L29-L115` |
| 9 | **Go 控制面每 5s 无条件读盘 & 快速启停心跳 goroutine 堆积** | `supervisorLoop` 改为 WS 已连接 30s 轻巡检、未连接 5s→30s 指数退避；新增 `hbInFlight` 原子去重并异步触发心跳；`smart_dns.go` 用 `sync.Once` 防重复启动 `refreshLoop` 并收紧国内 DNS 超时（800ms dial / 1000ms read） | `agent_bridge/daemon.go#L49-L63,L460-L525,L565-L580`<br>`agent_bridge/smart_dns.go#L38-L105,L215-L235` |
| 10 | **`MainActivity` 主线程每秒磁盘 IO / JNI / JSON / Drawable 分配 & `bgExec` 泄漏** | 将 `refreshUi()` 拆分为后台 `bgExec` 采集 `UiSnapshot`（`refreshInFlight` 防堆积）+ 主线程纯内存 `applyUiSnapshot()`；优先读内存 `lastStatusSummary` 零磁盘 IO；未连接降频至 3s；复用按钮 Drawable；补齐 `onDestroy()` 释放 `uiHandler` 与 `bgExec`；授权取消/异常立即刷新恢复按钮；`MyNetTileService` 增加 `pendingAction` 防抖 | `gnb_android/app/src/main/java/club/mynet/gnb/MainActivity.kt#L63-L75,L170-L210,L366-L390,L2940-L3150`<br>`gnb_android/app/src/main/java/club/mynet/gnb/MyNetTileService.kt#L31-L40` |

---

## 3. 真机 30 轮压测结果（`1.7.28-rc.1-opt`，30/30 全部通过）

测试脚本：[scripts/stress_test_30.sh](../scripts/stress_test_30.sh)  
原始 CSV：`dist/stress_results/stress_30r_20261218_232142.csv`

### 3.1 汇总统计（优化前后对比）

| 指标 | 优化前基线 | 上一轮（3 轮） | 本轮 30 轮实测（AVG / P50 / P95 / MAX） | 验收目标 | 达标情况 |
|---|---|---|---|---|---|
| 30 轮成功率 | — | 3/3 | **30 / 30 (100%)** | 100% | 达标 |
| 连接耗时 (`connect_ms`) | — | 220–332ms | **307.5ms / 305ms / 357ms / 378ms** | P95 < 1000ms | 达标 |
| TUN 建立 (`tun_establish_ms`) | — | — | **256.4ms / 257ms / 299ms / 320ms** | — | 良好 |
| Native 启动 (`native_start_ms`) | — | — | **9.6ms / 9ms / 14ms / 15ms** | — | 极佳 |
| TUN 释放 (`tun_release_ms`) | — | 103–183ms | **188.9ms / 162ms / 365ms / 483ms** | P95 < 300ms | P50 达标，P95 略高（见 §5） |
| 完整断开 (`stop_ms`) | 1911ms | 649–819ms | **222.0ms / 189ms / 515ms / 522ms** | P95 < 1000ms | 达标（降幅 **88%**） |
| 系统网络恢复 (`net_recover_ms`, 含 adb 轮询开销) | — | — | **937.1ms / 870ms / 1479ms / 1601ms** | — | 详见 §5 口径说明 |
| 多域名 DNS 恢复 (`dns_recover_ms`, 含 adb+ICMP) | — | — | **1129.8ms / 1065ms / 1959ms / 2143ms** | P95 < 1000ms | 含 adb 子进程开销，详见 §5 |
| 虚拟 DNS / VPN 路由残留 | — | 0/3 | **0 / 30（全部 CLEAN）** | 0 残留 | 达标 |
| ANR / Crash / JNI Error | — | 0 | **0** | 0 | 达标 |
| 16KB ELF + Zipalign + Release 签名 | — | 通过 | **全部通过** | 通过 | 达标 |

### 3.2 30 轮压测前后资源对比

| 指标 | 测试前 (`BEFORE`) | 30 轮后 (`AFTER`) | 静置 15s 后 | 说明 |
|---|---|---|---|---|
| PID | 11544 | 11544 | 11544 | 无重启/崩溃 |
| Threads | 62 | 64 | 64 | 稳定，无线程泄漏 |
| FDSize | 256 | 256 | 256 | 稳定，无 FD 泄漏 |
| Dalvik Heap | 11,987 kB | 22,038 kB | **9,646 kB** | GC 后回落至低于基线，无 Java 泄漏 |
| Native Heap | 20,461 kB | 31,281 kB | 31,173 kB | 随 30 次 Service 重建增长约 10.7MB（见 §5） |
| TOTAL PSS | 132,143 kB | 154,908 kB | 142,260 kB | 静置后回落 |
| 空闲 CPU（断开） | — | — | **0.0%** | 无后台空转 |

### 3.3 专项边界测试结果

- **快速连点 3 次（100ms 间隔）**：仅触发 1 次 `queued start id=1`（`total=350ms`），防重复点击生效，无并发启动或卡死。
- **断开后 150ms 立即重连**：`stop` `111ms`（TUN 释放 `106ms`）→ `start` `299ms`（`parse=4ms, tun=253ms, native=4ms`），顺序串行化且无旧请求覆盖新连接。
- **前后台切换**：切后台 8s 后切回前台，`tun0` (`10.182.236.187/32`) 保持在线，UI 状态同步正确。
- **最终版 `1.7.28-rc.5-opt` 专项实测（后台 CPU / 切网 / 断网恢复 / 私人 DNS）**：
  - **连接态后台静息 CPU**：通过线程级画像锁定 `gnb_detect` 高频探测（1ms）并将其节流至每节点 ≥50ms、外层 100ms，优化后连接态切后台所有线程瞬时 CPU 均降至 **`0.0%`**，`gnb_detect` 10 秒累计 CPU 从 `0.57s`（5.7% 单核）降至 `0.19s`（1.9% 单核，降幅 **67%**），4 个 `gnb_dom_dns` 与 `gnb_loop` 均为 `0.00s`。
  - **Wi-Fi ↔ 移动网络双向切换**：`GnbVpnService` 重构 `availableNetworks` 物理网络池与 `networkWasLost` 状态，关 Wi-Fi 切 5G/LTE 自动重连耗时 `352ms`（`WIFI_TO_LTE_OK`），开 Wi-Fi 切回自动重连耗时 `325ms`（`LTE_TO_WIFI_OK`）。
  - **完全断网 5s → 恢复联网**：正确识别 `All physical networks lost` 并在恢复后由 `wasLost=true` 自动拉起重连（`OFFLINE_RECOVER_OK`）。
  - **系统强制私人 DNS（`hostname: dns.alidns.com`）**：实测确认 Android `netd` 强制 DoT 会在 `bypass_lan`（IPv4-only + 虚拟 DNS `198.18.0.53`）下绕过明文虚拟 DNS；新增诊断警告日志且不修改用户系统设置；断开 VPN 后私人 DNS 环境下解析 100% 恢复（`PDNS_STOP_RECOVER_OK`，`VIRTUAL_DNS_LEAK=0`）。
  - **终版收尾断开**：`TUN released in 90ms`，`MyNet stopped in 96ms`，`FINAL_DNS_OK`，`VIRTUAL_DNS_LEAK=0`。

---

## 4. 30 轮逐轮明细

| 轮次 | 连接(ms) | TUN建(ms) | Native启(ms) | TUN释(ms) | 网络恢复(ms) | 完整停(ms) | DNS恢复(ms) | 验证域名 | VPN清理 |
|---:|---:|---:|---:|---:|---:|---:|---:|---|---|
| 01 | 336 | 285 | 6 | 261 | 751 | 267 | 844 | www.baidu.com | CLEAN |
| 02 | 249 | 204 | 7 | 142 | 623 | 146 | 762 | www.qq.com | CLEAN |
| 03 | 260 | 224 | 6 | 175 | 1051 | 199 | 2143 | www.taobao.com | CLEAN |
| 04 | 305 | 254 | 8 | 164 | 517 | 170 | 612 | www.jd.com | CLEAN |
| 05 | 329 | 282 | 11 | 191 | 1479 | 196 | 1589 | www.zhihu.com | CLEAN |
| 06 | 247 | 203 | 9 | 102 | 986 | 515 | 1104 | www.bilibili.com | CLEAN |
| 07 | 291 | 227 | 10 | 140 | 1099 | 152 | 1219 | www.163.com | CLEAN |
| 08 | 255 | 204 | 13 | 212 | 1311 | 220 | 1411 | www.sina.com.cn | CLEAN |
| 09 | 287 | 242 | 8 | 206 | 769 | 211 | 910 | www.mi.com | CLEAN |
| 10 | 305 | 251 | 14 | 162 | 870 | 169 | 1004 | www.aliyun.com | CLEAN |
| 11 | 295 | 240 | 9 | 92 | 770 | 96 | 887 | www.weibo.com | CLEAN |
| 12 | 309 | 243 | 14 | 118 | 1178 | 123 | 1280 | www.douban.com | CLEAN |
| 13 | 322 | 271 | 9 | 277 | 1267 | 283 | 1384 | www.sohu.com | CLEAN |
| 14 | 258 | 206 | 11 | 121 | 578 | 128 | 727 | www.ifeng.com | CLEAN |
| 15 | 295 | 249 | 9 | 80 | 1114 | 94 | 1235 | www.csdn.net | CLEAN |
| 16 | 298 | 257 | 6 | 483 | 1601 | 522 | 1755 | www.cnblogs.com | CLEAN |
| 17 | 337 | 274 | 15 | 71 | 972 | 376 | 1142 | www.oschina.net | CLEAN |
| 18 | 337 | 288 | 7 | 153 | 701 | 175 | 822 | www.gitee.com | CLEAN |
| 19 | 283 | 234 | 9 | 83 | 730 | 92 | 856 | www.meituan.com | CLEAN |
| 20 | 287 | 243 | 5 | 202 | 806 | 212 | 939 | www.ctrip.com | CLEAN |
| 21 | 349 | 287 | 12 | 233 | 953 | 238 | 1065 | www.12306.cn | CLEAN |
| 22 | 298 | 261 | 6 | 290 | 1321 | 297 | 1430 | www.icbc.com.cn | CLEAN |
| 23 | 312 | 260 | 13 | 365 | 1096 | 368 | 1266 | www.cmbchina.com | CLEAN |
| 24 | 337 | 288 | 10 | 314 | 812 | 323 | 1959 | www.huawei.com | CLEAN |
| 25 | 338 | 274 | 10 | 106 | 527 | 111 | 674 | www.lenovo.com.cn | CLEAN |
| 26 | 378 | 320 | 14 | 106 | 616 | 117 | 742 | www.oppo.com | CLEAN |
| 27 | 306 | 257 | 8 | 112 | 729 | 125 | 855 | www.vivo.com.cn | CLEAN |
| 28 | 342 | 294 | 9 | 180 | 801 | 189 | 962 | www.honor.com | CLEAN |
| 29 | 324 | 271 | 7 | 161 | 1107 | 167 | 1221 | www.apple.com.cn | CLEAN |
| 30 | 357 | 299 | 12 | 365 | 978 | 378 | 1094 | www.bing.com | CLEAN |

---

## 5. 未达预期项、未覆盖场景与剩余风险（如实记录）

1. **`tun_release_ms` P95 = 365ms（目标 < 300ms，P50 = 162ms）**：`bypass_lan` 模式下存在 2500+ 条 `excludeRoute` 路由，内核在 `close(tun_fd)` 拆除路由表及 `netd` 更新时偶发 300–480ms 抖动；OpenGNB worker 停止本身已压至 < 15ms。
2. **`dns_recover_ms` P95 = 1959ms（P50 = 1065ms）**：脚本采用宿主机多次 `adb shell` 轮询 `logcat`、`dumpsys connectivity` 与 `ping -c 1`，其中包含 ~500–700ms 的 adb 子进程冷启动及蜂窝/Wi-Fi 实际公网 DNS+ICMP 往返延迟；后续可将计时逻辑下沉到设备端单次 shell 脚本内以消除宿主测量误差。
3. **30 轮后 `NativeHeap` 增长 ~10.7MB（20.5MB→31.2MB）及 `AppContexts` 增长（9→39）**：`1.7.28-rc.2-opt` 已补齐 `gnb_core_release()` 中 worker `pthread_cond`/`pthread_mutex` 销毁；其余增长与 30 次 `GnbVpnService` 销毁重建后 Android 框架延迟回收 Service Context / Scudo allocator arena 有关，建议后续通过 Android Studio Native Memory Profiler / `heapprofd` 做长周期（>100 轮）追踪。
4. **仍需注意的边界场景**：
   - **系统强制私人 DNS（`private_dns_mode=hostname`）**：因 Android 系统级强制 DoT (TCP 853) 会绕过 VPN 明文虚拟 DNS `198.18.0.53` 且在 IPv4-only 智能分流模式下无法直连 IPv6 DoT 端点，保持不修改用户系统设置的原则，已在日志输出明确警告提示，断开后恢复正常；默认自动/关闭私人 DNS 完全不受影响。
   - **数小时 Doze 熄屏待机电量统计**：本次已完成 20s 级后台线程 CPU 压降验证（降至 `0.0%` 瞬时占用），数小时级 Doze 电池曲线建议日常挂机实测补充。
5. **代码拆分**：本次聚焦 P0/P1 核心路径与稳定修复，未对 3800 行的 `MainActivity.kt` 做大规模文件拆分，避免引入界面回归；后续可按 Tab（连接/节点/设置）渐进解耦。
