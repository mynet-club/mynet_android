#!/bin/sh
# release_build.sh VERSION — 在发版机上产出已签名的 release APK
#
#   sh scripts/release_build.sh 1.7.0
#   sh scripts/release_build.sh 1.7.0-rc.1
#
# versionCode 由 VERSION 的 major/minor/patch 决定（major*10000+minor*100+patch），
# 保证单调递增且与 versionName 对应；预发布后缀（-rc.1）不影响 code。
set -eu

VERSION=${1:?用法: sh scripts/release_build.sh VERSION（如 1.7.0 / 1.7.0-rc.1）}
ROOT=$(cd "$(dirname "$0")/.." && pwd)
ANDROID_HOME=${ANDROID_HOME:-/opt/android-sdk}
PROPS=${MYNET_ANDROID_KEYSTORE_PROPS:-/opt/mynet-club/secrets/android/keystore.properties}

case "$VERSION" in
  v*) VERSION=${VERSION#v} ;;
esac
BASE=$(printf '%s' "$VERSION" | sed 's/[-+].*$//')
MAJOR=$(printf '%s' "$BASE" | cut -d. -f1)
MINOR=$(printf '%s' "$BASE" | cut -d. -f2)
PATCH=$(printf '%s' "$BASE" | cut -d. -f3)
case "$MAJOR$MINOR$PATCH" in
  *[!0-9]*) echo "✗ 版本号必须形如 1.7.0（得到 ${VERSION}）" >&2; exit 2 ;;
esac
MINOR=${MINOR:-0}; PATCH=${PATCH:-0}
BASE_CODE=$((MAJOR * 10000 + MINOR * 100 + PATCH))
if [ -n "${MYNET_ANDROID_VERSION_CODE:-}" ]; then
  VERSION_CODE="$MYNET_ANDROID_VERSION_CODE"
  case "$VERSION_CODE" in
    ''|*[!0-9]*) echo "✗ MYNET_ANDROID_VERSION_CODE 必须为正整数: $VERSION_CODE" >&2; exit 2 ;;
  esac
  if [ "$VERSION_CODE" -lt "$BASE_CODE" ]; then
    echo "✗ MYNET_ANDROID_VERSION_CODE=$VERSION_CODE 低于基础版本码 $BASE_CODE" >&2
    exit 2
  fi
else
  VERSION_CODE="$BASE_CODE"
  case "$VERSION" in
    *-*) echo "⚠ 预发布版本 $VERSION 未指定 MYNET_ANDROID_VERSION_CODE，默认沿用 $VERSION_CODE（可能与已有候选冲突）" >&2 ;;
  esac
fi

[ -f "$PROPS" ] || {
  echo "✗ 缺少签名材料：$PROPS" >&2
  echo "  先跑一次 scripts/setup_release_signing.sh（只需一次）" >&2
  exit 1
}
export MYNET_ANDROID_KEYSTORE_PROPS="$PROPS"
export ANDROID_HOME ANDROID_SDK_ROOT="$ANDROID_HOME"

echo "▸ 重建原生桥（libmynet_agent.so，含 16KB 页对齐）"
make -C "$ROOT" agent-bridge

echo "▸ assembleRelease versionName=$VERSION versionCode=$VERSION_CODE"
gradle -p "$ROOT/gnb_android" assembleRelease \
  -PverName="$VERSION" -PverCode="$VERSION_CODE" --no-daemon -q

APK="$ROOT/gnb_android/app/build/outputs/apk/release/app-release.apk"
[ -f "$APK" ] || { echo "✗ 未产出 $APK" >&2; exit 1; }
echo "✓ $APK"
