#!/usr/bin/env bash
set -euo pipefail

# Unified local handoff script:
# 1. Sync committed repo from build host 192.168.100.20 -> local Mac
# 2. Push main to GitHub over HTTPS (matches mynet_agent credentials)
# 3. Optionally install latest APK to USB-connected Android device (--install)

BUILD_HOST="${BUILD_HOST:-root@192.168.100.20}"
REMOTE_REPO="/opt/mynet-club/mynet_android"
LOCAL_REPO="/Users/arthur/Devel/WorkSpaceAI/mynet-club/mynet_android"

mkdir -p "$LOCAL_REPO"

echo "==> [1/2] Syncing repo from ${BUILD_HOST}..."
rsync -avz --exclude 'dist/' --exclude '.gradle/' --exclude 'gnb_android/.gradle/' \
  --exclude 'gnb_android/app/build/' --exclude 'gnb_android/app/.cxx/' \
  "${BUILD_HOST}:${REMOTE_REPO}/" "$LOCAL_REPO/"

cd "$LOCAL_REPO"
git remote set-url origin https://github.com/mynet-club/mynet_android.git 2>/dev/null || \
  git remote add origin https://github.com/mynet-club/mynet_android.git

echo "==> [2/2] Pushing main to GitHub..."
git log -n 2 --oneline
git push -u origin main

if [[ "${1:-}" == "--install" ]]; then
  echo "==> [3/3] Installing APK from ${BUILD_HOST} to Android device..."
  bash "$LOCAL_REPO/scripts/install_from_build_host.sh"
fi
