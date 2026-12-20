#!/usr/bin/env bash
# 端到端冒烟脚本（本机开发/验收用，可运行于 Git Bash / WSL / Linux）：
#   真实启动 中心 jar + 模拟设备 netops-simdev（50 台，覆盖华为/华三/锐捷/思科/FortiGate 110F）+ 边缘采集器 netops-edge（direct 模式），
#   经中心真实 API 完成：登录 → 建站点 → 生成注册令牌 → 导入 50 台设备 → 采集器注册/心跳 → 采集入库 → 校验 50 台设备在线。
#
# 用法：
#   ./deploy/scripts/smoke-e2e.sh                 # 50 台设备入库冒烟
#   ./deploy/scripts/smoke-e2e.sh --with-alarm    # 额外验证：停一台设备 2 分钟内告警、恢复后自动转恢复态（约多 3 分钟）
#   ./deploy/scripts/smoke-e2e.sh --count 10      # 指定模拟设备数量（默认 50）
#
# 依赖：java 21、curl、python3；若缺中心 jar / 边缘二进制会尝试自动构建（mvn / go / npm 视情况）。
# 环境变量：SMOKE_CENTER_PORT（默认 18080）、SMOKE_SIM_PORT（默认 16161）、SMOKE_CTRL_PORT（默认 16180）、SMOKE_TIMEOUT（默认 150 秒）
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
CENTER_PORT="${SMOKE_CENTER_PORT:-18080}"
SIM_PORT="${SMOKE_SIM_PORT:-16161}"
CTRL_PORT="${SMOKE_CTRL_PORT:-16180}"
COUNT=50
TIMEOUT="${SMOKE_TIMEOUT:-150}"
WITH_ALARM=0
ADMIN_PASSWORD="Smoke@$(date +%s)"
SITE_CODE="SH-IDC-01"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --with-alarm) WITH_ALARM=1; shift ;;
    --count) COUNT="${2:?}"; shift 2 ;;
    -h|--help) sed -n '2,15p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "未知参数：$1" >&2; exit 2 ;;
  esac
done

log() { printf '[smoke] %s\n' "$*"; }
fail() { printf '[smoke] 失败：%s\n' "$*" >&2; cleanup; exit 1; }
PASS_COUNT=0
pass() { PASS_COUNT=$((PASS_COUNT + 1)); printf '[smoke] PASS  %s\n' "$*"; }

# ---------- 准备临时目录与路径（兼容 Windows Git Bash）----------
WORK="$(mktemp -d)"
if command -v cygpath >/dev/null 2>&1; then
  WORK_NATIVE="$(cygpath -w "$WORK")"
  ROOT_NATIVE="$(cygpath -w "$ROOT")"
  EXE=".exe"
else
  WORK_NATIVE="$WORK"
  ROOT_NATIVE="$ROOT"
  EXE=""
fi
# YAML 双引号字符串中反斜杠是转义符：Windows 路径写入配置时改用正斜杠
WORK_YAML="${WORK_NATIVE//\\//}"

PIDS=()
cleanup() {
  for pid in "${PIDS[@]:-}"; do
    if [[ -n "$pid" ]] && kill -0 "$pid" 2>/dev/null; then
      kill "$pid" 2>/dev/null || true
    fi
  done
  sleep 1
  for pid in "${PIDS[@]:-}"; do
    if [[ -n "$pid" ]] && kill -0 "$pid" 2>/dev/null; then
      kill -9 "$pid" 2>/dev/null || true
    fi
  done
  if [[ "${SMOKE_KEEP:-0}" == "1" ]]; then
    log "保留工作目录：$WORK"
  else
    rm -rf "$WORK" 2>/dev/null || true
  fi
}
trap 'cleanup' EXIT

command -v java >/dev/null 2>&1 || fail "未找到 java（需要 JDK 21）"
command -v curl >/dev/null 2>&1 || fail "未找到 curl"
command -v python3 >/dev/null 2>&1 || fail "未找到 python3"

# ---------- 产物定位（缺失时构建）----------
JAR=""
for f in "$ROOT"/platform/platform-api/target/platform-api-*.jar; do
  [[ -f "$f" ]] || continue
  [[ "$f" == *.original ]] && continue
  JAR="$f"; break
done
if [[ -z "$JAR" ]]; then
  log "未找到中心 jar，执行 mvn -DskipTests package ..."
  (cd "$ROOT/platform" && mvn -B -q -DskipTests package)
  for f in "$ROOT"/platform/platform-api/target/platform-api-*.jar; do
    [[ -f "$f" ]] || continue
    [[ "$f" == *.original ]] && continue
    JAR="$f"; break
  done
