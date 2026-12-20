#!/usr/bin/env bash
# 一条命令启动 NetOps 中心平台：后端 API（platform-api）+ Web 前端（web/dist）同端口托管。
#
# 用法（Git Bash / WSL / Linux / macOS 均可）：
#   ./deploy/start-center.sh                 # 首次自动构建前端与中心 jar，然后启动
#   ./deploy/start-center.sh --port 8080     # 指定端口（也可用环境变量 NETOPS_PORT）
#   ./deploy/start-center.sh --rebuild       # 强制重新构建前端与后端
#   ./deploy/start-center.sh --no-build      # 只启动，不检查/构建产物
#
# 环境变量：
#   NETOPS_PORT          监听端口，默认 8080
#   NETOPS_DATA_DIR      数据目录（SQLite、密钥文件），默认 <仓库根>/data
#   NETOPS_ADMIN_PASSWORD 初始管理员密码；未设置时首次建库生成随机密码并写入 <数据目录>/admin-initial-password.txt
#   NETOPS_KEK / NETOPS_JWT_SECRET  生产环境应注入的密钥；未设置时为开发模式自动生成到数据目录
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PORT="${NETOPS_PORT:-8080}"
DATA_DIR="${NETOPS_DATA_DIR:-$ROOT/data}"
WEB_DIR="$ROOT/web/dist"
FORCE_WEB=0
FORCE_JAR=0
NO_BUILD=0

usage() {
  sed -n '2,15p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --port) PORT="${2:?--port 需要参数}"; shift 2 ;;
    --data-dir) DATA_DIR="${2:?--data-dir 需要参数}"; shift 2 ;;
    --rebuild) FORCE_WEB=1; FORCE_JAR=1; shift ;;
    --rebuild-web) FORCE_WEB=1; shift ;;
    --rebuild-platform) FORCE_JAR=1; shift ;;
    --no-build) NO_BUILD=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "未知参数：$1（--help 查看用法）" >&2; exit 2 ;;
  esac
done

log() { printf '[start-center] %s\n' "$*"; }
die() { printf '[start-center] 错误：%s\n' "$*" >&2; exit 1; }

command -v java >/dev/null 2>&1 || die "未找到 java，请先安装 JDK/JRE 21 并加入 PATH"

# ---------- 1. 前端构建产物 ----------
need_web() {
  [[ "$FORCE_WEB" == 1 ]] && return 0
  [[ -f "$WEB_DIR/index.html" ]] || return 0
  # 源码或配置比构建产物新时重新构建
  if [[ -n "$(find "$ROOT/web/src" "$ROOT/web/index.html" "$ROOT/web/package.json" "$ROOT/web/vite.config.ts" \
        -newer "$WEB_DIR/index.html" -print -quit 2>/dev/null)" ]]; then
    return 0
  fi
  return 1
}

if [[ "$NO_BUILD" == 0 ]] && need_web; then
  command -v npm >/dev/null 2>&1 || die "未找到 npm，无法构建前端（可先手工执行 cd web && npm install && npm run build，或使用 --no-build）"
  log "构建 Web 前端（web/dist）..."
  (
    cd "$ROOT/web"
    if [[ ! -d node_modules ]]; then
      if [[ -f package-lock.json ]]; then npm ci; else npm install; fi
    fi
    npm run build
  )
fi

# ---------- 2. 中心可执行 jar ----------
find_jar() {
  local candidate
  for candidate in "$ROOT"/platform/platform-api/target/platform-api-*.jar; do
    [[ -f "$candidate" ]] || continue
    [[ "$candidate" == *.original ]] && continue
    printf '%s' "$candidate"
    return 0
  done
  return 1
}

if [[ "$NO_BUILD" == 0 ]]; then
  JAR="$(find_jar || true)"
  if [[ "$FORCE_JAR" == 1 || -z "$JAR" ]]; then
    command -v mvn >/dev/null 2>&1 || die "未找到 mvn，无法构建中心 jar（可先手工执行 cd platform && mvn -DskipTests package，或使用 --no-build）"
    log "构建中心可执行 jar（mvn -DskipTests package）..."
    (cd "$ROOT/platform" && mvn -B -q -DskipTests package)
    JAR="$(find_jar || true)"
  elif [[ -n "$(find "$ROOT/platform/platform-api/src" "$ROOT/platform/platform-core/src" "$ROOT/platform/pom.xml" \
        -newer "$JAR" -print -quit 2>/dev/null)" ]]; then
    command -v mvn >/dev/null 2>&1 || die "未找到 mvn，无法重新构建中心 jar（平台源码比 jar 新）"
    log "检测到平台源码更新，重新构建中心可执行 jar..."
    (cd "$ROOT/platform" && mvn -B -q -DskipTests package)
    JAR="$(find_jar || true)"
  fi
else
  JAR="$(find_jar || true)"
fi
[[ -n "$JAR" && -f "$JAR" ]] || die "未找到中心可执行 jar（platform/platform-api/target/platform-api-*.jar），请去掉 --no-build 重试"

if [[ ! -f "$WEB_DIR/index.html" ]]; then
  log "警告：未找到 $WEB_DIR/index.html，本次仅提供 API（不托管前端）"
fi

# ---------- 3. 启动 ----------
mkdir -p "$DATA_DIR"
export NETOPS_WEB_DIR="$WEB_DIR"
log "中心 jar：$JAR"
log "前端目录：$WEB_DIR"
log "数据目录：$DATA_DIR"
log "启动后访问：http://127.0.0.1:${PORT}/ （首次启动的管理员密码见启动日志或 $DATA_DIR/admin-initial-password.txt）"
exec java -jar "$JAR" \
  --server.port="$PORT" \
  --netops.data-dir="$DATA_DIR" \
  --netops.web.dir="$WEB_DIR"
