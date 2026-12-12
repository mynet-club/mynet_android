#!/bin/sh
# setup_release_signing.sh — 在发版机准备 Android release 签名材料（只跑一次）
#
#   sudo sh scripts/setup_release_signing.sh            # 首次生成
#   sudo sh scripts/setup_release_signing.sh --show     # 只打印现状与指纹
#   sudo sh scripts/setup_release_signing.sh --force    # 覆盖重建（换钥！老用户无法覆盖升级）
#
# 产物（默认 /opt/mynet-club/secrets/android，600，不进任何 git 仓）：
#   mynet-release.jks        签名密钥库（backup 到密码库，丢了就永远无法更新已发版 App）
#   keystore.properties      storeFile / storePassword / keyAlias / keyPassword
set -eu

SECRETS_DIR="${SECRETS_DIR:-/opt/mynet-club/secrets/android}"
KEYSTORE="$SECRETS_DIR/mynet-release.jks"
PROPS="$SECRETS_DIR/keystore.properties"
ALIAS="${KEY_ALIAS:-mynet}"
DNAME="${KEY_DNAME:-CN=MyNet, OU=MyNet, O=MyNet, L=Beijing, ST=Beijing, C=CN}"

MODE=init
case "${1:-}" in
  --show) MODE=show ;;
  --force) MODE=force ;;
  "") MODE=init ;;
  *) echo "用法: sh scripts/setup_release_signing.sh [--show|--force]" >&2; exit 2 ;;
esac

show() {
  echo "▸ 密钥库: $KEYSTORE"
  echo "▸ 属性:   $PROPS"
  [ -f "$PROPS" ] && grep -E '^(storeFile|keyAlias)=' "$PROPS" | sed 's/^/    /'
  PASS=$(sed -n 's/^storePassword=//p' "$PROPS" 2>/dev/null || true)
  [ -n "${PASS:-}" ] && keytool -list -v -keystore "$KEYSTORE" -storepass "$PASS" 2>/dev/null \
    | grep -E "Alias name|Valid from|SHA256:" | sed 's/^ */    /' || true
}

if [ "$MODE" = show ]; then
  [ -f "$KEYSTORE" ] || { echo "✗ 还没有签名材料，先跑一次不带参数的本脚本" >&2; exit 1; }
  show
  exit 0
fi

mkdir -p "$SECRETS_DIR"
chmod 700 "$SECRETS_DIR"

if [ -f "$KEYSTORE" ] && [ "$MODE" != force ]; then
  echo "▸ 已存在，不重建（要换钥请显式 --force，但那会让已发版用户无法覆盖升级）"
  show
  exit 0
fi

PASS="${KEY_PASSWORD:-$(openssl rand -base64 32 | tr -dc 'A-Za-z0-9' | cut -c1-28)}"

echo "▸ 生成 RSA-4096 签名密钥（alias=${ALIAS}，有效期 10000 天）"
keytool -genkeypair \
  -keystore "$KEYSTORE" -alias "$ALIAS" \
  -keyalg RSA -keysize 4096 -validity 10000 \
  -storepass "$PASS" -keypass "$PASS" \
  -dname "$DNAME" >/dev/null

cat > "$PROPS" <<PROPS_EOF
# MyNet Android release signing —— 密钥材料，勿提交任何仓库
storeFile=$KEYSTORE
storePassword=$PASS
keyAlias=$ALIAS
keyPassword=$PASS
PROPS_EOF

chmod 600 "$KEYSTORE" "$PROPS"

echo "✓ 签名材料已就绪"
show
cat <<'TIP'

⚠️ 立刻把 mynet-release.jks + keystore.properties 备份到密码库/离线介质：
   丢了它 = 已发布版本永远无法再更新（Android 只认同一把签名钥）。
   App 的 applicationId 是 club.mynet.gnb；换钥后必须卸载重装，且老用户数据全丢。
TIP