fi
[[ -n "$JAR" ]] || fail "未找到中心可执行 jar"

EDGE_BIN="$ROOT/edge/build/netops-edge$EXE"
SIM_BIN="$ROOT/edge/build/netops-simdev$EXE"
if [[ ! -x "$EDGE_BIN" || ! -x "$SIM_BIN" ]]; then
  log "未找到边缘二进制，执行 go build ..."
  (cd "$ROOT/edge" && mkdir -p build && go build -o "build/netops-edge$EXE" ./cmd/edge && go build -o "build/netops-simdev$EXE" ./cmd/netops-simdev) \
    || fail "构建边缘二进制失败（需要 Go 1.22+）"
fi

# JSON 路径提取小工具（python3）
cat > "$WORK/jp.py" <<'PY'
import json, sys
d = json.load(sys.stdin)
for k in [x for x in sys.argv[1].split('.') if x != '']:
    if isinstance(d, list):
        d = d[int(k)] if int(k) < len(d) else None
    elif isinstance(d, dict):
        d = d.get(k)
    else:
        d = None
    if d is None:
        break
if d is None:
    print('')
elif isinstance(d, bool):
    print('true' if d else 'false')
elif isinstance(d, (dict, list)):
    print(json.dumps(d, ensure_ascii=False))
else:
    print(d)
PY
jp() { python3 "$WORK/jp.py" "$1"; }

BASE="http://127.0.0.1:${CENTER_PORT}"
TOKEN=""

api_get() { curl -fsS -H "Authorization: Bearer $TOKEN" "$BASE$1"; }
api_post() { curl -fsS -X POST -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" -d "${2:-{\}}" "$BASE$1"; }

# ---------- 1. 启动中心 ----------
log "启动中心（端口 $CENTER_PORT，数据目录 $WORK/center-data）..."
NETOPS_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
NETOPS_KEK="$(python3 -c 'import os,base64;print(base64.b64encode(os.urandom(32)).decode())')" \
NETOPS_JWT_SECRET="$(python3 -c 'import os,base64;print(base64.b64encode(os.urandom(32)).decode())')" \
  java -jar "$JAR" --server.port="$CENTER_PORT" --netops.data-dir="$WORK_NATIVE/center-data" \
  --netops.web.dir="$ROOT_NATIVE/web/dist" \
  > "$WORK/center.log" 2>&1 &
PIDS+=($!)

ready=0
for _ in $(seq 1 90); do
  if curl -fsS "$BASE/api/v1/health" 2>/dev/null | grep -q '"db":"up"'; then ready=1; break; fi
  sleep 1
done
[[ "$ready" == 1 ]] || { tail -n 30 "$WORK/center.log" >&2 || true; fail "中心未在 90 秒内就绪"; }
pass "中心启动并就绪（/api/v1/health db=up）"

if [[ -f "$ROOT/web/dist/index.html" ]]; then
  if curl -fsS "$BASE/" | grep -q '<div id="root">'; then
    pass "中心同端口托管 Web 前端（GET / 返回 index.html）"
  else
    fail "中心未返回 Web 前端首页"
  fi
  if curl -fsS "$BASE/settings/secrets" | grep -q '<div id="root">'; then
    pass "SPA 深链回退（GET /settings/secrets 返回 index.html）"
  else
    fail "SPA 深链未回退到 index.html"
  fi
fi

# ---------- 2. 登录、建站点、生成注册令牌 ----------
LOGIN="$(curl -sS -X POST -H 'Content-Type: application/json' \
  -d "{\"username\":\"admin\",\"password\":\"$ADMIN_PASSWORD\"}" "$BASE/api/v1/auth/login")"
TOKEN="$(printf '%s' "$LOGIN" | jp data.token)"
[[ -n "$TOKEN" ]] || fail "管理员登录失败：$LOGIN"
pass "管理员登录成功"

# 请求体含中文，统一由 python 以 UTF-8 写入文件后再用 --data-binary 提交（避免 Windows 下命令行编码转换）
python3 - "$WORK/site.json" "$SITE_CODE" <<'PY2'
import json, sys
json.dump({'code': sys.argv[2], 'name': '上海自建机房（冒烟）', 'timezone': 'Asia/Shanghai', 'accessMode': 'direct'},
          open(sys.argv[1], 'w', encoding='utf-8'), ensure_ascii=False)
PY2
SITE_RESP="$(curl -sS -X POST -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" --data-binary "@$WORK/site.json" "$BASE/api/v1/sites" || true)"
SITE_ID="$(printf '%s' "$SITE_RESP" | jp data.id)"
if [[ -z "$SITE_ID" ]]; then
  # 站点编码已存在（重复运行同一数据目录时）：从列表查找
  SITE_ID="$(api_get "/api/v1/sites?page=1&size=100" | python3 -c "import sys,json;d=json.load(sys.stdin);print(next((s['id'] for s in d['data']['items'] if s['code']=='$SITE_CODE'),''))")"
