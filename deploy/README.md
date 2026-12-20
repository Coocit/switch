# deploy/ 部署与验证脚本（M0-5）

覆盖 13 号部署手册 §3（中心离线安装）、§4.5（中心侧配置站点与隧道）与 11 号文档 §3.1 验收清单中与部署相关的条目。
脚本均为纯 Bash（Git Bash / WSL / Linux 均可运行，专门依赖 root/systemd 的脚本已注明）。

## 目录结构

```text
deploy/
├── README.md                         本说明
├── start-center.sh                   一条命令起后端 + 前端（本机 / 单机试运行）
├── systemd/netops-platform.service   中心 systemd 单元模板（安装脚本按实际路径替换占位符）
├── config/netops.env.example         中心环境变量示例（KEK、JWT 密钥、初始管理员密码等）
├── scripts/
│   ├── install-center.sh             中心离线安装（创建用户/目录、生成密钥配置、安装 systemd 服务并启动）
│   ├── build-offline.sh              构建离线安装包（中心 + 边缘），输出到 deploy/dist/
│   └── smoke-e2e.sh                  端到端冒烟（中心 + 50 台模拟设备 + 边缘采集器）
└── dist/                             离线包产物（构建生成，不入库）
```

## 1. 一条命令起后端 + 前端

前置条件：JDK 21、Maven 3.9+、Node.js 20+（首次构建需要；已有 `web/dist` 与 `platform/platform-api/target/platform-api-*.jar` 时只启动不再构建）。

```bash
./deploy/start-center.sh                 # 自动构建前端与中心 jar（源码有更新时），然后启动
./deploy/start-center.sh --port 8080     # 指定端口（或 NETOPS_PORT=8080）
./deploy/start-center.sh --rebuild       # 强制重新构建前后端
./deploy/start-center.sh --no-build      # 只启动已有产物
```

- 中心在同一个端口同时提供 Web 前端（`web/dist`，由 `netops.web.dir` 指定）与 `/api/v1`、`/internal/v1`、`/ws`：
  - 静态资源命中真实文件；前端路由（`/topology`、`/settings/secrets` 等不带扩展名的路径）回退 `index.html`；缺失的静态资源返回 404；`/api`、`/internal`、`/ws` 永不回退。
  - 未配置 `netops.web.dir` 或目录不存在时只提供 API。
- 浏览器打开 `http://127.0.0.1:8080/`。初始管理员账号 `admin`；未设置 `NETOPS_ADMIN_PASSWORD` 时首次建库随机生成密码并写入 `<数据目录>/admin-initial-password.txt`（仅本机可读）。
- 生产/长期运行请使用下面的离线安装（systemd）并注入 `NETOPS_KEK`、`NETOPS_JWT_SECRET`。

## 2. 离线安装中心（Rocky 8.7 / RHEL 8 系，root）

先构建离线包（产物在 `deploy/dist/`）：

```bash
./deploy/scripts/build-offline.sh
# 产物：
#   deploy/dist/netops-platform-<版本>-linux-x64.tar.gz   platform.jar + web/ + scripts/ + systemd/ + config/
#   deploy/dist/netops-edge-<版本>-linux-x64.tar.gz       netops-edge + netops-simdev（linux/amd64 静态链接）
#   deploy/dist/SHA256SUMS
```

复制到中心服务器并安装：

```bash
sha256sum -c SHA256SUMS
sudo mkdir -p /opt/netops-bundle && sudo tar -xzf netops-platform-<版本>-linux-x64.tar.gz -C /opt/netops-bundle
cd /opt/netops-bundle
sudo ./scripts/install-center.sh                 # 默认端口 8080
sudo ./scripts/install-center.sh --port 443 --open-firewall
```

安装脚本完成：

