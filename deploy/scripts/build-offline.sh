#!/usr/bin/env bash
# 构建 M0 离线安装包（中心 + 边缘），产物输出到 deploy/dist/。
#
# 用法（Git Bash / WSL / Linux）：
#   ./deploy/scripts/build-offline.sh              # 全量构建（前端 + 中心 jar + 边缘二进制）
#   ./deploy/scripts/build-offline.sh --skip-web --skip-platform   # 只构建边缘二进制
#
# 环境变量：
#   MVN_ARGS     传给 mvn 的额外参数（例如离线构建可设为 "-o"）
#   GO           覆盖 go 可执行文件路径（默认使用 PATH 中的 go，需 Go 1.22+）
#
# 产物（deploy/dist/）：
#   netops-platform-<版本>-linux-x64.tar.gz   中心离线包（platform.jar、web/、install-center.sh、systemd 单元、配置示例、SHA256SUMS）
#   netops-edge-<版本>-linux-x64.tar.gz       边缘离线包（netops-edge、netops-simdev 测试用模拟设备、SHA256SUMS）
#   SHA256SUMS                                以上两个压缩包的校验和
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
VERSION="$(tr -d '\r\n' < "$ROOT/VERSION")"
COMMIT="$(git -C "$ROOT" rev-parse --short HEAD 2>/dev/null || echo unknown)"
GO_BIN="${GO:-go}"
MVN_ARGS="${MVN_ARGS:-}"
OUT="$ROOT/deploy/dist"
SKIP_WEB=0
SKIP_PLATFORM=0
SKIP_EDGE=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --skip-web) SKIP_WEB=1; shift ;;
    --skip-platform) SKIP_PLATFORM=1; shift ;;
    --skip-edge) SKIP_EDGE=1; shift ;;
    -h|--help) sed -n '2,17p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "未知参数：$1" >&2; exit 2 ;;
  esac
done

log() { printf '[build-offline] %s\n' "$*"; }
die() { printf '[build-offline] 错误：%s\n' "$*" >&2; exit 1; }

STAGE="$(mktemp -d)"
trap 'rm -rf "$STAGE"' EXIT
mkdir -p "$STAGE/center" "$STAGE/edge" "$OUT"
log "版本：$VERSION（提交 $COMMIT）"

# ---------- Web 前端 ----------
if [[ "$SKIP_WEB" == 0 ]]; then
  command -v npm >/dev/null 2>&1 || die "未找到 npm"
  log "构建 Web 前端..."
  (
    cd "$ROOT/web"
    if [[ ! -d node_modules ]]; then
      if [[ -f package-lock.json ]]; then npm ci; else npm install; fi
    fi
    npm run build
  )
fi
[[ -f "$ROOT/web/dist/index.html" ]] || die "未找到 web/dist/index.html，请先构建前端（去掉 --skip-web）"
cp -r "$ROOT/web/dist" "$STAGE/center/web"

# ---------- 中心 jar ----------
if [[ "$SKIP_PLATFORM" == 0 ]]; then
  command -v mvn >/dev/null 2>&1 || die "未找到 mvn"
  log "构建中心可执行 jar..."
  # shellcheck disable=SC2086
  (cd "$ROOT/platform" && mvn -B -q $MVN_ARGS -DskipTests package)
fi
JAR=""
for f in "$ROOT"/platform/platform-api/target/platform-api-*.jar; do
  [[ -f "$f" ]] || continue
  [[ "$f" == *.original ]] && continue
  JAR="$f"
  break
done
[[ -n "$JAR" ]] || die "未找到 platform-api 可执行 jar，请先构建平台（去掉 --skip-platform）"
cp "$JAR" "$STAGE/center/platform.jar"

# ---------- 边缘二进制（linux/amd64 静态链接） ----------
if [[ "$SKIP_EDGE" == 0 ]]; then
  command -v "$GO_BIN" >/dev/null 2>&1 || die "未找到 go（需要 Go 1.22+；可通过环境变量 GO 指定路径）"
  log "交叉编译边缘端二进制（linux/amd64）..."
  (
    cd "$ROOT/edge"
    CGO_ENABLED=0 GOOS=linux GOARCH=amd64 "$GO_BIN" build -trimpath \
      -ldflags "-s -w -X github.com/coocit/switch/edge/internal/buildinfo.Version=${VERSION} -X github.com/coocit/switch/edge/internal/buildinfo.Commit=${COMMIT}" \
      -o "$STAGE/edge/netops-edge" ./cmd/edge
    CGO_ENABLED=0 GOOS=linux GOARCH=amd64 "$GO_BIN" build -trimpath -ldflags "-s -w" \
      -o "$STAGE/edge/netops-simdev" ./cmd/netops-simdev
  )
fi

# ---------- 中心包内容 ----------
mkdir -p "$STAGE/center/scripts" "$STAGE/center/systemd" "$STAGE/center/config"
cp "$ROOT/deploy/scripts/install-center.sh" "$STAGE/center/scripts/"
cp "$ROOT/deploy/systemd/netops-platform.service" "$STAGE/center/systemd/"
cp "$ROOT/deploy/config/netops.env.example" "$STAGE/center/config/"
cp "$ROOT/deploy/README.md" "$STAGE/center/README.md"
cat > "$STAGE/center/OUTLINE.txt" <<EOF
NetOps 中心平台离线包 ${VERSION}（linux-x64）

内容：
  platform.jar                       中心应用（可执行 Fat jar，需 Java 21+）
  web/                               Web 前端静态资源（由中心同端口托管）
  scripts/install-center.sh          安装脚本（创建 netops 用户、/etc/netops 配置、systemd 服务并启动）
  systemd/netops-platform.service    systemd 单元模板（安装脚本按实际路径替换）
  config/netops.env.example          环境变量示例（安装脚本自动生成 /etc/netops/netops.env 与随机密钥）
  README.md                          部署说明

离线安装（root）：
  tar -xzf netops-platform-${VERSION}-linux-x64.tar.gz -C /opt/netops-bundle
  cd /opt/netops-bundle && sudo ./scripts/install-center.sh --port 8080

安装后：http://<中心地址>:8080/ ，健康检查 GET /api/v1/health
EOF

log "打包中心离线包..."
tar -czf "$OUT/netops-platform-${VERSION}-linux-x64.tar.gz" -C "$STAGE/center" .

if [[ -f "$STAGE/edge/netops-edge" ]]; then
  cat > "$STAGE/edge/OUTLINE.txt" <<EOF
NetOps 边缘端离线包 ${VERSION}（linux-x64）

内容：
  netops-edge        边缘程序（collector / agent / install / uninstall / upgrade / version）
  netops-simdev      模拟 SNMP 设备（仅测试验收用，见 edge/README.md）

安装（Rocky 8.7，root）：
  install -m 0755 netops-edge /usr/local/bin/netops-edge
  netops-edge install --role collector --site-code <站点编码> --config /etc/netops-edge/config.yaml
EOF
  log "打包边缘离线包..."
  tar -czf "$OUT/netops-edge-${VERSION}-linux-x64.tar.gz" -C "$STAGE/edge" .
fi

( cd "$OUT" && rm -f SHA256SUMS && sha256sum netops-*-"${VERSION}"-linux-x64.tar.gz > SHA256SUMS )
log "完成，产物位于 $OUT："
( cd "$OUT" && ls -lh netops-*-"${VERSION}"-linux-x64.tar.gz SHA256SUMS && cat SHA256SUMS )
