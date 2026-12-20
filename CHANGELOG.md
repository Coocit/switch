# 变更日志

本文件记录每个版本增量的变更内容与验证结果，格式参考 Keep a Changelog，版本号遵循语义化版本。
每个版本与一个 Git 附注标签一一对应，评审方式见 [CONTRIBUTING.md](CONTRIBUTING.md)。

## [未发布]

## [0.1.0-m0.5.1] 修复：拓扑页手工连线交互（web）

### 修复
- 拓扑页此前只能查看节点与连线，界面上无法把两台设备连起来（后端 `POST /api/v1/topology/links`、`PUT/DELETE /api/v1/topology/links/{id}` 已实现，但前端缺少交互入口，违反 15 号用户手册“设计人员可添加节点 / 连线（M0）”与 11 号文档 TC-TOPO-001）。本次补齐：
  - 工具栏新增“新增连线”按钮（需 `topology:design` 权限）：进入连线模式后依次点击源设备、目的设备，弹窗中填写可选的两端端口（≤64 字符）后创建手工连线；已选源设备高亮，按 Esc 或再次点击按钮取消；两台设备之间已存在手工连线时提示并阻止重复创建。
  - 点击画布上已有的手工连线可打开编辑弹窗：修改两端端口与状态（`active` / `inactive`）或删除连线（二次确认）；候选 / 自动发现连线暂只提示不可编辑。
  - 连线渲染增加透明加宽命中线，细连线也能稳定点中；选中连线高亮。
- 修正 `web/src/app/version.ts` 版本常量仍为 `0.1.0-m0.4` 的遗漏。

### 变更
- 根目录 `VERSION`、`web/package.json`、`web/package-lock.json`、`web/src/app/version.ts` 更新为 `0.1.0-m0.5.1`（边缘端无变更，保持 `0.1.0-m0.5`）。

### 测试
- 前端新增 `web/src/features/topology/linkHelpers.test.ts`（手工连线识别、无向查找已有连线、创建 / 更新请求体构造、端口长度校验，5 个用例）；`TopologyCanvas.test.tsx` 新增连线交互用例（连线模式点选端点、非连线模式保持选中设备、连线模式双击不进入详情、点击连线选中并高亮、未提供回调时不可点击，5 个用例）。

## [0.1.0-m0.5] 部署与安装、中心侧 SSH 隧道管理、模拟设备与端到端冒烟（deploy）

### 新增
- 部署脚本 `deploy/`：
  - `start-center.sh`：一条命令起后端 + 前端——按需构建 `web/dist` 与中心可执行 jar（源码更新自动重建，支持 `--port`、`--rebuild`、`--no-build`），以 `NETOPS_WEB_DIR` 指向前端目录启动中心，同端口提供页面与 API。
  - `scripts/install-center.sh` + `systemd/netops-platform.service` + `config/netops.env.example`：Rocky 8.7 离线安装（检查 Java 21、创建 `netops` 用户与 `/opt/netops` `/etc/netops` `/var/lib/netops`、生成随机 KEK / JWT / 初始管理员口令的 `netops.env` 权限 600、安装加固的 systemd 单元并启动、等待 `/api/v1/health` 返回 `db=up`）。
  - `scripts/build-offline.sh`：构建 `netops-platform-<版本>-linux-x64.tar.gz`（platform.jar + web/ + 安装脚本 + systemd 单元 + 配置示例）与 `netops-edge-<版本>-linux-x64.tar.gz`（linux/amd64 静态链接的 `netops-edge` 与 `netops-simdev`）及 `SHA256SUMS`。
  - `scripts/smoke-e2e.sh`：本机端到端冒烟（真实启动中心 jar + `netops-simdev` 50 台模拟设备 + `netops-edge collector`），经真实 API 完成登录、建站、生成注册令牌、导入 50 台设备、采集入库与校验；`--with-alarm` 追加停设备 2 分钟内告警与恢复自动转恢复态。
  - `README.md`：脚本用法、离线安装步骤、`ssh_tunnel` 站点配置与验证方式、已验证与未实机验证项。
