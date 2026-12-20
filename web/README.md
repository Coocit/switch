# NetOps 网络监控平台 Web 前端（web）

本目录是 NetOps 监控平台（代号 NOP）的 Web 前端，对应里程碑 **M0-4（前端骨架）**。

## 技术栈

| 类别 | 选型 |
|------|------|
| 框架 | React 18.3 + TypeScript 5.9（strict） |
| 构建 | Vite 5.4 |
| UI | Ant Design 5（中文语言包） |
| 图表 | ECharts 5.6（SVG 渲染器） |
| 数据请求 | @tanstack/react-query 5 + 原生 fetch 封装（`src/shared/api/http.ts`） |
| 路由 | react-router-dom 6 |
| 测试 | Vitest 2 + jsdom + @testing-library/react |

## 常用命令

在 `web/` 目录下执行：

```bash
npm install        # 安装依赖（首次执行，生成 package-lock.json 与 node_modules）
npm run dev        # 启动开发服务器：http://localhost:5173
npm run typecheck  # TypeScript 类型检查（tsc -b）
npm test           # 运行单元测试（vitest run）
npm run build      # 类型检查并产出静态文件到 dist/
npm run preview    # 本地预览 dist/ 构建产物
```

## 开发代理

`vite.config.ts` 把浏览器请求转发到本机中心服务（platform-api）：

- `/api` → `http://127.0.0.1:8080`
- `/ws` → `ws://127.0.0.1:8080`（WebSocket `/ws?token=<jwt>`）

可通过环境变量 `VITE_API_TARGET` 覆盖目标地址，例如：

```bash
VITE_API_TARGET=http://192.168.10.20:8080 npm run dev
```

## 目录结构

```
web/
├── index.html
├── package.json / tsconfig.json / vite.config.ts
└── src/
    ├── main.tsx                    # 入口
    ├── app/                        # 应用外壳：Provider、路由、路由守卫、主题、站点上下文、档位状态条
    │   ├── App.tsx / router.tsx
    │   ├── AppLayout.tsx           # 顶栏（站点切换、档位状态条、全局搜索、告警铃铛、用户菜单、WS 状态）+ 侧栏
    │   ├── SiteContext.tsx / SlotBanner.tsx / guards.tsx / theme.ts / version.ts / styles.css
    ├── shared/                     # 跨功能共享层
    │   ├── api/                    # 类型定义（与 platform-api 契约对应）与请求封装
    │   ├── auth/                   # 登录态管理（JWT 存 localStorage，启动时 /auth/me 校验）
    │   ├── ws/                     # WebSocket 客户端（指数退避重连、事件分发）
    │   ├── components/             # StatusBadge、EChart、SecretOnceModal（一次性凭据展示）
    │   └── utils/                  # 时间/字节/速率格式化、语义色与状态映射、权限点文案
    ├── features/
    │   ├── login/                  # 登录页
    │   ├── topology/               # 拓扑页：SVG 画布、区域树、自动布局
    │   ├── device/                 # 设备列表、详情抽屉、新增/编辑、批量导入、端口表
    │   ├── metrics/                # 监控曲线（CPU/内存等）与指标查询
    │   ├── alarm/                  # 告警列表、确认/清除、告警时间线抽屉
    │   ├── logs/                   # 审计记录检索
    │   ├── tools/                  # 网络工具（ping / 端口连通性检查，M0 仅中心执行器）
    │   └── settings/               # 站点与采集器、令牌管理、关于
    └── test/setup.ts               # Vitest 全局初始化（jest-dom、matchMedia/ResizeObserver 兜底）
```

## M0-4 已覆盖范围

- 登录 / 退出；启动时用本地令牌调用 `/api/v1/auth/me` 恢复登录态；401 自动回到登录页。
- 主框架：站点切换（“全部站点”或具体站点）、档位状态条（交易保护时段常驻蓝色提示，至 15:00）、全局搜索（按名称/管理地址跳转设备列表）、告警铃铛、用户菜单、WebSocket 连接状态。
- WebSocket 实时事件：`device.status`、`alarm.raised`、`alarm.recovered`、`topology.changed`、`task.progress`、`site.slot`，收到后刷新对应查询并弹出新告警提示。
- 拓扑页：M0 最小 SVG 画布（节点按状态着色、已确认实线 / 候选虚线、可选端口标签）、区域筛选与折叠、缩放平移（滚轮 / 拖拽 / 适应窗口 / 100%）、双击进入设备详情。
- 设备：列表筛选与分页、详情抽屉（概览 / 端口 / 指标 / 告警 / 日志）、新增与编辑（凭据只允许 `secret://` 或 `cred://` 引用，编辑时留空不覆盖原值）、批量导入（粘贴清单 → 预检 dryRun → 确认导入）、删除确认。
- 监控曲线：CPU 使用率、内存使用率、温度、会话数等指标，1h/6h/24h/7d 时间范围；空值断线不补零；按站点时区显示。
- 告警：状态/级别/站点/时间范围筛选，确认（带说明）、清除，告警时间线抽屉，关联指标跳转。
- 审计记录检索、网络工具（ping / port-check）、站点与采集器（含生成采集器注册令牌）、API 令牌（创建时明文仅显示一次，需勾选“我已保存”后关闭；吊销确认）、关于页（健康检查）。
- 403（说明所需权限）、404 与后续里程碑占位页；菜单按权限点隐藏。

## M0-4 未包含（属后续里程碑）

- 生产静态托管、Nginx 反向代理与“一条命令起后端 + 前端”的部署脚本（M0-5 `deploy/`）。
- 3D 拓扑、TopN、大屏、用户与角色管理、交易日历与策略配置、通知渠道、存储配置、AI 运维等（M1 及之后，当前为占位页）。
- 隧道（SSH `-L`）连接状态的真实数据展示（M0-5 提供，当前设置页有文字说明）。
- 未在真实浏览器 / 无头浏览器中执行端到端测试，也未连接真实中心服务做联调验证；上述行为由单元测试与类型检查覆盖。

## 安全说明

- 登录令牌（JWT）保存在浏览器 `localStorage` 的 `netops.token` 键中，通过 `Authorization: Bearer` 头发送；WebSocket 通过查询参数 `token` 鉴权。
- 凭据类字段（设备 `credentialRef`、站点隧道密钥引用）只接受 `secret://` 或 `cred://` 引用，界面永不回显明文。
- API 令牌与采集器注册令牌的明文只在创建成功时展示一次，弹窗需勾选“我已保存此凭据，关闭后无法再次查看”后方可关闭。

## 测试说明

测试文件与被测模块同目录，命名为 `*.test.ts` / `*.test.tsx`。纯函数（格式化、状态映射、时间线、布局、导入解析、请求构造、WS 重连等）与关键组件（登录页、路由守卫、一次性凭据弹窗、拓扑画布）均有覆盖；jsdom 下 antd 所需的 `matchMedia`、`ResizeObserver`、`scrollIntoView` 已在 `src/test/setup.ts` 中兜底。