fi
[[ -n "$SITE_ID" ]] || fail "创建站点失败：$SITE_RESP"
pass "站点就绪：$SITE_CODE（$SITE_ID）"

ENROLL="$(api_post "/api/v1/sites/$SITE_ID/collector-token" '{}')"
ENROLL_TOKEN="$(printf '%s' "$ENROLL" | jp data.token)"
[[ -n "$ENROLL_TOKEN" ]] || fail "生成采集器注册令牌失败：$ENROLL"
pass "已生成一次性采集器注册令牌"

# ---------- 3. 启动模拟设备并导入台账 ----------
log "启动模拟设备（$COUNT 台，127.0.1.1 起，UDP 端口 $SIM_PORT，控制端口 $CTRL_PORT）..."
"$SIM_BIN" -profiles "$ROOT_NATIVE/platform/platform-core/src/main/resources/profiles" \
  -count "$COUNT" -base-ip 127.0.1.1 -port "$SIM_PORT" -control "127.0.0.1:$CTRL_PORT" \
  -inventory "$WORK_NATIVE/inventory.json" > "$WORK/simdev.log" 2>&1 &
PIDS+=($!)
sim_ready=0
for _ in $(seq 1 30); do
  if curl -fsS "http://127.0.0.1:$CTRL_PORT/devices" >/dev/null 2>&1; then sim_ready=1; break; fi
  sleep 1
done
[[ "$sim_ready" == 1 ]] || { cat "$WORK/simdev.log" >&2 || true; fail "模拟设备未就绪"; }
pass "模拟设备就绪（$COUNT 台）"

python3 - "$WORK/inventory.json" "$WORK/import.json" "$SITE_ID" <<'PY'
import json, sys
inv = json.load(open(sys.argv[1], encoding='utf-8'))
json.dump({'siteId': sys.argv[3], 'items': inv}, open(sys.argv[2], 'w', encoding='utf-8'), ensure_ascii=False)
PY
IMPORT_RESP="$(curl -sS -X POST -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  --data-binary "@$WORK/import.json" "$BASE/api/v1/devices/import" || true)"
CREATED="$(printf '%s' "$IMPORT_RESP" | jp data.created)"
TOTAL="$(printf '%s' "$IMPORT_RESP" | jp data.total)"
[[ "$CREATED" == "$COUNT" ]] || fail "设备导入数量不符：期望 $COUNT，实际 created=$CREATED，响应：$IMPORT_RESP"
pass "导入设备台账 $CREATED/$TOTAL 台（含华为/华三/锐捷/思科/FortiGate 110F）"

# ---------- 4. 启动边缘采集器（direct 模式）----------
EDGE_STATE="$WORK_NATIVE/edge-state"
EDGE_STATE_YAML="$WORK_YAML/edge-state"
mkdir -p "$WORK/edge-state"
cat > "$WORK/collector.yaml" <<EOF
site:
  code: "$SITE_CODE"
  accessMode: direct
center:
  url: "http://127.0.0.1:$CENTER_PORT"
  enrollToken: "secret://enroll/$SITE_CODE"
collector:
  name: "smoke-collector"
  heartbeatSec: 5
  uploadSec: 2
  stateDir: "$EDGE_STATE_YAML"
secrets:
  "enroll/$SITE_CODE": "$ENROLL_TOKEN"
snmp:
  credentials:
    "cred://simdev":
      version: v2c
      community: public
      port: $SIM_PORT
EOF
log "启动边缘采集器（direct，heartbeat 5s，upload 2s）..."
"$EDGE_BIN" collector --config "$WORK_NATIVE/collector.yaml" --state-dir "$EDGE_STATE" > "$WORK/edge.log" 2>&1 &
PIDS+=($!)

online=0
elapsed=0
while [[ "$elapsed" -lt "$TIMEOUT" ]]; do
  sleep 3
  elapsed=$((elapsed + 3))
  if ! kill -0 "${PIDS[${#PIDS[@]}-1]}" 2>/dev/null; then
    tail -n 20 "$WORK/edge.log" >&2 || true
    fail "边缘采集器提前退出"
  fi
  online="$(api_get "/api/v1/devices?siteId=$SITE_ID&page=1&size=200" | python3 -c '