- 中心同端口托管 Web 前端（`platform-api`）：`WebStaticConfig` 按 `netops.web.dir`（`NETOPS_WEB_DIR`）托管 `web/dist`，前端路由回退 `index.html`、缺失静态资源 404、`/api` `/internal` `/ws` 等接口路径永不回退；`SpaIndexController` 将 `/` 转发到 `index.html`；`AuthFilter` 对前端静态资源与 SPA 路由不做令牌校验；`application.yml` 关闭默认静态映射并支持 `NETOPS_PORT` / `NETOPS_DATA_DIR` 环境变量。
- 中心密钥存储与密钥管理接口：`SecretStore`（`secret://<键>` 引用、AES-256-GCM 加密、写入/覆盖/解析/删除/列表）；`V3__tunnel_site_token.sql` 为 `site_tunnel` 增加 `site_token_ref`；`/api/v1/secrets`（需 `setting:manage`，列表只返回引用 / KEK 版本 / 更新时间，审计只记引用不记明文）。
- 中心侧 SSH 隧道采集管理（`platform-core` `tunnel` 包）：`TunnelConfig` / `TunnelState` / `TunnelStatus`；`MinaSshForwarder`（Apache MINA sshd 2.14.0，SSH 公钥认证、强制主机指纹校验、心跳保活、本地端口转发）；`HttpsEdgeSyncClient`（经隧道调用 `https://127.0.0.1:<本地转发端口>/internal/v1/sync`，`X-Site-Token`，CA 证书链校验、不做主机名校验）；`TunnelManager`（按站点对账配置、建链、周期同步、`hasMore` 连续补传、失败降级 / 连续失败断开按 2、4、8… 秒退避重连、采集器登记心跳、时钟偏差检测与 `site.tunnel` 事件、凭据不进入日志与事件）；`TunnelBeansConfig`、`MonitorScheduler` 每周期驱动 `tick()`；站点接口支持 `siteTokenRef`，`/api/v1/sites/{id}/status` 返回 `tunnelStatus`。
- 前端：系统设置新增“密钥管理”页面（需 `setting:manage`；列表只展示引用 / KEK 版本 / 更新时间，写入或覆盖后明文不回显，删除二次确认）；站点表单新增 `siteTokenRef`；顶栏档位条旁显示当前站点隧道状态徽标，站点设置页显示隧道运行状态面板（状态、消息、队列积压、时钟偏差、建链 / 最近成功同步 / 下次重试时间、重连次数、最近入库统计）；订阅 `site.tunnel` 事件刷新站点状态。
- 边缘端：SNMP 凭据支持自定义 UDP 端口（`snmp.credentials.<ref>.port`，默认 161）；模拟设备 `netops-simdev`（Profile 目录加载与继承合并、50 台默认混合 Profile、SNMP v1/v2c Get/GetNext/GetBulk/Walk、控制口 up/down、设备台账清单导出，仅测试用）；`internal/buildinfo` 版本更新为 `0.1.0-m0.5`。

### 变更
- 根目录 `VERSION`、`web/package.json` / `package-lock.json`、`edge/internal/buildinfo` 更新为 `0.1.0-m0.5`；根 `README.md` 快速开始改为 `./deploy/start-center.sh`、冒烟与离线包脚本；`edge/README.md` 补充 SNMP 端口、`netops-simdev` 用法与隧道管理器说明。

