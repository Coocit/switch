# NetOps 网络监控平台（NOP）

面向中型企业自建机房、IDC 与券商托管机房的网络监控平台，功能对标 MSRM3，采用独立实现。

平台由四部分组成：

| 目录 | 内容 | 技术栈 |
|------|------|--------|
| `platform/` | 中心平台（`platform-core` 核心域 + `platform-api` 对外服务） | Java 21、Spring Boot 3.3、Flyway、SQLite（起步）/ PostgreSQL（可选） |
| `edge/` | 边缘程序：采集器（collector）与主机代理（agent），单一二进制多子命令 | Go 1.22 |
| `web/` | Web 前端 | React 18、TypeScript、Vite、Ant Design 5、ECharts 5 |
| `deploy/` | 部署脚本、systemd 单元、离线包与验证脚本 | Shell、systemd |

## 当前阶段

| 里程碑 | 目标 | 状态 | 版本标签 |
|--------|------|------|----------|
| M0 框架期 | 工程骨架、数据模型、权限审计、设备台账、采集框架、5 类厂商 Profile、实时通道、告警框架、前端骨架、部署与样板链路 | 进行中 | `v0.1.0-m0.x` |

## 快速开始

前置条件：JDK 21、Maven 3.9+；Go 1.22+；Node.js 20+。

```bash
# 中心平台：构建并运行测试
cd platform && mvn -q test

# 启动中心平台（默认端口 8080，数据目录 ./data）
cd platform && mvn -q -pl platform-api -am spring-boot:run

# 边缘程序：构建与测试
cd edge && go test ./...

# 前端：安装依赖并构建
cd web && npm install && npm run build
```

## 版本管理与评审

仓库采用「主线 + 任务分支 + 增量标签 + 变更日志」的版本管理方式，详见 [CONTRIBUTING.md](CONTRIBUTING.md)，
每个版本增量的变更与验证结果记录在 [CHANGELOG.md](CHANGELOG.md)。

常用评审命令：

```bash
git log --oneline --first-parent main          # 按增量查看主线
git log v0.1.0-m0.0..v0.1.0-m0.1 --stat        # 查看某增量的全部提交
git diff v0.1.0-m0.0..v0.1.0-m0.1              # 查看某增量的代码差异
```

## 目录说明

```text
platform/             Java 中心平台（Maven 多模块）
edge/                 Go 边缘程序（collector / agent / install / upgrade / version）
web/                  Web 前端
deploy/               部署脚本、systemd 单元、离线包脚本
VERSION               当前版本号
CHANGELOG.md          变更日志（与 Git 标签一一对应）
CONTRIBUTING.md       开发与版本管理规范
```
