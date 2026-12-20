# netops-edge 边缘端（Go）

站点采集器与主机 Agent 的单文件二进制，覆盖 05 LLD §1.2、06 接口设计 §4、13 号部署手册 §4–§5 的 M0 范围。
本目录为独立 Go 模块 `github.com/coocit/switch/edge`（Go 1.22）。

## 子命令

| 子命令 | 说明 |
|--------|------|
| `collector --config /etc/netops-edge/config.yaml [--state-dir DIR]` | 站点采集器：SNMP get / walk / table 作业执行、本地队列（断网缓存 ≤500MB / 72h）、心跳与结果上报（gzip）；按 `site.accessMode` 进入 `direct`（出站 HTTPS）或 `ssh_tunnel`（回环 `127.0.0.1:8443` HTTPS + `X-Site-Token`）模式 |
| `agent --config /etc/netops-edge/agent.yaml [--state-dir DIR]` | 主机 Agent：主机指标与进程 TopN，只出站连接本机房采集器 8444（mTLS）；交易时段采样周期放宽到 120–300 秒并暂停进程 TopN；自身资源超过 `host.resourceLimit` 时周期翻倍并暂停 TopN |
| `install --role collector\|agent [--user-mode] [--site-code CODE] [--config FILE] [--open-agent-port] [--user NAME] [--root DIR] [--binary FILE]` | 写入 systemd 单元（`/etc/systemd/system/netops-collector.service` / `netops-agent.service`；用户级位于 `~/.config/systemd/user/`），创建专用用户 `msrm` 与目录，处理 ICMP 能力（sysctl → setcap → 降级 TCP）、SELinux `restorecon`、firewalld 放行 8444/tcp（仅 `--open-agent-port` 且采集器系统级） |
| `uninstall --role collector\|agent [--user-mode] [--purge] [--user NAME] [--root DIR]` | 停止并移除 systemd 单元；默认保留 `/var/lib/netops-edge` 与 `/etc/netops-edge`，`--purge` 一并清理 |
| `upgrade --from <新版本二进制> [--service netops-collector] [--current PATH] [--prev-dir DIR] [--sums FILE] [--sig FILE] [--public-key B64] [--health-url URL] [--health-token-ref REF] [--state-dir DIR] [--timeout 20s] [--user-mode]` | 人工离线升级：交易时段（TRADING）拒绝（退出码 3）；SHA-256 + Ed25519 验签（失败不改动当前版本）；备份到 `/opt/netops/prev/netops-edge.prev`；原子替换；`systemctl restart`；健康检查（`systemctl is-active` 为 `active`，可选本机健康端点，需连续稳定 2 秒，默认超时 20 秒）；失败自动回滚；成功写入 `upgrade-record.json` |
| `version [-json]` | 打印版本、提交与平台信息 |

## 配置

完整示例见 13 号部署手册 §4.4（`config.yaml`）与 §5.1（`agent.yaml`）。
凭据类字段一律使用引用：`secret://<key>`（先查 `secrets` 映射，再查环境变量 `NETOPS_SECRET_<KEY>`）、`env://<VAR>`、`file://<path>`；
日志与错误信息不输出令牌、社区串与口令。

- `site.accessMode`：`direct`（必须配置 `center.url`）或 `ssh_tunnel`（必须配置 `collector.siteTokenRef`，`collector.loopback` 仅允许回环地址 `127.0.0.1` / `::1` / `localhost` 与 1–65535 端口）。
- `snmp.credentials.<credentialRef>`：本地 SNMP 凭据映射，`version`（v1 / v2c / v3）、`community` / `communityRef`、v3 认证与加密参数，`port` 为 SNMP UDP 端口（留空或 0 表示标准端口 161；用于模拟设备与测试环境，默认不改动生产设备的标准端口）。凭据只保存在边缘本地配置中，中心下发的作业只携带 `credentialRef` 引用。
- 默认值：direct 心跳 30 秒、ssh_tunnel 心跳 15 秒、结果上报 5 秒、单批 500 条（上限 1000）、队列 500MB / 72h、状态目录 `/var/lib/netops-edge`、回环 `127.0.0.1:8443`、Agent 接入 `0.0.0.0:8444`。
- 本地策略副本 `policy.json`：优先采用中心心跳下发的快照（未过 `nextSwitchAt`），否则按本地策略副本判定档位（默认 09:00–15:00 交易、15:00–15:30 盘后、22:00–06:00 夜间，时区 `Asia/Shanghai`，交易日为周一至周五且不在 `closedDates` 内）。

### 隧道模式（ssh_tunnel）回环服务

采集器在 `collector.loopback` 上以 `center.tls.certFile` / `center.tls.keyFile` 提供 HTTPS，只接受携带 `X-Site-Token`（站点令牌）的请求，其它路径一律 404：

- `GET|POST /internal/v1/ping`：返回 `{ok, protocol:"internal/v1", serverTime, version}`。
- `POST /internal/v1/heartbeat` 与 `POST /internal/v1/sync`：中心经 SSH `-L` 拨入并下发 `{policyVersion, policy, jobs, serverTime}`；采集器返回 `{ok, serverTime, collectorId, siteId, version, slot, queue, lastCollectedAt, results, hasMore}`，其中 `results` 为本批待入库结果（送达即出队，按 `collectedAt` 幂等）。

`jobs` 为完整快照语义：空数组表示清空本地作业表。中心侧隧道管理器（`TunnelManager`，M0-5）已实现：中心经 SSH `-L` 拨入回环端口，按 `netops.tunnel.sync-interval-ms` 周期同步并携带 `X-Site-Token`，`hasMore=true` 时连续拉取；中心以 `NETOPS_TUNNEL_CA_FILE` 校验证书链并以 SSH 主机指纹认证跳板机，超过阈值的时钟偏差在状态中告警。

