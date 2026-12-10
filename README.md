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

## 后续阶段规划

- **Phase 2**：集成 `mynet_agent`（Go `gomobile` `.aar`）+ `mynet_gui`（WebView 移动端适配），实现单域登录与自动配置下发。
- **Phase 3**：集成 Proxy Exit（客户端分流 / DNS 拦截 / 分应用代理）与 `utcd` 加速及 Fail-Open 自动切换。