### 测试
- `platform-core` 新增：`SecretStoreTest`（5）、`TunnelManagerTest`（10）、`MinaSshForwarderTest`（8，进程内 MINA sshd）、`HttpsEdgeSyncClientTest`（6，进程内 HTTPS）、`TunnelEndToEndTest`（3：`TunnelManager` → 真实 `MinaSshForwarder` → 进程内 sshd → 真实 `HttpsEdgeSyncClient` → 进程内 HTTPS 模拟采集器 `/internal/v1/sync` → `ResultIngestor` 入库；覆盖 `hasMore` 补传、时钟偏差超阈值、连续失败断开重连后恢复补传与幂等去重）；`MigrationTest` 更新为 3 个迁移。
- `platform-api` 集成测试新增：密钥管理（越权 403、引用/内容校验 400、密文存储、审计无明文、删除与 404）与隧道站点 `siteTokenRef` / `tunnelStatus`（未配置 CA 时为 `CONFIG_ERROR`）；静态托管（首页、资源、深链回退、缺失资源 404、接口 401/404 不回退）。
- `edge`：`TestBuildGoSNMPPort`、`TestSNMPCredentialPort`、`simdev_test.go`（Profile 加载合并与错误、默认 50 台构建、SNMP 端到端 Get/GetNext/GetBulk/Walk、community 与停机、控制口与清单、端口占用）。
- 前端：新增 `secrets.test.ts`（引用与内容校验、请求体构造、隧道状态语义映射），更新站点 / 令牌请求构造与档位状态测试夹具。

### 未包含 / 未实机验证
- `install-center.sh` 与 systemd 单元未在 Rocky 8.7 实机上执行（开发机为 Windows，无 systemd）。
- ssh_tunnel 全链路在进程内 MINA sshd 与模拟采集器 HTTPS 服务上验证，未在真实 Rocky 跳板机 + 真实 OpenSSH `sshd` + 真实 `netops-edge` 二进制之间联调；`jumpserver-nat01` 新端口映射、跳板机账号与 ACL 由用户侧提供。
- 厂商 OID 未在真实网络设备上 snmpwalk 校准；模拟设备数据仅用于链路与验收验证。
- PostgreSQL、双实例、反向代理 / TLS 终止（中心 443）未包含在 M0；SQLite 为当前唯一存储。


## [0.1.0-m0.4] Web 前端骨架（web）

### 新增
- 前端工程 `web/`（React 18.3 + TypeScript 5.9 strict + Vite 5.4 + Ant Design 5.29 + ECharts 5.6 + @tanstack/react-query 5 + react-router-dom 6），`npm run dev` / `typecheck` / `test` / `build` / `preview` 脚本与 Vitest + jsdom + Testing Library 测试配置。
- 共享层 `src/shared/`：接口类型（与 `platform-api` 契约对应）、请求封装（统一信封解析、`Authorization: Bearer`、`ApiError` 含 `traceId` / `retryAfterSec`、401 回调、网络错误中文文案、`describeError`）、登录态（JWT 存 `localStorage`，启动时 `/api/v1/auth/me` 校验）、WebSocket 客户端（`/ws?token=`，指数退避 1s–30s 重连、事件解析）与 `useWsEvents`、时间/字节/速率/时长格式化（按站点时区）、语义色与状态映射、`StatusBadge`、`EChart`（SVG 渲染器，尺寸自适应，卸载释放）、`SecretOnceModal`（一次性凭据明文展示，勾选“我已保存”后方可关闭，提供复制）。
- 主框架 `src/app/`：路由与路由守卫（`RequireAuth`、`RequirePermission`、403 说明所需权限、404、后续里程碑占位页）、主题（主色 `#1565C0`）、站点上下文（站点切换与本地记忆）、顶栏（产品名、站点切换、档位状态条、全局搜索、告警铃铛、WebSocket 连接状态、用户菜单）与按权限过滤的侧栏、档位状态条（交易保护时段常驻蓝色“交易保护中（至 15:00）”，其余显示档位与下次切换时间）、WebSocket 事件分发（`device.status`、`alarm.raised`、`alarm.recovered`、`topology.changed`、`task.progress`、`site.slot` 触发对应查询刷新与新告警提示）。
- 页面：登录页（错误说明与追踪号）；拓扑页（M0 最小 SVG 画布：状态着色节点、已确认实线 / 候选虚线、可选端口标签、区域底框、折叠计数徽标、滚轮缩放 / 拖拽平移 / 适应窗口 / 100%、双击进入设备详情；区域树筛选；自动网格布局）；设备列表（站点 / 类别 / 状态 / 关键字筛选、分页、详情抽屉含概览 / 端口 / 指标 / 告警 / 日志页签、新增与编辑、批量导入三步（粘贴清单 → dryRun 预检 → 确认导入）、删除确认）；监控曲线（CPU 使用率、内存使用率、温度、会话数等，1h / 6h / 24h / 7d，空值断线不补零，阈值虚线，按站点时区显示时间轴）；告警列表（状态 / 级别 / 站点 / 时间范围筛选、确认带说明、清除二次确认、告警时间线抽屉、关联指标跳转、交易时段保护提示）；审计记录检索（动作 / 对象类型 / 时间范围、偏移分页、展开查看前后值）；网络工具（ping / 端口连通性检查，M0 仅中心执行器）；系统设置（站点与采集器、生成采集器注册令牌、新建站点含 SSH 隧道参数；API 令牌列表 / 创建 / 吊销，明文仅创建时显示一次；关于页展示健康检查）。
- `web/README.md`：技术栈、命令、开发代理、目录结构、M0-4 范围与未包含项、安全说明、测试说明。
- 14 个测试文件共 71 个用例：请求层、WebSocket 重连与消息解析、格式化、状态映射、拓扑布局、导入解析、指标统计与图表配置、档位状态条、告警时间线、设备 / 站点 / 令牌请求构造、登录页、路由守卫、一次性凭据弹窗、拓扑画布。

