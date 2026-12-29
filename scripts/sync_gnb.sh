#!/bin/sh
# Sync only the Android build dependency. Never modify the host's shared GNB checkout.
set -eu
host=${1:?build host}
remote=${2:?remote Android directory}
gnb=$(cd "${MYNET_GNB_ROOT:-$(dirname "$0")/../../mynet_gnb_main}" && pwd)
test -f "$gnb/mynet/CMakeLists.txt"
test -f "$gnb/mynet/platform/android/CMakeLists.txt"
expected=$(cat "$(dirname "$0")/../gnb.revision")
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
git -C "$gnb" cat-file -e "$expected^{commit}"
git -C "$gnb" archive -o "$tmp/src.tar" "$expected" src libs mynet version
tar xf "$tmp/src.tar" -C "$tmp"
echo "GNB source $expected"
rsync -az --delete "$tmp/src" "$tmp/libs" "$tmp/mynet" "$tmp/version" "$host:$remote/.gnb-source/"
