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

GNB_ROOT=${MYNET_GNB_ROOT:-$(sh "$ROOT/scripts/pinned_gnb.sh")}
[ -d "$GNB_ROOT" ] || {
  echo "✗ 缺少 GNB 源码目录: $GNB_ROOT（可通过 MYNET_GNB_ROOT 指定）" >&2
  exit 1
}
export MYNET_GNB_ROOT="$GNB_ROOT"

EMBED_UTCD=${MYNET_EMBED_UTCD:-1}
case "$EMBED_UTCD" in
  1)
    UTC_ROOT=${MYNET_UTC_ROOT:-$ROOT/../mynet_utc}
    if [ ! -f "$UTC_ROOT/lib/android/libutcd.so" ] || [ ! -d "$UTC_ROOT/include" ]; then
      echo "✗ 默认要求编入嵌入式 UTC，但缺少 $UTC_ROOT/lib/android/libutcd.so 或 include/（否则已启用 UTC 的设备会报 rc=13 / NATIVE_START_ERROR=-6）。请设置 MYNET_UTC_ROOT，或仅在确需无 UTC 包时显式传 MYNET_EMBED_UTCD=0" >&2
      exit 1
    fi
    export MYNET_UTC_ROOT="$UTC_ROOT"
    echo "▸ UTC 嵌入已启用: MYNET_UTC_ROOT=$MYNET_UTC_ROOT"
    ;;
  0)
    unset MYNET_UTC_ROOT
    echo "⚠ 已显式关闭 UTC 嵌入（MYNET_EMBED_UTCD=0），已存在 UTC 历史的设备将无法连接" >&2
    ;;
  *)
    echo "✗ MYNET_EMBED_UTCD 仅支持 1 或 0，收到: $EMBED_UTCD" >&2
    exit 2
    ;;
esac

echo "▸ 重建原生桥（libmynet_agent.so，含 16KB 页对齐）"
make -C "$ROOT" agent-bridge

echo "▸ assembleRelease versionName=$VERSION versionCode=$VERSION_CODE"
gradle -p "$ROOT/gnb_android" assembleRelease \
  -PverName="$VERSION" -PverCode="$VERSION_CODE" --no-daemon -q

APK="$ROOT/gnb_android/app/build/outputs/apk/release/app-release.apk"
[ -f "$APK" ] || { echo "✗ 未产出 $APK" >&2; exit 1; }

if command -v unzip >/dev/null 2>&1; then
  APK_LIBS=$(unzip -Z1 "$APK")
  for req_so in lib/arm64-v8a/libgnb.so lib/arm64-v8a/libmynet_agent.so; do
    printf '%s\n' "$APK_LIBS" | grep -qx "$req_so" || {
      echo "✗ APK 缺少必需库: $req_so" >&2
      exit 1
    }
  done
  if [ "$EMBED_UTCD" = "1" ]; then
    printf '%s\n' "$APK_LIBS" | grep -qx "lib/arm64-v8a/libutcd.so" || {
      echo "✗ APK 缺少嵌入式 UTC 库: lib/arm64-v8a/libutcd.so" >&2
      exit 1
    }
  fi
fi

ZIPALIGN=$(ls -d "$ANDROID_HOME"/build-tools/*/zipalign 2>/dev/null | tail -n 1 || true)
if [ -n "$ZIPALIGN" ]; then
  "$ZIPALIGN" -c -P 16 4 "$APK" >/dev/null || {
    echo "✗ APK 16KB zipalign 校验失败: $APK" >&2
    exit 1
  }
fi

echo "✓ $APK"