1. 检查 Java 21+（需管理员预先安装 OpenJDK 21，例如 `dnf install java-21-openjdk-headless`）。
2. 创建系统用户 `netops` 与目录：`/opt/netops`（程序与前端）、`/etc/netops`（配置）、`/var/lib/netops`（SQLite 数据、密钥文件、日志）。
3. 复制 `platform.jar` 与 `web/` 到 `/opt/netops`。
4. 生成 `/etc/netops/netops.env`（权限 600）：随机 `NETOPS_KEK`、`NETOPS_JWT_SECRET`、初始 `NETOPS_ADMIN_PASSWORD`，脚本最后一次性打印管理员密码；已有该文件时保留不覆盖。
5. 安装 `/etc/systemd/system/netops-platform.service`（`ProtectSystem=full`、仅数据目录可写、`Restart=on-failure`），`systemctl enable` 并启动。
6. 等待 `GET /api/v1/health` 返回 `db: up` 并打印结果。

后续运维：

```bash
systemctl status netops-platform
journalctl -u netops-platform -f
cat /etc/netops/netops.env            # 密钥与初始口令（请限制访问）
```

说明：M0 使用内置 SQLite（数据目录内 `netops.db`），无需单独安装数据库；PostgreSQL 与双实例属后续里程碑。
`ssh_tunnel` 站点还需在 `netops.env` 配置 `NETOPS_TUNNEL_CA_FILE=<采集器回环 CA 的 PEM 路径>`（见第 4 节）。

## 3. 端到端冒烟（本机验收）

前置条件：JDK 21、curl、python3；Go 1.22+（缺边缘二进制时自动构建）；Maven（缺中心 jar 时自动构建）。

```bash
./deploy/scripts/smoke-e2e.sh                 # 中心 + 50 台模拟设备 + 边缘采集器（direct）
./deploy/scripts/smoke-e2e.sh --with-alarm    # 追加：停设备 2 分钟内告警、恢复后自动转恢复态
```

脚本真实启动以下进程（全部监听本机回环，默认端口 18080 / 16161 / 16180，可用环境变量 `SMOKE_CENTER_PORT`、`SMOKE_SIM_PORT`、`SMOKE_CTRL_PORT` 覆盖），退出时按进程号清理：

1. 中心 jar（临时数据目录、随机 KEK/JWT、初始管理员口令），等待 `/api/v1/health` 的 `db=up`，校验 `GET /` 与深链 `/settings/secrets` 返回前端页面。
2. 管理员登录 → 创建 `SH-IDC-01`（direct）站点 → 生成一次性采集器注册令牌。
3. `netops-simdev` 启动 50 台模拟 SNMP 设备（`127.0.1.1` 起，UDP 16161；华为 VRP / 华三 Comware / 锐捷 RGOS / 思科 IOS / FortiGate 110F 各 10 台），写出设备台账清单。
4. 通过 `POST /api/v1/devices/import` 导入 50 台设备。
5. `netops-edge collector` 以 direct 模式启动（心跳 5 秒、上报 2 秒；SNMP 凭据映射 `cred://simdev` → community `public`、端口 16161，凭据只在边缘本地配置中）。
6. 轮询 `/api/v1/devices` 校验 50 台全部在线（`lastStatus=online`），校验五类厂商 Profile 均有在线设备，校验采集器在线。
7. `--with-alarm`：经模拟设备控制口停掉一台设备（`POST /devices/<名称>/down`），校验 2 分钟内产生离线告警；恢复后校验告警自动转恢复态。

## 4. ssh_tunnel 站点（券商托管机房：`jumpserver-nat01` 端口映射 → 跳板机 22 → 采集器回环 8443）

中心侧（“系统设置 → 站点与采集器”）配置站点接入模式 `ssh_tunnel`：

| 字段 | 说明 |
|------|------|
| `direction` | `center_dials`（M0 仅支持中心拨入） |
| `sshHost` / `sshPort` | `jumpserver-nat01` 与用户侧分配的新端口（纯 TCP 转发到采集跳板机 22） |
| `sshUser` | 跳板机上的采集专用账号 |
| `keyRef` | `secret://tunnels/<站点编码>/key`（先在“系统设置 → 密钥管理”写入 SSH 私钥：OpenSSH 或 PEM 格式的 RSA/ECDSA，不支持带口令的私钥与 Ed25519） |
| `hostKeyFingerprint` | `SHA256:…`（`ssh-keyscan -p <新端口> jumpserver-nat01 \| ssh-keygen -lf -` 获取） |
| `localBind` / `remoteForward` | 默认 `127.0.0.1:18443` / `127.0.0.1:8443` |
| `siteTokenRef` | `secret://tunnels/<站点编码>/site-token`（先在“密钥管理”写入站点令牌；与边缘端 `collector.siteTokenRef` 引用同一令牌） |
| `keepaliveIntervalSec` / `keepaliveCountMax` | 默认 30 秒 / 3 次；同步连续失败达到次数即断开重连 |

