#!/usr/bin/env bash
# Validate a specified installed build after the user has unlocked and connected it.
set -Eeuo pipefail
VERSION_CODE=${1:?Usage: handoff_mobile_test.sh VERSION_CODE [VERSION_NAME]}
VERSION_NAME=${2:-unspecified}
[[ "$VERSION_CODE" =~ ^[0-9]+$ ]] || { echo 'VERSION_CODE must be numeric' >&2; exit 2; }
PHONE=10.182.236.187
MAC=10.182.236.181
EXIT_VIP=10.182.236.188
PHYSICAL_TARGET=18.141.199.14
PACKAGE=club.mynet.gnb
EVIDENCE=$(mktemp -d "${TMPDIR:-/tmp}/mynet-${VERSION_CODE}-device.XXXXXXXX")
chmod 700 "$EVIDENCE"
printf '%s\n' "$EVIDENCE" >"${TMPDIR:-/tmp}/mynet-${VERSION_CODE}-device.latest"
WIFI_WAS_ON=0
SCREEN_WAS_AWAKE=0
CAPTURE_PIDS=()
finish() {
  if [[ $WIFI_WAS_ON == 1 ]]; then adb -d shell svc wifi enable >/dev/null 2>&1 || true; fi
  if [[ $SCREEN_WAS_AWAKE == 1 ]] && adb -d shell dumpsys power | grep -Eq 'mWakefulness=(Asleep|Dozing)'; then
    adb -d shell input keyevent 224 >/dev/null 2>&1 || true
  fi
  for pid in "${CAPTURE_PIDS[@]}"; do sudo -n kill -INT "$pid" >/dev/null 2>&1 || true; wait "$pid" 2>/dev/null || true; done
}
trap finish EXIT INT TERM

adb -d get-state | grep -qx device
adb -d shell cmd wifi status | grep -q 'Wifi is enabled' && WIFI_WAS_ON=1
adb -d shell dumpsys power | grep -q 'mWakefulness=Awake' && SCREEN_WAS_AWAKE=1
[[ $WIFI_WAS_ON == 1 && $SCREEN_WAS_AWAKE == 1 ]] || { echo 'BLOCKED: device must be awake with Wi-Fi enabled' >&2; exit 1; }
adb -d shell dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | grep -F "$PACKAGE" >"$EVIDENCE/focus.log" || {
  echo 'BLOCKED: MyNet must be foreground. No UI action was attempted.' >&2; exit 1;
}
adb -d shell dumpsys package "$PACKAGE" | grep -E 'versionName=|versionCode=' >"$EVIDENCE/version.log"
grep -q "versionCode=$VERSION_CODE " "$EVIDENCE/version.log" || { echo "BLOCKED: device is not running versionCode $VERSION_CODE" >&2; exit 1; }
adb -d shell pidof "$PACKAGE" >"$EVIDENCE/pid.before"
adb -d shell ip -4 addr show tun0 >"$EVIDENCE/tun.before" 2>&1 || true
grep -F "inet $PHONE/" "$EVIDENCE/tun.before" >/dev/null || {
  echo 'BLOCKED: VPN is not connected. Connect in MyNet and rerun. No network or screen change made.' >&2; exit 1;
}

ports=$(sudo -n lsof -nP -a -c gnb -iUDP | awk 'NR>1 {print $9}' | sed -E 's/.*:([0-9]+)$/\1/' | grep -E '^[0-9]+$' | sort -un)
[[ -n "$ports" ]] || { echo 'BLOCKED: no GNB UDP ports discovered' >&2; exit 1; }
udp_filter='udp and ('
while IFS= read -r port; do udp_filter+="port $port or "; done <<<"$ports"
udp_filter=${udp_filter% or }
udp_filter+=') and (udp[4:2] = 152 or udp[4:2] = 120)'
for iface in en0 en13; do
  sudo -n tcpdump -i "$iface" -nn -tt -q "$udp_filter" >"$EVIDENCE/outer.$iface.raw" 2>&1 &
  sudo_pid=$!
  tcp_pid=''
  for _ in {1..20}; do
    tcp_pid=$(sudo -n pgrep -P "$sudo_pid" -x tcpdump 2>/dev/null | head -1 || true)
    if [[ -z "$tcp_pid" ]]; then
      mid_pid=$(sudo -n pgrep -P "$sudo_pid" 2>/dev/null | head -1 || true)
      [[ -n "$mid_pid" ]] && tcp_pid=$(sudo -n pgrep -P "$mid_pid" -x tcpdump 2>/dev/null | head -1 || true)
    fi
    [[ -n "$tcp_pid" ]] && break
    comm=$(ps -p "$sudo_pid" -o comm= 2>/dev/null || true)
    [[ "$comm" == *tcpdump* ]] && { tcp_pid=$sudo_pid; break; }
    sleep 0.1
  done
  [[ -n "$tcp_pid" ]] || { echo 'BLOCKED: tcpdump child PID not found' >&2; exit 1; }
  CAPTURE_PIDS+=("$tcp_pid")
