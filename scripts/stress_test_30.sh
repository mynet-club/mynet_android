#!/usr/bin/env bash
# MyNet Android 30 轮连接/断开稳定性、耗时、DNS 恢复与资源回归压测脚本
# 特点：
# - 真实模拟点击 UI 按钮（通过 uiautomator 定位“一键连接”/“断开连接”按钮），同时覆盖 UI 反馈与 VPN 全链路
# - 不清除应用数据、不卸载应用、不关闭手机网络、不输出任何敏感凭证
# - 每轮使用不同域名验证断开后真实 DNS 恢复，避免缓存假阳性
# - 输出每轮明细与 AVG / P50 / P95 / MAX 统计，并对比测试前后 PID/Threads/PSS/NativeHeap/ANR/Crash

set -euo pipefail

ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
PKG="club.mynet.gnb"
ROUNDS="${1:-30}"
OUT_DIR="${2:-/Users/arthur/Devel/WorkSpaceAI/mynet-club/mynet_android/dist/stress_results}"
mkdir -p "$OUT_DIR"
TS="$(date +%Y%m%d_%H%M%S)"
CSV_FILE="$OUT_DIR/stress_${ROUNDS}r_${TS}.csv"
REPORT_FILE="$OUT_DIR/stress_${ROUNDS}r_${TS}.log"

DOMAINS=(
  "www.baidu.com" "www.qq.com" "www.taobao.com" "www.jd.com" "www.zhihu.com"
  "www.bilibili.com" "www.163.com" "www.sina.com.cn" "www.mi.com" "www.aliyun.com"
  "www.weibo.com" "www.douban.com" "www.sohu.com" "www.ifeng.com" "www.csdn.net"
  "www.cnblogs.com" "www.oschina.net" "www.gitee.com" "www.meituan.com" "www.ctrip.com"
  "www.12306.cn" "www.icbc.com.cn" "www.cmbchina.com" "www.huawei.com" "www.lenovo.com.cn"
  "www.oppo.com" "www.vivo.com.cn" "www.honor.com" "www.apple.com.cn" "www.bing.com"
)

now_ms() {
  python3 -c 'import time; print(int(time.time()*1000))'
}

dump_metrics() {
  local label="$1"
  local pid
  pid="$($ADB shell pidof "$PKG" 2>/dev/null | tr -d '\r' | awk '{print $1}')"
  if [ -z "$pid" ]; then
    echo "[$label] PID=NONE"
    return
  fi
  local threads vmrss fdsize pss native_heap dalvik_heap activities
  threads="$($ADB shell "grep '^Threads:' /proc/$pid/status" 2>/dev/null | awk '{print $2}' | tr -d '\r')"
  vmrss="$($ADB shell "grep '^VmRSS:' /proc/$pid/status" 2>/dev/null | awk '{print $2}' | tr -d '\r')"
  fdsize="$($ADB shell "grep '^FDSize:' /proc/$pid/status" 2>/dev/null | awk '{print $2}' | tr -d '\r')"
  local mem
  mem="$($ADB shell dumpsys meminfo "$pid" 2>/dev/null | tr -d '\r')"
  pss="$(echo "$mem" | awk '/TOTAL PSS:/ {print $3; exit}')"
  native_heap="$(echo "$mem" | awk '/Native Heap / {print $3; exit}')"
  dalvik_heap="$(echo "$mem" | awk '/Dalvik Heap / {print $3; exit}')"
  activities="$(echo "$mem" | awk '/Activities:/ {for(i=1;i<=NF;i++) if($i=="Activities:") print $(i+1); exit}')"
  echo "[$label] PID=$pid Threads=${threads:-?} FDSize=${fdsize:-?} VmRSS=${vmrss:-?}kB PSS=${pss:-?}kB NativeHeap=${native_heap:-?}kB DalvikHeap=${dalvik_heap:-?}kB Activities=${activities:-?}"
}

