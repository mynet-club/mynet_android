#!/bin/sh
# release_build.sh VERSION — 在发版机上产出已签名的 release APK
# Uses a clean release_android.sh workspace containing native-sources.json.
set -eu
VERSION=${1:?release version required}
VERSION=${VERSION#v}
ROOT=$(cd "$(dirname "$0")/.." && pwd)
ANDROID_HOME=${ANDROID_HOME:-/opt/android-sdk}
PROPS=${MYNET_ANDROID_KEYSTORE_PROPS:-/opt/mynet-club/secrets/android/keystore.properties}
VERSION_CODE=$(python3 "$ROOT/scripts/release_inputs.py" "$VERSION" --verify)
[ "${MYNET_EMBED_UTCD:-1}" = 1 ] || { echo "Release requires embedded UTC" >&2; exit 1; }

[ -f "$PROPS" ] || {
  echo "✗ 缺少签名材料：$PROPS" >&2
  echo "  先跑一次 scripts/setup_release_signing.sh（只需一次）" >&2
  exit 1
}
export MYNET_ANDROID_KEYSTORE_PROPS="$PROPS"
export ANDROID_HOME ANDROID_SDK_ROOT="$ANDROID_HOME"

export MYNET_GNB_ROOT="$ROOT/../mynet_gnb"
export MYNET_UTC_ROOT="$ROOT/../mynet_utc"
sh "$MYNET_UTC_ROOT/scripts/dev/build-android-utcd.sh"
test -s "$MYNET_UTC_ROOT/lib/android/libutcd.so"

echo "▸ 重建原生桥（libmynet_agent.so，含 16KB 页对齐）"
make -C "$ROOT" agent-bridge

echo "▸ assembleRelease versionName=$VERSION versionCode=$VERSION_CODE"
gradle -p "$ROOT/gnb_android" assembleRelease \
  -PverName="$VERSION" -PverCode="$VERSION_CODE" --no-daemon -q

APK="$ROOT/gnb_android/app/build/outputs/apk/release/app-release.apk"
[ -f "$APK" ] || { echo "✗ 未产出 $APK" >&2; exit 1; }

APK_LIBS=$(unzip -Z1 "$APK")
for lib in libgnb.so libmynet_agent.so libutcd.so; do
  printf '%s\n' "$APK_LIBS" | grep -Fxq "lib/arm64-v8a/$lib" || {
    echo "Missing required APK library: $lib" >&2
    exit 1
  }
done

ZIPALIGN=$(ls -d "$ANDROID_HOME"/build-tools/*/zipalign 2>/dev/null | tail -n 1 || true)
if [ -n "$ZIPALIGN" ]; then
  "$ZIPALIGN" -c -P 16 4 "$APK" >/dev/null || {
    echo "✗ APK 16KB zipalign 校验失败: $APK" >&2
    exit 1
  }
fi

echo "✓ $APK"