### 变更
- 根目录 `VERSION` 更新为 `0.1.0-m0.4`。
- Vite 生产构建把第三方库拆分为 `vendor-react`、`vendor-router`、`vendor-query`、`vendor-antd`、`vendor-echarts`、`vendor` 独立分块（`manualChunks`），主业务包约 85 KB，ECharts 与 AntD 分块各约 1 MB，消除单包超 1.5 MB 的构建告警。

### 未包含 / 待校准
- 未实现生产静态托管、反向代理与“一条命令起后端 + 前端”的部署脚本（属 M0-5 `deploy/`）；当前前端通过 Vite 开发代理访问 `/api` 与 `/ws`。
- 未实现 3D 拓扑（Three.js）、TopN、大屏、用户与角色管理、交易日历与策略配置、通知渠道、存储配置、AI 运维等功能，对应菜单为占位页（M1 及之后）。
- 隧道（SSH `-L`）连接状态展示待中心侧 `TunnelManager`（M0-5）提供数据，设置页当前仅有文字说明。
- 未在真实浏览器 / 无头浏览器中执行端到端测试，未连接真实中心服务做浏览器联调；页面行为由组件单元测试、纯函数测试与类型检查覆盖。
- 前端不负责档位判定与交易时段保护策略，仅展示后端 `SiteStatusView` 返回的档位并做界面提示。

### 验证
- `npm run typecheck`（`tsc -b --pretty false`）：首次即通过，无类型错误。
- `npm test`（`vitest run`）：14 个测试文件、71 个用例。首次运行 68 通过、3 失败（均为测试样例问题：指标 Tooltip 时间戳期望少算 1 秒；拓扑画布两个用例在同一用例内重复渲染未卸载导致断言串扰），修正测试后 71 个全部通过。
- `npm run build`（`tsc -b && vite build`）：首次构建成功但有单包 2.46 MB 体积告警；增加 `manualChunks` 后重新构建成功，产物 `dist/index.html`、`dist/assets/index-*.css`（3.13 KB）、`index-*.js`（85.03 KB）、`vendor-react`（144.45 KB）、`vendor-antd`（1,087.21 KB）、`vendor-echarts`（1,033.73 KB）、`vendor-query`（36.50 KB）、`vendor-router`（19.22 KB）、`vendor`（50.00 KB），无告警。
- 未实机验证：真实浏览器渲染与交互、与真实中心服务的登录 / 接口 / WebSocket 联调。

