#!/bin/sh
# Local Gradle/CMake builds use the same immutable input as sync_gnb.sh.
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
rev=$(cat "$root/gnb.revision")
printf '%s\n' "$rev" | grep -Eq '^[0-9a-f]{40}$' || exit 1
cache="$root/gnb_android/.gradle/mynet-gnb"
dest="$cache/$rev"
if [ ! -f "$dest/mynet/CMakeLists.txt" ]; then
    mkdir -p "$cache"
    tmp=$(mktemp -d "$cache/tmp.XXXXXXXX")
    trap 'rm -r "$tmp"' EXIT
    for repo in "$root/../mynet_gnb_integration" "$root/../mynet_gnb"; do
        if git -C "$repo" cat-file -e "$rev^{commit}" 2>/dev/null; then
            git -C "$repo" archive -o "$tmp/src.tar" "$rev" src libs mynet version
            mkdir "$tmp/source"
            tar xf "$tmp/src.tar" -C "$tmp/source"
            if [ ! -d "$dest" ]; then mv "$tmp/source" "$dest"; fi
            break
        fi
    done
fi
test -f "$dest/mynet/CMakeLists.txt" || { echo "Missing pinned GNB $rev" >&2; exit 1; }
printf '%s\n' "$dest"
