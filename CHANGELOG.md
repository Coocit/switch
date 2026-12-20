# 变更日志

本文件记录每个版本增量的变更内容与验证结果，格式参考 Keep a Changelog，版本号遵循语义化版本。
每个版本与一个 Git 附注标签一一对应，评审方式见 [CONTRIBUTING.md](CONTRIBUTING.md)。

## [未发布]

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