## [0.1.0-m0.3] edge Go 边缘端与内部请求 gzip 解压

### 新增
- Go 边缘端模块 `edge/`（`github.com/coocit/switch/edge`，Go 1.22）：单文件二进制 `netops-edge`，子命令 `collector` / `agent` / `install` / `uninstall` / `upgrade` / `version`。
- `internal/protocol`：内部协议类型（统一信封、`job/v0`、`result/v0`、注册/心跳/结果/同步、隧道同步、Agent 指标与注册应答），字段与中心 `platform-api` 对齐，未知字段忽略。
- `internal/policy`：档位判定（TRADING / POST_CLOSE / STANDARD / NIGHT，与中心 `SlotPolicyService` 规则一致）、`SlotParams` 归一化与默认值、本地策略副本 `Store`（中心快照未过 `nextSwitchAt` 时优先，原子落盘，损坏文件改名 `.corrupt` 后回退默认）。
- `internal/queue`：本地断网缓存队列（分片 NDJSON 文件、`DedupID` 去重、容量 500MB / 保留 72h 淘汰、分片压实、`Pending` / `Ack` / `Enforce`、重启扫描恢复并跳过损坏行）。
- `internal/collector`：SNMP v1 / v2c / v3 执行器（get / walk / table，重试与线性退避，失败结果错误码 TIMEOUT / AUTH / UNREACHABLE / PARSE，消息截断 256 字符）；ICMP（udp4 / raw）与 TCP 探测及自动降级；按档位过滤操作的调度器（交易时段恒不允许 walk / table、同设备只调度一个作业、交易时段按最小请求间隔串行发起）；Runner 并发执行并入队。
- `internal/client`：direct 模式出站客户端（`/internal/v1/register|ping|heartbeat|results|sync`，采集器令牌头、`X-Trace-Id`、结果与同步请求体 gzip、单批 ≤1000 条、统一信封与 `APIError` 映射、TLS 1.2+ 可选 mTLS）；ssh_tunnel 模式回环 HTTPS 服务（仅 `127.0.0.1:8443`，恒定时间校验 `X-Site-Token`，未配置令牌拒绝全部请求，仅开放 ping / heartbeat / sync，其它路径 404，8 MiB 请求体上限，优雅关闭）。
- `internal/agent`：主机指标采样（CPU / 内存 / 负载 / 运行时长 / 磁盘 / 网络 / 进程 TopN，子项失败容忍）；采样策略（交易时段周期 [120,300] 秒并暂停进程 TopN；自身 CPU / 内存超过 `resourceLimit` 时周期翻倍并暂停 TopN）；上报客户端（gzip、`X-Agent-Id` / `X-Agent-Token`，401 时用注册令牌自动重新注册并重试）；8444 接入服务（mTLS `RequireAndVerifyClientCert`、站点级注册令牌、Agent 令牌只存 SHA-256 到 `agents.json`、保留最新指标快照）；身份文件 0600 原子读写。
- `internal/config`：`config.yaml` / `agent.yaml` 解析与校验；密钥引用解析（`secret://` 映射与环境变量 `NETOPS_SECRET_<KEY>`、`env://`、`file://`）；SNMP 本地凭据映射（`credentialRef` → 凭据，`default` 兜底，错误信息不回显密钥值）。
- `internal/installer`：systemd 单元生成（加固项 `NoNewPrivileges` / `ProtectSystem=strict` / `ProtectHome` / `PrivateTmp` / `RestrictAddressFamilies` / `LimitNOFILE=65536`，用户级单元去掉 `User/Group/Protect*`）；安装（目录、`msrm` 用户、二进制原子复制、单元、ICMP sysctl → setcap → 降级、SELinux `restorecon`、firewalld 放行 8444/tcp、`systemctl enable --now`）；卸载（默认保留数据与配置目录，`--purge` 清理）。
- `internal/upgrade`：人工离线升级（TRADING 档位拒绝、SHA-256 + Ed25519 验签且内置公钥为空时 fail closed、备份 `/opt/netops/prev/netops-edge.prev`、原子替换、`systemctl restart`、进程存活 + 可选健康端点连续稳定 2 秒、失败自动回滚、成功记录 `upgrade-record.json`）。
- `platform-api`：新增 `GzipRequestFilter`（顺序 `HIGHEST_PRECEDENCE + 5`），对 `/internal/v1/` 且 `Content-Encoding: gzip`（或 `x-gzip`）的请求解压后交给控制器；压缩体上限 8 MiB、解压后上限 16 MiB（超限 413 NOP-1001），非法 gzip 返回 400 NOP-1001，响应沿用统一信封并带 traceId；解压后对控制器隐藏 `Content-Encoding` 头。
- `edge/README.md`：子命令、配置、隧道回环服务与 Agent 接入协议、升级包格式、构建与测试说明。