done

is_default() {
  local kind=$1 id
  id=$(adb -d shell dumpsys connectivity | sed -n 's/.*Active default network: *//p' | head -1 | tr -d '\r')
  adb -d shell dumpsys connectivity | awk -v id="$id" -v kind="$kind" 'index($0,"network{" id "}") && index($0,"ni{" kind) {ok=1} END {exit !ok}'
}
wait_default() {
  local kind=$1
  for _ in {1..45}; do is_default "$kind" && return 0; sleep 1; done
  return 1
}
record_state() {
  local label=$1 duration=$2 n=0 power
  while (( n < duration )); do
    printf '%s ' "$(date -u '+%Y-%m-%dT%H:%M:%SZ')" >>"$EVIDENCE/$label.state"
    adb -d shell 'dumpsys connectivity | grep "Active default network"; ip -4 route show default; ip -4 addr show dev wwan1 | grep "inet "' \
      2>/dev/null | tr '\r' ' ' | tr '\n' ' ' >>"$EVIDENCE/$label.state" || true
    power=$(adb -d shell dumpsys power | grep -m1 -E 'mWakefulness=' | tr -d '\r' | tr ' ' '_')
    printf ' %s\n' "$power" >>"$EVIDENCE/$label.state"
    sleep 1
    n=$((n+1))
  done
}
probe() {
  local label=$1 duration=$2
  adb -d shell ping -I tun0 -i 1 -W 1 -c "$duration" "$MAC" >"$EVIDENCE/$label.phone_to_mac" 2>&1 & local a=$!
  adb -d shell ping -I tun0 -i 1 -W 1 -c "$duration" "$EXIT_VIP" >"$EVIDENCE/$label.phone_to_exit" 2>&1 & local b=$!
  ping -S "$MAC" -i 1 -W 900 -c "$duration" "$PHONE" >"$EVIDENCE/$label.mac_to_phone" 2>&1 & local c=$!
  if [[ $label == *lte* ]]; then adb -d shell ping -I wwan1 -i 1 -W 1 -c "$duration" "$PHYSICAL_TARGET" >"$EVIDENCE/$label.physical" 2>&1 & local d=$!; fi
  record_state "$label" "$duration"
  wait "$a" || true; wait "$b" || true; wait "$c" || true
  [[ $label != *lte* ]] || wait "$d" || true
}
run_pair() {
  local label=$1
  adb -d shell svc wifi disable
  wait_default MOBILE
  probe "$label.lte" 45
  adb -d shell svc wifi enable
  wait_default WIFI
  probe "$label.wifi" 45
}

# Confirm all three directions emit the expected ten probes before switching.
probe baseline 10
for f in "$EVIDENCE"/baseline.{phone_to_mac,phone_to_exit,mac_to_phone}; do
  grep -q '10 packets transmitted' "$f" || { echo 'BLOCKED: incomplete baseline probe' >&2; exit 1; }
done
run_pair bright
adb -d shell pidof "$PACKAGE" >"$EVIDENCE/pid.after-bright"
adb -d shell ip -4 addr show tun0 >"$EVIDENCE/tun.after-bright" 2>&1
grep -F "inet $PHONE/" "$EVIDENCE/tun.after-bright" >/dev/null || { echo 'FAIL: tun0 missing before screen-off phase' >&2; exit 1; }

