#!/usr/bin/env bash
set -euo pipefail

# Unified local-first build & handoff script (enforces build-host read-only iron rule):
# 1. Push committed local Mac source -> build host 192.168.100.20 (NEVER pull source from build host)
# 2. Build & run 16KB alignment verification (`make dist`) on build host
# 3. Download ONLY the verified APK back to local dist/
# 4. Push local main to GitHub over HTTPS (optional --push) and/or install APK via adb (--install)

BUILD_HOST="${BUILD_HOST:-root@192.168.100.20}"
REMOTE_REPO="/opt/mynet-club/mynet_android"
LOCAL_REPO="/Users/arthur/Devel/WorkSpaceAI/mynet-club/mynet_android"
REMOTE_APK="${REMOTE_REPO}/dist/gnb-android-1.7.0-beta-debug.apk"
LOCAL_APK="${LOCAL_REPO}/dist/gnb-android-1.7.0-beta-debug.apk"

DO_INSTALL=0
DO_PUSH=0
for arg in "$@"; do
  case "$arg" in
    --install) DO_INSTALL=1 ;;
    --push)    DO_PUSH=1 ;;
  esac
done

cd "$LOCAL_REPO"

echo "==> [1/3] Uploading local source -> ${BUILD_HOST}:${REMOTE_REPO} (build host is read-only)..."
rsync -avz --delete \
  --exclude '/.gnb-source/' \
  --exclude '.git/' \
  --exclude 'dist/' \
  --exclude '.gradle/' \
  --exclude 'gnb_android/.gradle/' \
  --exclude 'gnb_android/app/build/' \
  --exclude 'gnb_android/app/.cxx/' \
  --exclude 'gnb_android/app/src/main/jniLibs/' \
  "${LOCAL_REPO}/" "${BUILD_HOST}:${REMOTE_REPO}/"

sh scripts/sync_gnb.sh "$BUILD_HOST" "$REMOTE_REPO"

echo "==> [2/3] Building & verifying 16KB alignment on ${BUILD_HOST}..."
ssh "${BUILD_HOST}" "cd ${REMOTE_REPO} && MYNET_GNB_ROOT=${REMOTE_REPO}/.gnb-source make dist"

echo "==> [3/3] Downloading verified APK -> ${LOCAL_APK}..."
mkdir -p "${LOCAL_REPO}/dist"
scp "${BUILD_HOST}:${REMOTE_APK}" "${LOCAL_APK}"

if [[ "$DO_PUSH" == "1" ]]; then
  echo "==> Pushing local main to GitHub (HTTPS)..."
  git remote set-url origin https://github.com/mynet-club/mynet_android.git 2>/dev/null || \
    git remote add origin https://github.com/mynet-club/mynet_android.git
  git push -u origin main
fi

if [[ "$DO_INSTALL" == "1" ]]; then
  echo "==> Installing verified APK to USB-connected Android device..."
  adb install -r "${LOCAL_APK}"
  adb shell am start -n "club.mynet.gnb/.MainActivity"
fi