### 变更
- `platform-api` 的 `/internal/v1/results` 与 `/internal/v1/sync` 现可接收边缘端发送的 gzip 压缩请求体（此前只接受明文 JSON）。
- `config.ValidateLoopbackAddr` 增加端口范围校验（1–65535），`127.0.0.1:99999`、端口 0 等非法值被拒绝。
- `installer` 的 ICMP 处理在写入 sysctl 配置前先检查 `sysctl` 命令是否存在，不存在时直接尝试 `setcap`。
- `cmd/edge` 的 SNMP 会话工厂改为包级变量 `snmpFactory`，便于端到端测试注入假实现；`agent/reporter.go` 清理占位导入。

### 未包含 / 待校准
- 未实现 Syslog（UDP 514）与 SNMP Trap（UDP 162）接收解析（`internal/syslog`、`internal/trap`，属 M2）。
- 未实现中心侧隧道管理器 `TunnelManager`（Java，SSH `-L`），`ssh_tunnel` 站点尚未与真实中心完成隧道联调（属 M0-5）。
- 未实现 Windows 服务安装（`install --role agent` 仅支持 systemd）。
- 未在真实网络设备上执行 SNMP 采集，未在 Rocky 8.7 实机上验证安装脚本的 systemd / SELinux / firewalld / setcap 路径；以上仅通过单元测试、模拟中心（httptest）、模拟 SNMP 与假命令执行器验证。
- 隧道模式 `jobs` 为完整快照语义（空数组清空作业表）；升级包签名格式（`<pkg>.sig` 为 Base64 Ed25519 签名、`SHA256SUMS` 为 `<hex>  <文件名>`）为本增量自定，待写入部署手册修订。

### 验证
- `go vet ./...`（`edge/`）：无告警。
- `go test ./...` 与 `go test -race ./...`（`edge/`）：9 个含测试的包共 103 个顶层用例、118 个子用例，合计 221 个全部通过（0 失败、0 跳过）。
- `mvn -B test`（`platform` 根目录）：platform-core 102 个用例、platform-api 41 个用例（含 `GzipRequestFilterTest` 10 个、`PlatformApiIntegrationTest` 18 个端到端用例），合计 143 个全部通过，BUILD SUCCESS。
- 端到端（进程内）：`cmd/edge` 以 httptest 模拟中心验证 direct 模式「注册 → 心跳取作业 → 假 SNMP 执行 → 本地队列 → gzip 上报 → 确认出队」；以真实 TLS 证书验证 ssh_tunnel 模式回环服务「站点令牌认证 → 下发策略与作业 → 同步应答带回结果并出队」；以真实 mTLS 握手验证 8444 接入「无证书 / 非受信任 CA 握手失败、受信任证书成功」。
- 未实机验证：真实 SNMP 设备、真实中心 + 真实 SSH 隧道、Rocky 8.7 安装与升级（systemctl / SELinux / firewalld / setcap / 健康检查回滚）。

