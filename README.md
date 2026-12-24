# mynet_android

Android 应用通过 VpnService、JNI 和 Go Bridge 使用 MyNet GNB。只构建 ARM64。

## 统一源码基线

开发工作区将 `mynet_android`、`mynet_gnb`、`mynet_agent` 放在同一父目录。配套验证过的 GNB 提交记录在 `gnb.revision`，开发默认编译兄弟仓库的当前源码。复现时先核对 `git -C ../mynet_gnb rev-parse HEAD` 和工作区状态。上游更新统一在 GNB 仓库集成。

- GNB 核心、UTC 策略与 Proxy 由 `../mynet_gnb` 提供。Android 的 TUN、socket 保护、线程唤醒和 poll 循环在 `../mynet_gnb/mynet/platform/android/`。
- `gnb_android/app/src/main/cpp/` 维护 JNI、应用状态转换和智能 DNS。JNI 在启动前通过 `gnb_android_ops_t` 注册回调，DNS 任务按连接代次隔离。CMake 将 `gnb_core`、`gnb_android_platform` 和应用代码链接成 `libgnb.so`。GNB 侧 UTC 策略已编入，独立 utcd 端点尚未嵌入。
- 编译机同步脚本将本机 GNB 的 `src/`、`libs/`、`mynet/` 传到 Android 构建目录下的 `.gnb-source/`，用 `MYNET_GNB_ROOT` 显式指定路径。此目录是临时构建输入，禁止手工维护。许可证保留在 `licenses/opengnb/`。

## 架构要点

- **双进程隔离**：`GnbVpnService` 运行在 `android:process=":vpn"` 独立进程内，通过 JNI 加载 `libgnb.so`，既隔离原生层 `exit()` / crash，又免除跨进程传递 `tun_fd` 与 `SCM_RIGHTS`。
- **防路由环路**：通过 `bind_socket_if()` 钩子对所有 GNB UDPv4/UDPv6 socket 回调 `VpnService.protect(fd)`，同时在 `VpnService.Builder` 中调用 `addDisallowedApplication(packageName)` 双重兜底。
- **双层目录分离**：
  - 静态配置目录（免 Root `adb push`）：`/sdcard/Android/data/club.mynet.gnb/files/conf/`（放 `node.conf`、`route.conf`、`address.conf`、`security/`）
  - 运行时目录（内部私有存储）：`/data/user/0/club.mynet.gnb/files/run/`（放 `gnb.map`、`gnb.pid`、`logs/`、`status.txt`，避免 `/sdcard` FUSE 导致 `mmap(MAP_SHARED)` 失败）

## 编译机调试构建

- JDK 17+
- Android SDK（API 35）+ Android NDK（推荐 r27+，支持 16KB Page Size）+ CMake 3.22.1
- Gradle 8.9+（或使用 Android Studio 打开 `gnb_android/`）

```bash
# 在已同步上述三个仓库的编译机上，从 mynet_android 根目录运行
make test-smart-dns  # Linux 上的离线 DNS 回归
make build
make verify-16k APK_TO_CHECK=gnb_android/app/build/outputs/apk/debug/app-debug.apk
# 产物：gnb_android/app/build/outputs/apk/debug/app-debug.apk
```

## USB 真机调试

```bash
# 1. 安装 APK
adb install -r gnb_android/app/build/outputs/apk/debug/app-debug.apk

# 2. 推送测试节点配置（包含 node.conf / route.conf / address.conf / security/）
./scripts/adb_test.sh push /path/to/your_node_conf

# 3. 首次在手机打开 App 点击 "Start GNB" 完成系统 VPN 授权，后续可直接用命令行控制：
./scripts/adb_test.sh start
./scripts/adb_test.sh status
./scripts/adb_test.sh logs
./scripts/adb_test.sh stop
```

## 稳定性、性能与回归验证（2026-12-18 专项优化）

- **单向构建发版**：`sh scripts/release_android.sh <version>`（本机唯一源码权威 → `rsync` 上传编译机 `192.168.100.20` → `make agent-bridge` + `assembleRelease` + `apksigner` + `zipalign -c -P 16 4` → 仅拉回产物至 `dist/release/<version>/`）。
- **核心架构改进**：
  - OpenGNB Android 原生层：`poll()` 替代 `select()` 消除 `FD_SETSIZE` 1024 上限；per-worker `CLOCK_MONOTONIC` 条件变量替代 `usleep` + `SIGALRM`；并发停止所有 worker 并提前释放 TUN。
  - 智能 DNS：4 线程有界固定线程池 + 32 槽位环形队列 + `tunnel_generation` 隔离，替代每请求 `pthread_create`。
  - VPN 生命周期：`vpnExec` 串行化 + `userStopped` 防误拉起 + 自动重连指数退避与上限（3 次）+ 内存状态缓存与前后台动态降频（前台 2s / 后台 10s）。
  - Go 控制面由公共 Agent 的 `mynetd/embedded.Runtime` 管理。每代串行拉取配置和上报心跳，停止或切换身份时等待旧任务退出。详见 [P6.2 接入记录](docs/ANDROID_P4_P5.md)。
  - UI 主线程：`MainActivity` 状态快照采集移入后台线程池，`onDestroy` 清理线程池与 Handler，缓存按钮 Drawable 与地区检测结果。
- **30 轮真机压测脚本**：

```bash
# 对 USB 连接的真机执行 30 轮连续连接/断开、TUN 释放、系统网络恢复及多域名 DNS 恢复压测
./scripts/stress_test_30.sh 30
```

详细测试数据与修改清单见 [docs/OPTIMIZATION_REPORT_20261218.md](docs/OPTIMIZATION_REPORT_20261218.md)。
