#!/usr/bin/env bash
# macOS + adb over USB. Temporarily uses cellular data. Does not change VPN config.
# Usage: bash scripts/handoff_test.sh PHONE_VIP MAC_VIP EXIT_VIP [seconds]
set -euo pipefail
[[ $# -ge 3 && $# -le 4 ]] || { echo 'Expected PHONE_VIP MAC_VIP EXIT_VIP [seconds]' >&2; exit 2; }
phone=$1 mac=$2 gateway=$3 seconds=${4:-36}
for ip in "$phone" "$mac" "$gateway"; do
    [[ "$ip" =~ ^10\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}$ ]] || exit 2
done
[[ "$seconds" =~ ^[1-9][0-9]$ ]] || exit 2
adb -d shell cmd wifi status | grep 'Wifi is enabled' >/dev/null
adb -d shell ip -4 addr show tun0 | grep -F "inet $phone/"
ifconfig | grep -F "inet $mac "
adb -d shell dumpsys connectivity | grep 'ni{MOBILE' | grep INTERNET | grep VALIDATED >/dev/null || {
    echo 'No validated mobile Internet bearer' >&2
    exit 1
}
dir=$(mktemp -d "${TMPDIR:-/tmp}/mynet-handoff.XXXXXX")
echo "$dir"
trap 'adb -d shell svc wifi enable' EXIT
trap 'exit 130' INT TERM
for stage in disable enable; do
    date +%s >"$dir/$stage.start"
    adb -d shell svc wifi "$stage"
    adb -d shell ping -I tun0 -W 1 -c "$seconds" "$mac" >"$dir/$stage.mac" &
    a=$!
    adb -d shell ping -I tun0 -W 1 -c "$seconds" "$gateway" >"$dir/$stage.exit" &
    b=$!
    ping -S "$mac" -W 900 -c "$seconds" "$phone" >"$dir/$stage.phone" &
    c=$!
    for ((i=0; i<seconds; i+=2)); do
        echo "$(date +%s) $(adb -d shell dumpsys connectivity | grep 'Active default network')" >>"$dir/$stage.path"
        sleep 2
    done
    for pid in "$a" "$b" "$c"; do wait "$pid" || true; done
    for file in "$dir/$stage".{mac,exit,phone}; do
        # macOS starts at zero, Android starts at one.
        awk -v total="$seconds" -v name="${file##*/}" '
            /bytes from/ {
                split($0, parts, "icmp_seq=")
                seq = parts[2]+0 - (name ~ /phone$/ ? 0 : 1)
                if (!(seq in seen)) { seen[seq]=1; count++ }
            }
            /packets transmitted/ { sent=$1 }
            END {
                if (sent != total) { print name, "incomplete"; exit 1 }
                for (i=total-1; i>=0 && i in seen; i--) {}
                print name, count+0 "/" total, "continuous_from_s", (i==total-1 ? "none" : i+1)
            }' "$file"
    done
done