## [0.1.0-m0.2] platform-api 接口层与内部采集协议

### 新增
- 数据库迁移 `db/migration/V2__collector_auth.sql`：`collector` 增加 `token_hash`（唯一索引）与 `last_ip`。
- 采集器鉴权与调度（platform-core）：`Hashing`（SHA-256、随机令牌、恒定时间比较）与 `CidrMatcher`；`CollectorService`（一次性注册令牌只存摘要、注册换取长期令牌、鉴权与吊销、心跳、超时离线标记、列表按站点与状态过滤）；`JobDispatcher` 按站点档位编译并下发全部 `job/v0` 作业（作业 ID `j-<deviceId>`）。
- 离线监测 `MonitorService`：超过离线阈值判定离线并发布 `device.status` 与离线告警（HA 组按组去重、组内 P1、备机不判定），上线时补写 `offline_event` 并恢复告警；`detectSlotChanges` 档位切换发布 `site.slot`（首次只记录不推送）；已恢复告警归档。
- 结果入库 `ResultIngestor`：`result/v0` 校验（协议、站点归属、设备存在、collectedAt）、标量/端口 walk/接口表入库、派生指标、幂等判重、错误结果不更新在线状态、离线设备上线恢复。
- 告警状态机 `AlarmService`：pending/active/acked/recovered/cleared，同一 dedup_key 只允许一条未关闭告警，确认周期，已恢复告警保留 24h 自动归档，发布 `alarm.raised` / `alarm.recovered`。
- platform-api 运行时：SQLite 数据源（WAL、外键、busy_timeout，连接池上限 1）、开发模式自动生成 KEK 与 JWT 密钥文件、初始管理员 admin、OpenAPI 文档。
- 认证与权限：JWT（HS256，默认 8 小时）、`nop_` API 令牌（只存 SHA-256、吊销、过期、QPS 令牌桶限流 429 + Retry-After）、登录 IP 名单（专属规则优先、支持 CIDR 与 X-Forwarded-For）、四角色 RBAC 与站点数据范围、统一响应 `{code,message,data,traceId}` 与错误码、`X-Trace-Id` 追踪。
- 对外接口 `/api/v1`：认证（登录/退出/当前用户）、令牌管理、站点管理与状态、采集器列表、设备台账（CRUD、批量导入 dryRun/正式、端口、指标序列分桶聚合）、HA 组、拓扑（节点坐标、连线）、告警（列表/确认/清除）、记录检索（audit）、工具（ping、TCP 端口探测）、健康检查。
- 内部采集接口 `/internal/v1`：ping、register、heartbeat、results、sync。
- WebSocket `/ws?token=`：握手认证，按站点范围与主题权限过滤推送事件。
- 调度器 `MonitorScheduler`：周期执行档位切换检测、离线判定、告警归档、采集器心跳超时标记离线，可配置开关。

### 变更
- 告警状态在数据库中使用小写（`AlarmState.code()`），与 `alarm_event.state` CHECK 约束一致。
- `platform-api` 只保留接口层与运行时装配，领域逻辑全部位于 `platform-core`。

### 未包含 / 待校准
- 未实现 `TunnelManager`（SSH 隧道本地端口转发），隧道站点仅保存配置，计划随 M0-3/M0-5 提供。
- 未实现用户管理、系统设置等其余对外接口，按里程碑在后续增量提供；记录检索目前仅支持 `audit`。
- 调度器默认 5 秒周期在集成测试中关闭，由测试直接调用领域服务；后台线程的真实时序未在自动化测试中覆盖。

