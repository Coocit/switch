#!/usr/bin/env bash
# NetOps 中心管理端离线安装脚本（Rocky 8.7 / RHEL 8 系，需 root）。
#
# 在解压后的离线包目录内执行（离线包内含 platform.jar、web/、scripts/、systemd/、config/）：
#   sudo ./scripts/install-center.sh
#   sudo ./scripts/install-center.sh --port 8080 --open-firewall
#
# 完成的工作：
#   1. 创建系统用户 netops 与目录 /opt/netops（程序）、/etc/netops（配置）、/var/lib/netops（数据）
#   2. 复制 platform.jar 与前端静态资源 web/ 到 /opt/netops
#   3. 生成 /etc/netops/netops.env（随机 KEK、JWT 密钥、初始管理员密码；权限 600）
#   4. 安装 systemd 单元 netops-platform.service，设置开机自启并启动
#   5. 等待 /api/v1/health 返回 db=up 并打印验证结果
#
# 说明：起步版本使用内置 SQLite（数据目录内 netops.db），无需单独安装数据库。
set -euo pipefail

BUNDLE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PREFIX="/opt/netops"
DATA_DIR="/var/lib/netops"
CONFIG_DIR="/etc/netops"
USER_NAME="netops"
PORT="8080"
OPEN_FIREWALL=0
NO_START=0
NO_SYSTEMD=0

usage() {
  sed -n '2,17p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --bundle-dir) BUNDLE_DIR="$(cd "${2:?}" && pwd)"; shift 2 ;;
    --prefix) PREFIX="${2:?}"; shift 2 ;;
    --data-dir) DATA_DIR="${2:?}"; shift 2 ;;
    --config-dir) CONFIG_DIR="${2:?}"; shift 2 ;;
    --user) USER_NAME="${2:?}"; shift 2 ;;
    --port) PORT="${2:?}"; shift 2 ;;
    --open-firewall) OPEN_FIREWALL=1; shift ;;
    --no-start) NO_START=1; shift ;;
    --no-systemd) NO_SYSTEMD=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "未知参数：$1（--help 查看用法）" >&2; exit 2 ;;
  esac
done

log() { printf '[install-center] %s\n' "$*"; }
die() { printf '[install-center] 错误：%s\n' "$*" >&2; exit 1; }

[[ "$(id -u)" == "0" ]] || die "请使用 root 执行（sudo ./scripts/install-center.sh）"

# ---------- 0. 环境检查 ----------
JAVA_BIN="$(command -v java || true)"
[[ -n "$JAVA_BIN" ]] || die "未找到 java，请先安装 OpenJDK 21（如 dnf install java-21-openjdk-headless）"
JAVA_MAJOR="$("$JAVA_BIN" -version 2>&1 | awk -F'"' '/version/ {print $2}' | awk -F. '{print $1}')"
[[ "${JAVA_MAJOR:-0}" -ge 21 ]] || die "需要 Java 21 及以上，当前为：$("$JAVA_BIN" -version 2>&1 | head -1)"
JAVA_REAL="$(readlink -f "$JAVA_BIN")"

JAR_SRC=""
for f in "$BUNDLE_DIR"/platform.jar "$BUNDLE_DIR"/platform-*.jar; do
  [[ -f "$f" ]] || continue
  [[ "$f" == *.original ]] && continue
  JAR_SRC="$f"
  break
done
[[ -n "$JAR_SRC" ]] || die "离线包内未找到 platform.jar（目录：$BUNDLE_DIR）"

# ---------- 1. 用户与目录 ----------
if ! id -u "$USER_NAME" >/dev/null 2>&1; then
  log "创建系统用户 $USER_NAME"
  useradd --system --home-dir "$DATA_DIR" --shell /sbin/nologin --comment "NetOps Platform" "$USER_NAME"
fi
install -d -m 0755 -o root -g root "$PREFIX"
install -d -m 0750 -o "$USER_NAME" -g "$USER_NAME" "$DATA_DIR"
install -d -m 0750 -o root -g "$USER_NAME" "$CONFIG_DIR"

# ---------- 2. 程序文件 ----------
log "安装中心程序到 $PREFIX/platform.jar"
install -m 0644 -o root -g root "$JAR_SRC" "$PREFIX/platform.jar"
WEB_DIR_VALUE=""
if [[ -f "$BUNDLE_DIR/web/index.html" ]]; then
  log "安装 Web 前端静态资源到 $PREFIX/web"
  rm -rf "$PREFIX/web"
  cp -r "$BUNDLE_DIR/web" "$PREFIX/web"
  chown -R root:root "$PREFIX/web"
  chmod -R a+rX,go-w "$PREFIX/web"
  WEB_DIR_VALUE="$PREFIX/web"
else
  log "离线包内未包含 web/ 目录，本次仅安装 API（不托管前端）"
fi
if [[ -f "$BUNDLE_DIR/README.md" ]]; then
  install -m 0644 "$BUNDLE_DIR/README.md" "$PREFIX/README.md"
fi

# ---------- 3. 配置与密钥 ----------
ENV_FILE="$CONFIG_DIR/netops.env"
rand32() {
  if command -v openssl >/dev/null 2>&1; then
    openssl rand -base64 32
  else
    head -c 32 /dev/urandom | base64
  fi
}
ADMIN_PASSWORD=""
if [[ -f "$ENV_FILE" ]]; then
  log "保留已有配置 $ENV_FILE"
