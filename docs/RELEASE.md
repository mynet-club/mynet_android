# Android 发版手册

发版机：`root@192.168.100.20`（只编译，不改源码）。本机是唯一源码与 Git 权威，
源码单向 `rsync` 上传，产物单向拉回。

当前依赖为受管 1.7.0-beta。Gradle、CMake 和同步脚本按 `gnb.revision` 导出源码，开发机从同级 GNB 仓库读取 Git 对象。构建机使用同步后的 `.gnb-source`。仅开发调试时显式设置 `MYNET_GNB_ROOT` 指向其他源码，切换来源后全量编译。

## 0. 一次性准备：签名材料

Android 用**同一把**签名钥才能覆盖升级；钥丢了，已发布版本就永远无法更新。

```sh
# 在发版机上（只需一次）
sudo sh scripts/setup_release_signing.sh
sudo sh scripts/setup_release_signing.sh --show    # 复查证书指纹
```

产物（不入任何仓库，`600`）：

| 文件 | 说明 |
|---|---|
| `/opt/mynet-club/secrets/android/mynet-release.jks` | RSA-4096 / 10000 天 / alias `mynet` |
| `/opt/mynet-club/secrets/android/keystore.properties` | storeFile / storePassword / keyAlias / keyPassword |

**立刻备份**到密码库或离线介质（两个文件一起）。`--force` 会换钥：
换了之后所有已装机用户必须卸载重装、本地节点密钥与登录态全部丢失。

构建侧通过 `MYNET_ANDROID_KEYSTORE_PROPS`（默认
`/opt/mynet-club/secrets/android/keystore.properties`）读取；仓库里没有也不需要任何密钥。

## 1. 版本号规则

- `versionName`：`major.minor.patch[-prerelease]`，例如 `1.7.0`、`1.7.1-rc.1`
- `versionCode`：由脚本按 `major*10000 + minor*100 + patch` 推导（`1.7.0 → 10700`），
  **单调递增、不可回退**；预发布后缀不影响 code（`-rc.1` 与正式版同 code，只发其一）
- 发版时由 `-PverName` / `-PverCode` 注入，`build.gradle.kts` 里的值只是普通构建的默认值

## 2. 发一版

```sh
# 本机执行：上传 → 发版机构建签名 → 拉回产物
sh scripts/release_android.sh 1.7.0
```

分步（在发版机上）：

```sh
sh scripts/release_build.sh 1.7.0        # assembleRelease，-PverName/-PverCode 注入
sh scripts/release_package.sh /opt/mynet-club/artifacts/mynet_android/1.7.0 1.7.0
```

## 3. 产物与校验

`dist/release/<ver>/`：

```
mynet_android_android_arm64_v1.7.0.apk              已签名 APK（仅 arm64-v8a）
mynet_android_android_arm64_v1.7.0.apk.sha256       sha256
mynet_android_android_arm64_v1.7.0.signature.txt    apksigner 证书指纹
```

命名与 ctl 的 `parseFilename` 契约一致：`{name}_{platform}_{arch}_{version}.apk`。

打包阶段强制三道闸（`release_package.sh`）：

1. `apksigner verify --print-certs` —— 未签名 / 签名不完整直接拒绝
2. `zipalign -c -P 16 4` —— 16KB 页对齐（Play 与 64 位新设备的硬要求）
3. `sha256` 落盘 —— 分发与安装前核对

16KB 的 ELF 段对齐另有 `make verify-16k`（校验 `libmynet_agent.so` 与 `libgnb.so` 的
LOAD 段 `0x4000`），发版包可用 `APK_TO_CHECK=<apk> make verify-16k` 复核。

## 4. 分发

| 通道 | 状态 |
|---|---|
| ctl 发布中心（`https://ctl.mynet.club`） | **待接入**：`ReleaseDomainService::PLATFORMS` 需要加 `android`（ext=apk）与架构 `arm64`，`parseFilename` 的平台枚举同步放开 |
| GitHub Releases | 待接 dsplat 通用发布流水线（`release.json` 已按契约提供 build/package） |
| 应用商店（小米/华为/OPPO/vivo/应用宝） | 另需：AAB、图标 512、截图、隐私政策 URL、软著/备案号 —— 未开始 |

## 5. 从 debug 签名迁移

开发期手机装的是 **debug 签名**的包。换成 release 签名后第一次安装必须
`adb uninstall club.mynet.gnb` 再装，否则报签名不一致；卸载会清掉本地节点密钥与登录态，
需要重新扫码绑定（用 `node_issue_claim_token` 出一张新码即可）。

## 6. 常见失败

| 现象 | 原因 |
|---|---|
| `✗ 缺少签名材料` | 发版机没跑 `setup_release_signing.sh` |
| `✗ 未找到签名者证书` | `keystore.properties` 路径不对，或 gradle 没用上 signingConfig |
| `✗ APK 未按 16KB 对齐` | 原生库没用 `-Wl,-z,max-page-size=16384` 重编（`make agent-bridge` 会带上） |
| 装上去报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | 手机上还是 debug 签名的旧包 → 先卸载 |