### 验证
- `mvn -B test`（platform 根目录）：platform-core 102 个用例、platform-api 30 个用例（13 个单元测试 + 17 个端到端集成测试），共 132 个全部通过（0 失败、0 错误、0 跳过）。
- 集成测试以随机端口真实启动 Spring Boot（临时 SQLite 数据目录、关闭调度器），覆盖健康检查、认证与登录 IP 名单、API 令牌与限流、站点/设备/HA 组/拓扑、采集器注册与心跳、结果入库与指标聚合、离线告警状态机、RBAC 与站点范围、审计、工具、WebSocket 推送与过滤、站点删除保护。
- 未实机验证：未连接真实采集器（Go 边缘端尚未开发）与真实网络设备；未在 PostgreSQL 上运行迁移；未用浏览器客户端验证 WebSocket；未验证 SSH 隧道。

## [0.1.0-m0.1] platform-core 核心域基础

### 新增
- 数据库迁移 `db/migration/V1__init.sql`：35 张业务表（组织与权限、站点/采集器/隧道、设备/拓扑、采集/指标/日志/告警、日历与策略）及初始数据（四角色权限、默认交易时段策略、离线阈值设置）。
- Profile：`profiles/*.yml` 8 个定义（generic-snmp、huawei-vrp、h3c-comware、ruijie-rgos、cisco-ios、fortigate-common、fortigate-110f、fortigate-110f-v7-6）；支持 `common → 型号 → 版本` 继承合并、`disable` 屏蔽父层对象、按 sysObjectID / sysDescr / 型号 / 固件版本匹配与兜底。
- 作业编译 `JobCompiler`：按 06 接口 `job/v0` 输出 get / walk / table 操作；交易时段仅保留标量指标且一律不生成接口表 table 操作；采集周期按档位与是否核心设备取值。
- 派生指标计算 `DerivedCalculator`（percent_of / percent_of_sum / ratio / sum / diff）。
- 交易时段：`TimeSlot`（TRADING / POST_CLOSE / STANDARD / NIGHT）、`SlotPolicyService` 档位判定与下次切换时间、`TradePolicy` 时间顺序校验、`SlotParams`、`JdbcTradeCalendarService`（无记录按周末规则）。
- 凭据加密 `SecretCipher`：AES-256-GCM，密文格式 `v1:<kekVersion>:<base64(iv||ciphertext||tag)>`。
- 进程内事件总线 `EventBus` 与 6 个 WebSocket 主题常量（`Topics`）。
- 审计服务 `AuditService`：只追加，按站点、用户、动作、对象、时间范围检索。
- 通用约定：错误码 `ErrorCodes`、`ApiException`、ID 生成 `Ids`。

### 变更
- `platform-core` 增加 `flyway-core`、`jackson-databind` 依赖。

### 未包含 / 待校准
- 锐捷 CPU / 内存 / 温度私有 OID、FortiGate `fgHaStatsTable` 列 OID 尚未经实机 snmpwalk 校准，Profile 中未写入，不臆造。
- 交易日历未内置具体节假日数据，年度休市安排需管理员导入维护。

### 验证
- `mvn -B -pl platform-core test`：69 个用例全部通过（0 失败、0 错误、0 跳过）。
- 未实机验证：未在真实网络设备上执行 SNMP 采集；未在 PostgreSQL 上运行迁移（V1 为 SQLite 兼容脚本）。

## [0.1.0-m0.0] 仓库基线与版本管理规范

### 新增
- `.gitignore`：排除文档、项目记录、调研资料、构建产物与运行时数据。
- `platform/`：Maven 多模块父工程与 `platform-core`、`platform-api` 两个模块的依赖清单（Spring Boot 3.3.5、JDK 21、Flyway、SQLite/PostgreSQL、Apache MINA SSHD、SNMP4J、jjwt、springdoc）。
- `README.md`、`CONTRIBUTING.md`、`CHANGELOG.md`、`VERSION`、`.gitattributes`。

### 验证
- 本增量不含可执行代码，未运行构建。