### Agent 接入（8444，M0 最小实现）

配置 `collector.agentTokenRef` 且 `center.tls` 提供 `caFile/certFile/keyFile` 时，采集器在 `collector.agentListen` 启动 mTLS（`RequireAndVerifyClientCert`）HTTPS 服务：

- `POST /internal/v1/register`：`{siteCode, enrollToken, role:"agent", name, version, arch}` → `{agentId, agentToken, siteCode, intervalSec}`；只保存令牌 SHA-256 到 `<stateDir>/agents.json`。
- `POST /internal/v1/metrics`：头 `X-Agent-Id` / `X-Agent-Token`，请求体 gzip 或明文 `{reports:[...]}`（1–100 条），保留每个 Agent 的最新快照。
- `GET|POST /internal/v1/ping`。

## 升级包格式

- `<pkg>.sig`：Base64 编码的 Ed25519 签名，签名对象为二进制原始字节（允许换行折行）。
- 同目录 `SHA256SUMS`：每行 `<hex>  <文件名>`（或 `<hex> *<文件名>`）。
- 发布公钥：构建时通过 `-ldflags "-X github.com/coocit/switch/edge/internal/upgrade.ReleasePublicKeyB64=<Base64>"` 注入，或运行时 `--public-key` 指定；为空时拒绝任何升级（fail closed）。

## 构建与测试

```bash
cd edge
go build -o bin/netops-edge ./cmd/edge
go build -o build/netops-simdev ./cmd/netops-simdev   # 模拟设备（仅测试用）
go vet ./...
go test ./...
go test -race ./...
```

Linux 发布构建示例（静态注入版本、提交与发布公钥）：

```bash
CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -trimpath \
  -ldflags "-s -w \
    -X github.com/coocit/switch/edge/internal/buildinfo.Version=0.1.0-m0.5 \
    -X github.com/coocit/switch/edge/internal/buildinfo.Commit=<git-sha> \
    -X github.com/coocit/switch/edge/internal/upgrade.ReleasePublicKeyB64=<Base64 公钥>" \
  -o netops-edge-linux-amd64 ./cmd/edge
```

> 本仓库开发机（Windows）的 Go 环境变量 `GOROOT` 指向缺少 `time/tzdata` 的安装目录时，需显式指定正确的 `GOROOT` 并设置 `GOSUMDB`（模块校验）后再执行 `go` 命令。

## 目录结构

```
cmd/edge/            子命令入口（collector / agent / install / uninstall / upgrade / version）
internal/protocol/   内部协议类型（信封、job/v0、result/v0、隧道与 Agent 接入结构）
internal/policy/     档位判定、策略快照与本地策略副本（Store）
internal/queue/      本地队列（分片 NDJSON、去重、容量/时长淘汰、原子确认）
internal/collector/  SNMP 执行器、ICMP/TCP 探测、档位调度器与 Runner
internal/client/     direct 出站客户端与 ssh_tunnel 回环 HTTPS 服务
internal/agent/      主机指标采样、采样策略、上报客户端与 8444 接入服务
internal/config/     YAML 配置、校验与密钥引用解析
internal/installer/  systemd 单元、安装与卸载
internal/upgrade/    离线升级验签、备份、健康检查与回滚
internal/buildinfo/  版本信息
internal/simdev/     模拟 SNMP 设备（Profile 加载与继承、设备数据生成、UDP 应答、控制口、清单导出，仅测试用）
```

## 模拟设备 netops-simdev（仅测试验收用）

`cmd/netops-simdev` 是进程内 SNMP v1/v2c 应答器，用于在没有真实设备时驱动“中心 → 采集器 → 设备”的完整链路（50 台设备每分钟入库、五类厂商 Profile、停设备告警 / 恢复）：

```bash
go build -o build/netops-simdev ./cmd/netops-simdev
./build/netops-simdev -profiles ../platform/platform-core/src/main/resources/profiles \
  -count 50 -base-ip 127.0.1.1 -port 16161 -control 127.0.0.1:16180 -inventory inventory.json
```

- 设备默认分配 `127.0.1.1` 起连续地址（仅本机回环），Profile 按 `huawei-vrp`、`h3c-comware`、`ruijie-rgos`、`cisco-ios`、`fortigate-110f-v7-6` 轮换。
- 控制口（HTTP）：`GET /devices`、`POST /devices/<名称或地址|all>/up`、`POST /devices/<名称或地址|all>/down`，用于模拟设备停机与恢复。
- `-inventory` 写出设备台账 JSON（name / mgmtIp / category / vendor / model / profileCode / snmpVersion / credentialRef），可直接作为中心 `POST /api/v1/devices/import` 的 `items`；community 不写入清单，由边缘本地 `snmp.credentials` 映射。
- 完整冒烟脚本见 [`deploy/scripts/smoke-e2e.sh`](../deploy/scripts/smoke-e2e.sh) 与 [`deploy/README.md`](../deploy/README.md)。

## 未包含（后续里程碑）

- Syslog（UDP 514）与 SNMP Trap（UDP 162）接收解析（`internal/syslog`、`internal/trap`，M2）。
- Windows 服务安装（`install --role agent` 仅支持 systemd）。
- 真实网络设备 SNMP 实机校准、Rocky 8.7 实机安装验证（本增量仅在单元测试、模拟设备与模拟中心 / 模拟 SSH 隧道下验证）。
