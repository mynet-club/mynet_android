#!/bin/sh
# release_package.sh OUT_DIR VERSION — 校验签名/16KB 并对齐 ctl 命名
#
# 产物：
#   mynet_android_arm64_v<ver>.apk     与 ctl parseFilename 的
#                                              {name}_{platform}_{arch}_{version}.apk 同构
#   mynet_android_arm64_v<ver>.apk.sha256
#   mynet_android_arm64_v<ver>.signature.txt   apksigner 证书指纹
set -eu

OUT_DIR=${1:?用法: sh scripts/release_package.sh OUT_DIR VERSION}
VERSION=${2:?用法: sh scripts/release_package.sh OUT_DIR VERSION}
case "$VERSION" in v*) VERSION=${VERSION#v} ;; esac

ROOT=$(cd "$(dirname "$0")/.." && pwd)
VERSION_CODE=$(python3 "$ROOT/scripts/release_inputs.py" "$VERSION" --metadata)
ANDROID_HOME=${ANDROID_HOME:-/opt/android-sdk}
APK="$ROOT/gnb_android/app/build/outputs/apk/release/app-release.apk"
NAME="mynet_android_arm64_v$VERSION.apk"

[ -f "$APK" ] || { echo "✗ 未找到 release APK（先跑 scripts/release_build.sh）: $APK" >&2; exit 1; }

BUILD_TOOLS=$(ls -d "$ANDROID_HOME"/build-tools/* 2>/dev/null | sort -V | tail -1)
[ -n "$BUILD_TOOLS" ] || { echo "✗ 找不到 build-tools（ANDROID_HOME=${ANDROID_HOME}）" >&2; exit 1; }
APKSIGNER="$BUILD_TOOLS/apksigner"
ZIPALIGN="$BUILD_TOOLS/zipalign"

# Never relabel a previous signed APK as the new version.
badging=$("$BUILD_TOOLS/aapt" dump badging "$APK")
package=$(printf '%s\n' "$badging" | sed -n '/^package: /p')
case "$package" in
  *"name='club.mynet.gnb'"*"versionCode='$VERSION_CODE'"*"versionName='$VERSION'"*) ;;
  *) echo "APK identity differs from release-inputs.json" >&2; exit 1 ;;
esac
MYNET_UTC_ROOT="$ROOT/../mynet_utc" make -C "$ROOT" verify-16k APK_TO_CHECK="$APK"

echo "▸ 校验签名"
[ -x "$APKSIGNER" ] || { echo "✗ 缺 apksigner: $APKSIGNER" >&2; exit 1; }
"$APKSIGNER" verify --print-certs "$APK" > /tmp/mynet-apk-certs.txt 2>&1 || {
  echo "✗ 签名校验失败（是否漏了签名材料？）" >&2
  cat /tmp/mynet-apk-certs.txt >&2
  exit 1
}
grep -q "Signer #1 certificate SHA-256" /tmp/mynet-apk-certs.txt || {
  echo "✗ 未找到签名者证书，拒绝打包" >&2
  exit 1
}

echo "▸ 校验 16KB 页对齐（zipalign -c -P 16 4）"
[ -x "$ZIPALIGN" ] || { echo "✗ 缺 zipalign: $ZIPALIGN" >&2; exit 1; }
"$ZIPALIGN" -c -P 16 4 "$APK" >/dev/null || { echo "✗ APK 未按 16KB 对齐" >&2; exit 1; }

mkdir -p "$OUT_DIR"
cp "$APK" "$OUT_DIR/$NAME"
cp /tmp/mynet-apk-certs.txt "$OUT_DIR/mynet_android_arm64_v$VERSION.signature.txt"
if command -v sha256sum >/dev/null 2>&1; then
  (cd "$OUT_DIR" && sha256sum "$NAME" > "$NAME.sha256")
else
  (cd "$OUT_DIR" && shasum -a 256 "$NAME" > "$NAME.sha256")
fi

echo "✓ $OUT_DIR/$NAME"
cat "$OUT_DIR/$NAME.sha256"
grep "Signer #1 certificate SHA-256" /tmp/mynet-apk-certs.txt | sed 's/^ */  证书 /'