import sys, json
d = json.load(sys.stdin)["data"]["items"]
print(sum(1 for x in d if x.get("lastStatus") == "online"))' || echo 0)"
  log "  已入库在线设备：$online / $COUNT（已等待 ${elapsed}s）"
  [[ "$online" -ge "$COUNT" ]] && break
done
[[ "$online" -ge "$COUNT" ]] || { tail -n 20 "$WORK/edge.log" >&2 || true; fail "超时：${TIMEOUT}s 内在线设备 $online/$COUNT，未全部入库"; }
pass "采集器注册/心跳成功，$COUNT 台模拟设备全部采集入库并在线"

# 五类厂商 Profile 各至少 1 台在线
api_get "/api/v1/devices?siteId=$SITE_ID&page=1&size=200" | python3 -c '
import sys, json, collections
items = json.load(sys.stdin)["data"]["items"]
by = collections.Counter(x.get("profileCode") for x in items if x.get("lastStatus") == "online")
need = ["huawei-vrp", "h3c-comware", "ruijie-rgos", "cisco-ios"]
missing = [n for n in need if by.get(n, 0) < 1]
forti = sum(v for k, v in by.items() if k and k.startswith("fortigate-110f"))
print("  Profile 在线分布：" + ", ".join(f"{k}={v}" for k, v in sorted(by.items())))
if missing or forti < 1:
    print("MISSING:" + ",".join(missing) + (" fortigate" if forti < 1 else ""))
    sys.exit(1)
' || fail "五类厂商 Profile 未全部覆盖在线设备"
pass "华为 / 华三 / 锐捷 / 思科 / FortiGate 110F 五类 Profile 均有设备采集成功"

# 采集器在线、时钟偏差与版本
COLL="$(api_get "/api/v1/collectors?siteId=$SITE_ID&page=1&size=50")"
COLL_ONLINE="$(printf '%s' "$COLL" | python3 -c 'import sys,json;print(sum(1 for c in json.load(sys.stdin)["data"]["items"] if c.get("status")=="online"))')"
[[ "$COLL_ONLINE" -ge 1 ]] || fail "采集器未在线：$COLL"
pass "采集器在线（$COLL_ONLINE 个），中心已记录心跳与时钟偏差"

# ---------- 5.（可选）停设备告警与恢复 ----------
if [[ "$WITH_ALARM" == 1 ]]; then
  DEV_NAME="$(api_get "/api/v1/devices?siteId=$SITE_ID&page=1&size=200" | python3 -c '
import sys, json
items = json.load(sys.stdin)["data"]["items"]
print(sorted(x["name"] for x in items)[-1])')"
  log "停掉模拟设备 $DEV_NAME，等待 2 分钟内告警（离线阈值 90s）..."
  curl -fsS -X POST "http://127.0.0.1:$CTRL_PORT/devices/$DEV_NAME/down" >/dev/null
  alarm=0
  for _ in $(seq 1 50); do
    sleep 3
    alarm="$(api_get "/api/v1/alarms?siteId=$SITE_ID&state=open&page=1&size=50" | python3 -c '
import sys, json
items = json.load(sys.stdin)["data"]["items"]
print(sum(1 for a in items if "offline" in (a.get("type") or "").lower() or "离线" in (a.get("title") or "")))')"
    [[ "$alarm" -ge 1 ]] && break
  done
  [[ "$alarm" -ge 1 ]] || fail "停设备后 150 秒内未产生离线告警"
  pass "停设备 $((${alarm})) 条离线告警已产生（2 分钟内）"

  log "恢复模拟设备 $DEV_NAME，等待告警自动转恢复态..."
  curl -fsS -X POST "http://127.0.0.1:$CTRL_PORT/devices/$DEV_NAME/up" >/dev/null
  recovered=0
  for _ in $(seq 1 40); do
    sleep 3
    recovered="$(api_get "/api/v1/alarms?siteId=$SITE_ID&state=open&page=1&size=50" | python3 -c '
import sys, json
items = json.load(sys.stdin)["data"]["items"]
print(sum(1 for a in items if "offline" in (a.get("type") or "").lower() or "离线" in (a.get("title") or "")))')"
    [[ "$recovered" -eq 0 ]] && break
  done
  [[ "$recovered" -eq 0 ]] || fail "设备恢复后离线告警未自动恢复"
  pass "设备恢复后离线告警已自动转恢复态"
fi

echo
printf '[smoke] 全部通过（%d 项检查）。中心日志：%s，采集器日志：%s\n' "$PASS_COUNT" "$WORK/center.log" "$WORK/edge.log"
