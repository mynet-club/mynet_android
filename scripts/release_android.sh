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
REMOTE_REPO="${REMOTE_REPO:-/opt/mynet-club/mynet_android}"
REMOTE_OUT="${REMOTE_OUT:-/opt/mynet-club/artifacts/mynet_android/$VERSION}"
LOCAL_REPO="${LOCAL_REPO:-/Users/arthur/Devel/WorkSpaceAI/mynet-club/mynet_android}"
LOCAL_OUT="$LOCAL_REPO/dist/release/$VERSION"
APK_NAME="mynet_android_android_arm64_v$VERSION.apk"

cd "$LOCAL_REPO"
echo "==> [1/3] 上传源码 → $BUILD_HOST:${REMOTE_REPO}（发版机只编译，不改源码）"
rsync -az --delete \
  --exclude '/.gnb-source/' \
  --exclude '.git/' \
  --exclude 'dist/' \
  --exclude '.gradle/' \
  --exclude 'gnb_android/.gradle/' \
  --exclude 'gnb_android/app/build/' \
  --exclude 'gnb_android/app/.cxx/' \
  --exclude 'gnb_android/app/src/main/jniLibs/' \
  "$LOCAL_REPO/" "$BUILD_HOST:$REMOTE_REPO/"

sh scripts/sync_gnb.sh "$BUILD_HOST" "$REMOTE_REPO"

echo "==> [2/3] 发版机构建 + 签名 + 打包（${VERSION}）"
ssh "$BUILD_HOST" "set -e; cd $REMOTE_REPO; export MYNET_GNB_ROOT=$REMOTE_REPO/.gnb-source; sh scripts/release_build.sh $VERSION; sh scripts/release_package.sh $REMOTE_OUT $VERSION"

if [ "$PULL" = 1 ]; then
  echo "==> [3/3] 拉回构建产物 → $LOCAL_OUT"
  mkdir -p "$LOCAL_OUT"
  scp "$BUILD_HOST:$REMOTE_OUT/$APK_NAME" \
      "$BUILD_HOST:$REMOTE_OUT/$APK_NAME.sha256" \
      "$BUILD_HOST:$REMOTE_OUT/mynet_android_android_arm64_v$VERSION.signature.txt" \
      "$LOCAL_OUT/"
  echo "✓ 已发版产物:"
  ls -lh "$LOCAL_OUT"
else
  echo "==> [3/3] 跳过拉取（--no-pull），产物在 $BUILD_HOST:$REMOTE_OUT"
fi
