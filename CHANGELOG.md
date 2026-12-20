# 变更日志

本文件记录每个版本增量的变更内容与验证结果，格式参考 Keep a Changelog，版本号遵循语义化版本。
每个版本与一个 Git 附注标签一一对应，评审方式见 [CONTRIBUTING.md](CONTRIBUTING.md)。

## [未发布]

## [0.1.0-m0.0] 仓库基线与版本管理规范

### 新增
- `.gitignore`：排除文档、项目记录、调研资料、构建产物与运行时数据。
- `platform/`：Maven 多模块父工程与 `platform-core`、`platform-api` 两个模块的依赖清单（Spring Boot 3.3.5、JDK 21、Flyway、SQLite/PostgreSQL、Apache MINA SSHD、SNMP4J、jjwt、springdoc）。
- `README.md`、`CONTRIBUTING.md`、`CHANGELOG.md`、`VERSION`、`.gitattributes`。

### 验证
- 本增量不含可执行代码，未运行构建。
