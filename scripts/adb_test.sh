#!/usr/bin/env bash
set -euo pipefail

PKG="club.mynet.gnb"
CONF_REMOTE="/sdcard/Android/data/${PKG}/files/conf"

usage() {
    cat <<EOF
Usage: $0 <command> [args]
Commands:
  push <local_conf_dir>   Push node.conf / route.conf / address.conf / security/ to device
  start                   Start GNB VPN via broadcast (after first-time UI VPN grant)
  stop                    Stop GNB VPN via broadcast
  status                  Print GNB runtime status from logcat
  logs                    Tail GnbVpn / GnbNative / GnbDrv logcat
EOF
}

cmd="${1:-}"
case "$cmd" in
    push)
        local_dir="${2:-}"
        if [ -z "$local_dir" ] || [ ! -d "$local_dir" ]; then
            echo "Error: provide a valid local config directory" >&2
            exit 1
        fi
        adb shell "mkdir -p ${CONF_REMOTE}"
        adb push "${local_dir}/." "${CONF_REMOTE}/"
        echo "Pushed config to ${CONF_REMOTE}"
        ;;
    start)
        adb shell am broadcast -a "${PKG}.ACTION_START" -n "${PKG}/.AdbControlReceiver"
        ;;
    stop)
        adb shell am broadcast -a "${PKG}.ACTION_STOP" -n "${PKG}/.AdbControlReceiver"
        ;;
    status)
        adb shell am broadcast -a "${PKG}.ACTION_STATUS" -n "${PKG}/.AdbControlReceiver"
        sleep 0.5
        adb logcat -d -s GnbAdbCtl:I | tail -n 5
        ;;
    logs)
        adb logcat -s GnbVpn:D GnbNative:D GnbDrv:D GnbAdbCtl:D
        ;;
    *)
        usage
        exit 1
        ;;
esac
