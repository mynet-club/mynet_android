# mynet_android

MyNet Android 客户端仓库。当前处于 **Phase 1（`gnb_android`）**，仅实现免 Root 的 OpenGNB 数据面与 USB 手动配置调试壳。

## 上游基线

- **基线来源**：上游官方 [opengnb/opengnb](https://github.com/opengnb/opengnb) **v1.6.9**（commit `e6f876e`，位于 `third_party/opengnb/`）
- **最小侵入原则**：仅在 `third_party/opengnb/src/gnb_tun_drv.h` 与 `src/gnb_core.c` 增加 `#if defined(__ANDROID__)` 驱动绑定分支；Android TUN 驱动（`gnb_drv_android.c`）与 JNI 桥接（`gnb_android_jni.c`）均独立存放在 `gnb_android/app/src/main/cpp/`。

## 架构要点（Phase 1）

- **双进程隔离**：`GnbVpnService` 运行在 `android:process=":vpn"` 独立进程内，通过 JNI 加载 `libgnb.so`，既隔离原生层 `exit()` / crash，又免除跨进程传递 `tun_fd` 与 `SCM_RIGHTS`。
- **防路由环路**：通过 `bind_socket_if()` 钩子对所有 GNB UDPv4/UDPv6 socket 回调 `VpnService.protect(fd)`，同时在 `VpnService.Builder` 中调用 `addDisallowedApplication(packageName)` 双重兜底。
- **双层目录分离**：
  - 静态配置目录（免 Root `adb push`）：`/sdcard/Android/data/club.mynet.gnb/files/conf/`（放 `node.conf`、`route.conf`、`address.conf`、`security/`）
  - 运行时目录（内部私有存储）：`/data/user/0/club.mynet.gnb/files/run/`（放 `gnb.map`、`gnb.pid`、`logs/`、`status.txt`，避免 `/sdcard` FUSE 导致 `mmap(MAP_SHARED)` 失败）

## 本地构建前置要求

- JDK 17+
- Android SDK（API 35）+ Android NDK（推荐 r27+，支持 16KB Page Size）+ CMake 3.22.1
- Gradle 8.9+（或使用 Android Studio 打开 `gnb_android/`）

```bash
cd gnb_android
gradle assembleDebug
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
  - Go 控制面：`supervisorLoop` 指数退避巡检（5s→30s）与 `hbInFlight` 心跳去重。
  - UI 主线程：`MainActivity` 状态快照采集移入后台线程池，`onDestroy` 清理线程池与 Handler，缓存按钮 Drawable 与地区检测结果。
- **30 轮真机压测脚本**：

```bash
# 对 USB 连接的真机执行 30 轮连续连接/断开、TUN 释放、系统网络恢复及多域名 DNS 恢复压测
./scripts/stress_test_30.sh 30
```

详细测试数据与修改清单见 [docs/OPTIMIZATION_REPORT_20261218.md](docs/OPTIMIZATION_REPORT_20261218.md)。