find_toggle_button_xy() {
  $ADB shell uiautomator dump /sdcard/mynet_ui.xml >/dev/null 2>&1 || return 1
  local xml
  xml="$($ADB shell cat /sdcard/mynet_ui.xml 2>/dev/null | tr -d '\r')"
  python3 - "$xml" <<'PY'
import re, sys
xml = sys.argv[1]
m = re.search(r'text="(?:一键连接|断开连接)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml)
if not m:
    sys.exit(1)
x = (int(m.group(1)) + int(m.group(3))) // 2
y = (int(m.group(2)) + int(m.group(4))) // 2
print(f"{x} {y}")
PY
}

check_vpn_cleared() {
  local conn
  conn="$($ADB shell dumpsys connectivity 2>/dev/null | tr -d '\r')"
  if echo "$conn" | grep -q "198.18.0.53"; then
    echo "LEAK_VDNS"
    return 1
  fi
  if echo "$conn" | grep -q "TRANSPORT_VPN.*CONNECTED"; then
    echo "LEAK_VPN"
    return 1
  fi
  echo "CLEAN"
  return 0
}

wait_for_log_line() {
  local pattern="$1"
  local timeout_ms="$2"
  local start_ms
  start_ms="$(now_ms)"
  while true; do
    local line
    line="$($ADB logcat -d -s GnbVpn:I GnbNative:I 2>/dev/null | grep -E "$pattern" | tail -n 1 | tr -d '\r' || true)"
    if [ -n "$line" ]; then
      echo "$line"
      return 0
    fi
    local elapsed=$(( $(now_ms) - start_ms ))
    if [ "$elapsed" -ge "$timeout_ms" ]; then
      return 1
    fi
    sleep 0.08
  done
}

echo "=== MyNet Android ${ROUNDS}-Round Stress & Regression Test ($TS) ===" | tee "$REPORT_FILE"
$ADB shell dumpsys package "$PKG" | grep -E "versionName|versionCode" | tr -d '\r' | tee -a "$REPORT_FILE"

# 唤醒屏幕并确保主界面在前台
$ADB shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
$ADB shell am start -n "$PKG/.MainActivity" >/dev/null 2>&1
sleep 1.5

# 确保初始为断开状态
if [ "$($ADB shell dumpsys connectivity 2>/dev/null | grep -c 'TRANSPORT_VPN' || true)" -gt 0 ]; then
  echo "Initial state is connected, disconnecting first..." | tee -a "$REPORT_FILE"
  if xy="$(find_toggle_button_xy)"; then
    $ADB shell input tap $xy
    sleep 2
  fi
fi

BTN_XY="$(find_toggle_button_xy || true)"
if [ -z "$BTN_XY" ]; then
  echo "ERROR: Could not locate connect/disconnect button on screen. Make sure screen is unlocked and MainActivity is visible." | tee -a "$REPORT_FILE"
  exit 1
fi
echo "Located toggle button at: ($BTN_XY)" | tee -a "$REPORT_FILE"

dump_metrics "BEFORE" | tee -a "$REPORT_FILE"
echo "round,connect_ms,tun_establish_ms,native_start_ms,tun_release_ms,net_recover_ms,stop_ms,dns_recover_ms,vpn_clean,domain,status" > "$CSV_FILE"

PASS=0
FAIL=0

for r in $(seq 1 "$ROUNDS"); do
  domain="${DOMAINS[$(( (r - 1) % ${#DOMAINS[@]} ))]}"
  $ADB logcat -c

  # 1. 点击连接
  t0="$(now_ms)"
  $ADB shell input tap $BTN_XY
  start_line="$(wait_for_log_line 'MyNet started:' 10000 || true)"
  if [ -z "$start_line" ]; then
    echo "Round $r: FAIL (connect timeout)" | tee -a "$REPORT_FILE"
    echo "$r,-1,-1,-1,-1,-1,-1,-1,ERR,$domain,CONNECT_TIMEOUT" >> "$CSV_FILE"
    FAIL=$((FAIL + 1))
    continue
  fi
  connect_ms="$(echo "$start_line" | sed -n 's/.*total=\([0-9]*\)ms.*/\1/p')"
  tun_est_ms="$(echo "$start_line" | sed -n 's/.*tun=\([0-9]*\)ms.*/\1/p')"
  nat_start_ms="$(echo "$start_line" | sed -n 's/.*native=\([0-9]*\)ms.*/\1/p')"
  [ -z "$connect_ms" ] && connect_ms=$(( $(now_ms) - t0 ))
  [ -z "$tun_est_ms" ] && tun_est_ms=0
  [ -z "$nat_start_ms" ] && nat_start_ms=0

  # 短暂稳定 0.8s 让控制面与 UI 完成同步
  sleep 0.8

  # 2. 点击断开
  $ADB logcat -c
  t_stop0="$(now_ms)"
  $ADB shell input tap $BTN_XY
  stop_line="$(wait_for_log_line 'finished stop id=' 10000 || true)"
  if [ -z "$stop_line" ]; then
    echo "Round $r: FAIL (stop timeout)" | tee -a "$REPORT_FILE"
    echo "$r,$connect_ms,$tun_est_ms,$nat_start_ms,-1,-1,-1,-1,ERR,$domain,STOP_TIMEOUT" >> "$CSV_FILE"
    FAIL=$((FAIL + 1))
    continue
  fi
  stop_ms="$(echo "$stop_line" | sed -n 's/.*in \([0-9]*\)ms.*/\1/p')"
  [ -z "$stop_ms" ] && stop_ms=$(( $(now_ms) - t_stop0 ))
  tun_rel_line="$($ADB logcat -d -s GnbNative:I 2>/dev/null | grep 'TUN released in' | tail -n 1 | tr -d '\r' || true)"
  tun_rel_ms="$(echo "$tun_rel_line" | sed -n 's/.*TUN released in \([0-9]*\)ms.*/\1/p')"
  [ -z "$tun_rel_ms" ] && tun_rel_ms=0

  # 3. 分别记录系统网络恢复耗时（虚拟 DNS 与 VPN 路由消失）和实际域名解析成功耗时
  vpn_clean="ERR"
  net_rec_ms=-1
  for net_try in 1 2 3 4 5 6 7 8 9 10; do
    vpn_clean="$(check_vpn_cleared || true)"
    if [ "$vpn_clean" = "CLEAN" ]; then
      net_rec_ms=$(( $(now_ms) - t_stop0 ))
      break
    fi
    sleep 0.05
  done

  dns_ok=0
  dns_ms=-1
  for attempt in 1 2 3 4 5 6 7 8 9 10; do
    if $ADB shell "ping -c 1 -W 1 $domain >/dev/null 2>&1" ; then
      dns_ms=$(( $(now_ms) - t_stop0 ))
      dns_ok=1
      break
    fi
    sleep 0.1
  done

  status="OK"
  if [ "$dns_ok" -ne 1 ] || [ "$vpn_clean" != "CLEAN" ]; then
    status="WARN_${vpn_clean}_DNS${dns_ok}"
    FAIL=$((FAIL + 1))
  else
    PASS=$((PASS + 1))
  fi

  printf "Round %02d: conn=%4dms (tun=%3dms nat=%3dms) | tunRel=%3dms | netRec=%4dms | stop=%4dms | dnsRec=%4dms (%s) | vpn=%s | %s\n" \
    "$r" "$connect_ms" "$tun_est_ms" "$nat_start_ms" "$tun_rel_ms" "$net_rec_ms" "$stop_ms" "$dns_ms" "$domain" "$vpn_clean" "$status" | tee -a "$REPORT_FILE"
  echo "$r,$connect_ms,$tun_est_ms,$nat_start_ms,$tun_rel_ms,$net_rec_ms,$stop_ms,$dns_ms,$vpn_clean,$domain,$status" >> "$CSV_FILE"

  sleep 0.4
done

dump_metrics "AFTER" | tee -a "$REPORT_FILE"

# 检查 logcat 中异常/ANR/崩溃
CRASH_CNT="$($ADB logcat -d 2>/dev/null | grep -E -c "FATAL EXCEPTION|ANR in $PKG|SIGSEGV|SIGABRT|JNI DETECTED ERROR" || true)"
CRASH_CNT="${CRASH_CNT:-0}"
echo "Crash/ANR/JNI-Error count in logcat: $CRASH_CNT" | tee -a "$REPORT_FILE"

# 统计 AVG / P50 / P95 / MAX
python3 - "$CSV_FILE" <<'PY' | tee -a "$REPORT_FILE"
import csv, math, sys
rows = []
with open(sys.argv[1]) as f:
    for r in csv.DictReader(f):
        rows.append(r)

def stats(col):
    vals = sorted(int(r[col]) for r in rows if int(r[col]) >= 0)
    if not vals:
        return "N/A"
    avg = sum(vals) / len(vals)
    p50 = vals[int(0.50 * (len(vals) - 1))]
    p95 = vals[min(len(vals) - 1, math.ceil(0.95 * len(vals)) - 1)]
    mx = vals[-1]
    mn = vals[0]
    return f"min={mn}ms avg={avg:.1f}ms p50={p50}ms p95={p95}ms max={mx}ms (n={len(vals)})"

print("\n=== SUMMARY ===")
for c in ["connect_ms", "tun_establish_ms", "native_start_ms", "tun_release_ms", "net_recover_ms", "stop_ms", "dns_recover_ms"]:
    print(f"  {c:18s}: {stats(c)}")
PY

echo "PASS=$PASS FAIL=$FAIL CSV=$CSV_FILE" | tee -a "$REPORT_FILE"
