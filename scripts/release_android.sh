#!/bin/sh
# release_android.sh VERSION [--no-pull] — 一键 Android 发版（本机是唯一源码权威）
#
#   1. 本机 rsync 源码 → 发版机 192.168.100.20（单向，绝不回传源码）
#   2. 发版机跑 release_build.sh（16KB 对齐 + release 签名）与 release_package.sh
#   3. 只把已签名 APK / 校验和 / 证书指纹拉回本机 dist/release/<ver>/
#
# 前置：发版机上已跑过一次 scripts/setup_release_signing.sh
set -eu

VERSION=${1:?用法: sh scripts/release_android.sh VERSION [--no-pull]}
PULL=1
[ "${2:-}" = "--no-pull" ] && PULL=0
case "$VERSION" in v*) VERSION=${VERSION#v} ;; esac

BUILD_HOST="${BUILD_HOST:-root@192.168.100.20}"
REMOTE_OUT="${REMOTE_OUT:-/opt/mynet-club/artifacts/mynet_android/$VERSION}"
LOCAL_REPO="${LOCAL_REPO:-/Users/arthur/Devel/WorkSpaceAI/mynet-club/mynet_android}"
LOCAL_OUT="$LOCAL_REPO/dist/release/$VERSION"
APK_NAME="mynet_android_arm64_v$VERSION.apk"

cd "$LOCAL_REPO"
echo "==> [1/3] Export locked sources and upload a fresh build workspace"
stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
python3 scripts/release_inputs.py "$VERSION" --stage "$stage"
git diff --quiet HEAD -- . && [ -z "$(git ls-files --others --exclude-standard)" ] || {
  echo "Commit Android changes before exporting a release" >&2
  exit 1
}
mkdir "$stage/mynet_android"
git archive -o "$stage/android.tar" HEAD
tar xf "$stage/android.tar" -C "$stage/mynet_android"
rm "$stage/android.tar"
workspace=$(ssh "$BUILD_HOST" 'mktemp -d /opt/mynet-club/android-build.XXXXXXXX')
printf '%s\n' "$workspace" | grep -Eq '^/opt/mynet-club/android-build\.[a-zA-Z0-9]{8}$' || exit 1
case "$REMOTE_OUT" in
  *[!a-zA-Z0-9/_.-]*|'') echo "Invalid remote output path" >&2; exit 1 ;;
esac
REMOTE_REPO="$workspace/mynet_android"
rsync -az "$stage/" "$BUILD_HOST:$workspace/"

echo "==> [2/3] 发版机构建 + 签名 + 打包（${VERSION}）"
ssh "$BUILD_HOST" "set -e; cd $REMOTE_REPO; sh scripts/release_build.sh $VERSION; sh scripts/release_package.sh $REMOTE_OUT $VERSION"

if [ "$PULL" = 1 ]; then
  echo "==> [3/3] 拉回构建产物 → $LOCAL_OUT"
  mkdir -p "$LOCAL_OUT"
  scp "$BUILD_HOST:$REMOTE_OUT/$APK_NAME" \
      "$BUILD_HOST:$REMOTE_OUT/$APK_NAME.sha256" \
      "$BUILD_HOST:$REMOTE_OUT/mynet_android_arm64_v$VERSION.signature.txt" \
      "$LOCAL_OUT/"
  echo "✓ 已发版产物:"
  ls -lh "$LOCAL_OUT"
else
  echo "==> [3/3] 跳过拉取（--no-pull），产物在 $BUILD_HOST:$REMOTE_OUT"
fi