adb -d shell input keyevent 223
for _ in {1..10}; do adb -d shell dumpsys power | grep -Eq 'mWakefulness=(Asleep|Dozing)' && break; sleep 1; done
adb -d shell dumpsys power | grep -E 'mWakefulness=' >"$EVIDENCE/screen.off"
grep -Eq 'mWakefulness=(Asleep|Dozing)' "$EVIDENCE/screen.off" || { echo 'FAIL: screen-off was not confirmed' >&2; exit 1; }
run_pair screenoff
for _ in {1..50}; do
  default=$(adb -d shell dumpsys connectivity | grep 'Active default network' | head -1 | tr -d '\r' | tr ' ' '_')
  power=$(adb -d shell dumpsys power | grep -m1 -E 'mWakefulness=' | tr -d '\r' | tr ' ' '_')
  printf '%s %s %s\n' "$(date -u '+%Y-%m-%dT%H:%M:%SZ')" "$default" "$power" >>"$EVIDENCE/idle100.state"
  sleep 2
done
probe idle100 10
adb -d shell pidof "$PACKAGE" >"$EVIDENCE/pid.after"
adb -d shell ip -4 addr show tun0 >"$EVIDENCE/tun.after" 2>&1 || true
adb -d shell dumpsys power | grep -E 'mWakefulness=' >"$EVIDENCE/screen.after"
adb -d logcat -d -s GnbPath:D GnbNative:D GnbVpn:D GnbDrv:D GnbAdbCtl:D >"$EVIDENCE/logcat.filtered" 2>&1
for pid in "${CAPTURE_PIDS[@]}"; do sudo -n kill -INT "$pid" 2>/dev/null || true; wait "$pid" 2>/dev/null || true; done
CAPTURE_PIDS=()
for iface in en0 en13; do
  local_addr=$(ifconfig "$iface" | awk '/inet / {print $2; exit}')
  awk -v local="$local_addr" '/IP / && (/(length (112|144))/ || /UDP (112|144)/ || /udp (112|144)/) {ts=$1;src=$3;dst=$5;sub(/:$/, "", dst);len=$NF;if(len !~ /^(112|144)$/){for(i=1;i<=NF;i++)if($i=="length"){len=$(i+1);gsub(",","",len);break}};if(index(src,local ".")==1)dir="out";else if(index(dst,local ".")==1)dir="in";else dir="other";if(!(src in id))id[src]="E" ++n;if(!(dst in id))id[dst]="E" ++n;printf "%s %s %s>%s len=%s\n",ts,dir,id[src],id[dst],len}' \
    "$EVIDENCE/outer.$iface.raw" >"$EVIDENCE/outer.$iface"
  rm -f "$EVIDENCE/outer.$iface.raw"
done

adb -d shell svc wifi enable
wait_default WIFI || true
adb -d shell input keyevent 224
WIFI_WAS_ON=0
{
  echo "evidence=$EVIDENCE"
  echo "expected_version=$VERSION_NAME ($VERSION_CODE)"
  echo "version=$(tr '\n' ' ' <"$EVIDENCE/version.log")"
  for stage in baseline bright.lte bright.wifi screenoff.lte screenoff.wifi idle100; do
    for direction in phone_to_mac phone_to_exit mac_to_phone physical; do
      f="$EVIDENCE/$stage.$direction"
      [[ -f $f ]] || continue
      awk -v name="$stage.$direction" '
        /icmp_seq=/ {s=$0; sub(/^.*icmp_seq=/,"",s); sub(/[^0-9].*$/,"",s); if (!(s in seen)) {seen[s]=1; seq=(seq=="" ? s : seq "," s)}}
        /packets transmitted/ {printf "%s tx=%s rx=%s seq=[%s]\n",name,$1,$4,seq}' "$f"
    done
  done
  for stage in bright.lte bright.wifi screenoff.lte screenoff.wifi idle100; do
    f="$EVIDENCE/$stage.state"
    [[ -f $f ]] || continue
    awk -v stage="$stage" '{for(i=1;i<=NF;i++){if($i~/mWakefulness=Awake/)awake++; if($i~/mWakefulness=Dozing/)dozing++; if($i~/mWakefulness=Asleep/)asleep++}} END{printf "%s power_samples awake=%d dozing=%d asleep=%d\n",stage,awake+0,dozing+0,asleep+0}' "$f"
  done
  echo "pid_before=$(cat "$EVIDENCE/pid.before") pid_after=$(cat "$EVIDENCE/pid.after")"
  echo "outer_en0=$(wc -l <"$EVIDENCE/outer.en0") outer_en13=$(wc -l <"$EVIDENCE/outer.en13")"
} | tee "$EVIDENCE/index.txt"
