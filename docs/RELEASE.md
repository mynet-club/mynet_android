# Android 发版手册

发版机：`root@192.168.100.20`（只编译，不改源码）。本机是唯一源码与 Git 权威，
源码单向 `rsync` 上传，产物单向拉回。

发行输入由 `gnb.revision` 与 `release-inputs.json` 固定。工作站按完整提交号导出 GNB、Agent、UTC，在全新的编译目录上传源码及 `native-sources.json`。编译前核对各树内容并重新生成 UTC 和 Go 桥。调试构建仍可用 `MYNET_GNB_ROOT`。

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

- 版本名和版本码从 `release-inputs.json` 读取，本次为 1.7.0-beta-rc.1、10776。每次发布先核对渠道记录并递增，禁止同版本替换。
- 发版时由 `-PverName` 和 `-PverCode` 注入。显式传入不一致的版本或版本码会失败。

## 2. 发一版

确认授权后在本机执行 `sh scripts/release_android.sh 1.7.0-beta-rc.1`。使用 `release.json` 时，先在本机空目录运行 `python3 scripts/release_inputs.py 1.7.0-beta-rc.1 --stage "$stage"`，将本仓提交检出到该目录下的 mynet_android，整组单向同步到专属构建目录。每次使用新目录，禁止复用生成物。

## 3. 产物与校验

`dist/release/<ver>/`：

```
mynet_android_arm64_v1.7.0-beta-rc.1.apk              已签名 APK（仅 arm64-v8a）
mynet_android_arm64_v1.7.0-beta-rc.1.apk.sha256       sha256
mynet_android_arm64_v1.7.0-beta-rc.1.signature.txt    apksigner 证书指纹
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
| CTL 版本库 | product=mynet，platform=android，arch=arm64。版本取应用 versionName，另核对 versionCode 递增。GNB 仅作为内置组件记录，不用组件版本推算应用版本。 |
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
