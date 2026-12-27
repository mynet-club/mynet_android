#!/usr/bin/env bash
set -euo pipefail

BUILD_HOST="${BUILD_HOST:-root@192.168.100.20}"
REMOTE_APK="/opt/mynet-club/mynet_android/dist/gnb-android-1.7.0-beta-debug.apk"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
LOCAL_APK="${REPO_DIR}/dist/gnb-android-1.7.0-beta-debug.apk"
PKG="club.mynet.gnb"
CONF_REMOTE="/sdcard/Android/data/${PKG}/files/conf"

if ! command -v adb >/dev/null 2>&1; then
    echo "adb not found. Install it first: brew install android-platform-tools" >&2
    exit 1
fi

echo "==> Checking connected Android device..."
adb devices -l

echo "==> Downloading APK from ${BUILD_HOST}..."
mkdir -p "${REPO_DIR}/dist"
scp "${BUILD_HOST}:${REMOTE_APK}" "${LOCAL_APK}"

echo "==> Installing APK to device..."
adb install -r "${LOCAL_APK}"

if [ -n "${1:-}" ]; then
    CONF_DIR="$1"
    if [ ! -d "${CONF_DIR}" ]; then
        echo "Error: config dir not found: ${CONF_DIR}" >&2
        exit 1
    fi
    echo "==> Pushing config from ${CONF_DIR} to ${CONF_REMOTE}..."
    adb shell "mkdir -p ${CONF_REMOTE}"
    adb push "${CONF_DIR}/." "${CONF_REMOTE}/"
fi

echo "==> Launching ${PKG} (grant VPN permission on phone and tap Start GNB)..."
adb shell am start -n "${PKG}/.MainActivity"

echo "==> Streaming logcat (Ctrl+C to stop)..."
adb logcat -c
adb logcat -s GnbVpn:D GnbNative:D GnbDrv:D GnbAdbCtl:D