else
  ADMIN_PASSWORD="Nop@$(rand32 | tr -dc 'A-Za-z0-9' | cut -c1-16)"
  log "生成配置与密钥：$ENV_FILE（权限 600）"
  umask 077
  cat > "$ENV_FILE" <<EOF
# NetOps 中心平台环境变量（由 install-center.sh 生成；权限 600，属主 root:$USER_NAME）
NETOPS_PORT=$PORT
NETOPS_DATA_DIR=$DATA_DIR
NETOPS_WEB_DIR=$WEB_DIR_VALUE
NETOPS_KEK=$(rand32)
NETOPS_JWT_SECRET=$(rand32)
NETOPS_ADMIN_PASSWORD=$ADMIN_PASSWORD
NETOPS_TUNNEL_CA_FILE=
NETOPS_TUNNEL_INSECURE_SKIP_VERIFY=false
EOF
  umask 022
  chown root:"$USER_NAME" "$ENV_FILE"
  chmod 0600 "$ENV_FILE"
fi

if [[ ! -f "$CONFIG_DIR/application.yml" ]]; then
  cat > "$CONFIG_DIR/application.yml" <<'EOF'
# NetOps 中心平台附加配置（覆盖 jar 内 application.yml 的同名项；凭据请放在 netops.env）
logging:
  file:
    name: /var/lib/netops/logs/netops-platform.log
  logback:
    rollingpolicy:
      max-file-size: 50MB
      max-history: 14
EOF
  chown root:"$USER_NAME" "$CONFIG_DIR/application.yml"
  chmod 0640 "$CONFIG_DIR/application.yml"
fi
install -d -m 0750 -o "$USER_NAME" -g "$USER_NAME" "$DATA_DIR/logs"

# ---------- 4. systemd 单元 ----------
if [[ "$NO_SYSTEMD" == 0 ]]; then
  command -v systemctl >/dev/null 2>&1 || die "未找到 systemctl（非 systemd 环境可加 --no-systemd 跳过服务安装）"
  UNIT_SRC="$BUNDLE_DIR/systemd/netops-platform.service"
  [[ -f "$UNIT_SRC" ]] || die "离线包内缺少 systemd/netops-platform.service"
  UNIT_DST="/etc/systemd/system/netops-platform.service"
  log "写入 $UNIT_DST"
  sed -e "s#@USER@#$USER_NAME#g" \
      -e "s#@PREFIX@#$PREFIX#g" \
      -e "s#@DATA_DIR@#$DATA_DIR#g" \
      -e "s#@CONFIG_DIR@#$CONFIG_DIR#g" \
      -e "s#@JAVA@#$JAVA_REAL#g" \
      "$UNIT_SRC" > "$UNIT_DST"
  chmod 0644 "$UNIT_DST"
  systemctl daemon-reload
  systemctl enable netops-platform >/dev/null 2>&1 || true
else
  log "跳过 systemd 单元安装（--no-systemd）"
fi

# SELinux 上下文与防火墙（按需）
if command -v restorecon >/dev/null 2>&1; then
  restorecon -R "$PREFIX" "$CONFIG_DIR" >/dev/null 2>&1 || true
fi
if [[ "$OPEN_FIREWALL" == 1 ]] && command -v firewall-cmd >/dev/null 2>&1 && firewall-cmd --state >/dev/null 2>&1; then
  log "firewalld 放行 ${PORT}/tcp"
  firewall-cmd --permanent --add-port="${PORT}/tcp" >/dev/null
  firewall-cmd --reload >/dev/null
fi

# ---------- 5. 启动与验证 ----------
if [[ "$NO_SYSTEMD" == 0 && "$NO_START" == 0 ]]; then
  log "启动服务 netops-platform"
  systemctl restart netops-platform
  ok=0
  for _ in $(seq 1 60); do
    if command -v curl >/dev/null 2>&1; then
      body="$(curl -fsS "http://127.0.0.1:${PORT}/api/v1/health" 2>/dev/null || true)"
      if printf '%s' "$body" | grep -q '"db":"up"'; then
        ok=1
        log "健康检查通过：$body"
        break
      fi
    fi
    sleep 1
  done
  if [[ "$ok" != 1 ]]; then
    log "警告：60 秒内健康检查未通过，请查看：journalctl -u netops-platform -n 100 --no-pager"
  fi
fi

echo
echo "================ 安装完成 ================"
echo "  程序目录：$PREFIX"
echo "  配置目录：$CONFIG_DIR（netops.env 权限 600）"
echo "  数据目录：$DATA_DIR"
echo "  访问地址：http://<中心地址>:${PORT}/"
if [[ -n "$ADMIN_PASSWORD" ]]; then
  echo "  初始管理员账号：admin"
  echo "  初始管理员密码：$ADMIN_PASSWORD   （仅本次显示，请立即保存；首次登录后请修改）"
else
  echo "  管理员密码沿用已有配置（见 $ENV_FILE 中的 NETOPS_ADMIN_PASSWORD）"
fi
echo "  常用命令：systemctl status netops-platform / journalctl -u netops-platform -f"
echo "=========================================="