- 站点保存后，中心调度器每个周期对账并建链；顶栏档位条旁显示隧道状态徽标，站点设置页显示运行状态面板（HEALTHY 正常 / CONNECTING 连接中 / DEGRADED 同步异常 / DOWN 已断开 / CONFIG_ERROR 配置错误 / DISABLED 已停用、最近同步消息、队列积压、时钟偏差、重连次数）。
- 中心需配置 `NETOPS_TUNNEL_CA_FILE` 指向边缘端回环 HTTPS 证书的 CA（PEM）；未配置（且未开启仅限联调的 `NETOPS_TUNNEL_INSECURE_SKIP_VERIFY=true`）时隧道站点保持 `CONFIG_ERROR`，不会建立连接。
- 同步语义：中心经 `ssh -L` 本地转发端口调用 `POST https://127.0.0.1:<localPort>/internal/v1/sync`，携带 `X-Site-Token`，下发档位策略快照与本站点全部作业；应答中的结果按 `collectedAt` 幂等入库，`hasMore=true` 时在同一轮内继续拉取（单轮上限 `netops.tunnel.max-drain-rounds`，默认 20），实现采集器断链期间本地排队、恢复后补传。
- 时钟偏差：中心以 `采集器 serverTime − (请求发出时刻 + 应答收到时刻) / 2` 估算，超过 `netops.tunnel.clock-skew-warn-ms`（默认 2000 ms）时状态消息与事件中告警（SC-02）。

边缘端（采集跳板机）以 `accessMode: ssh_tunnel` 运行 `netops-edge collector`（只监听回环 `127.0.0.1:8443`，TLS 证书 `center.tls.certFile/keyFile`，`collector.siteTokenRef` 指向站点令牌），不发起任何出站连接。

本仓库对隧道链路的验证方式：

- `platform-core` 测试 `MinaSshForwarderTest`：进程内 MINA sshd 验证 SSH 公钥认证、主机指纹校验与本地端口转发。
- `HttpsEdgeSyncClientTest`：进程内 HTTPS 服务器验证 CA 证书链校验、`X-Site-Token` 头与应答/错误解析。
- `TunnelEndToEndTest`：`TunnelManager` → 真实 `MinaSshForwarder`（进程内 sshd）→ 真实 `HttpsEdgeSyncClient`（TLS 证书链校验）→ 进程内 HTTPS 模拟采集器 `/internal/v1/sync` → 真实 `ResultIngestor` 入库；覆盖 `hasMore` 补传、时钟偏差超阈值告警、连续失败断开重连后恢复补传与幂等去重。
- 尚未在真实 Rocky 跳板机 + 真实 OpenSSH `sshd` + 真实 `netops-edge` 二进制之间完成端到端联调（见 CHANGELOG 的“未包含 / 待校准”）。

## 5. 边缘端与主机 Agent 安装

见 [`edge/README.md`](../edge/README.md) 与 13 号部署手册 §4–§5：`netops-edge install --role collector|agent ...` 写入 systemd 单元；模拟设备 `netops-simdev` 仅用于验收测试。

## 6. 本机验证记录与限制

- 已在 Windows 11 + Git Bash 上实测：`start-center.sh` 启动与静态托管、`smoke-e2e.sh`（11 项检查通过）、`smoke-e2e.sh --with-alarm`（13 项检查通过：停设备告警在 2 分钟内产生，恢复后自动转恢复态）、`build-offline.sh` 产出 linux/amd64 离线包。
- `install-center.sh` 与 systemd 单元尚未在 Rocky 8.7 实机上执行（开发机为 Windows，无 systemd）；脚本逻辑经静态检查，需在目标主机按 §2 验证并回填 10 号文档的实机测试结果。
