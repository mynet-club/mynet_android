#!/bin/sh
# Sync only the Android build dependency. Never modify the host's shared GNB checkout.
set -eu
host=${1:?build host}
remote=${2:?remote Android directory}
gnb=$(cd "$(dirname "$0")/../../mynet_gnb" && pwd)
test -f "$gnb/mynet/CMakeLists.txt"
test -f "$gnb/mynet/platform/android/CMakeLists.txt"
actual=$(git -C "$gnb" rev-parse HEAD)
expected=$(cat "$(dirname "$0")/../gnb.revision")
echo "GNB source $actual"
if [ "$actual" != "$expected" ] || [ -n "$(git -C "$gnb" status --porcelain -- src libs mynet)" ]; then
    echo "GNB 工作区与已验证基线 $expected 有差异，本次同步工作区源码" >&2
fi
rsync -az --delete --exclude '*.o' --exclude '.DS_Store' \
    "$gnb/src" "$gnb/libs" "$gnb/mynet" "$host:$remote/.gnb-source/"
