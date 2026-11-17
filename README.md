# Stayora

Stayora 按入住至退房的时间区间分配物理房间。阶段 0 提供六个 Spring Boot 服务骨架、独立数据库、Compose 环境和验收脚本。业务流程从阶段 1 开始。

## 开发版本

| 组件 | 版本 |
| --- | --- |
| Windows 构建 | Temurin JDK 8u512、Maven 3.9.16、Maven Wrapper 3.3.4（only-script） |
| Spring | Boot 2.6.13、Cloud 2021.0.5、Cloud Alibaba 2021.0.6.0 |
| MySQL | 8.0.44、Connector/J 8.0.33、Flyway 8.5.13 |
| Redis | 7.2.11，房态实例采用 AOF 和 `noeviction`，缓存实例采用 `allkeys-lru` |
| 消息和检索 | RocketMQ 4.9.4、Elasticsearch 7.17.29 |

Wrapper 通过 Maven Central 下载并校验 Maven 发行版的 SHA-256，项目依赖也从 Maven Central 解析。镜像来自 Docker Hub 和 Elastic Registry。服务镜像运行 Temurin 8u512 JRE。阶段约定见 [项目执行方案](Stayora-execution-plan.md)，版本配套见 [Spring Cloud Alibaba 版本说明](https://sca.aliyun.com/en/docs/2021/overview/version-explain/)。

## 阶段 0 验收

在能连接 Docker Engine 和 Maven Central 的 Windows PowerShell 中，从项目根目录运行：

```powershell
.\scripts\verify-phase0.ps1
```

脚本在当前工作区加载项目内的 Temurin 8。新检出如通过系统安装 JDK 8，可设置 `JAVA_HOME` 和 `PATH`，脚本会使用系统 JDK。

脚本用 Maven Wrapper 构建六个服务并记录依赖树，启动独立的 `stayora-phase0-test` Compose 工程，检查 `/actuator/health`、`X-Request-ID` 和对应 JSON 日志。随后让容器内的 Java 客户端验证 Flyway 建表、MySQL 读写、两个 Redis 实例执行 Lua、RocketMQ 发收和 Elasticsearch 文档读写。冒烟重复执行使用固定探针，重启后以只读方式复查 MySQL、房态 Redis、RocketMQ 和 Elasticsearch。日志和容器资源用量保存在 `evidence/phase0/<时间戳>/`。

| 组件 | 开发端口 | 验收端口 |
| --- | ---: | ---: |
| MySQL | 13306 | 23306 |
| Redis 房态 / 缓存 | 16379 / 16380 | 26379 / 26380 |
| Elasticsearch | 19200 | 29200 |
| 用户、酒店、预订、支付、营销、任务 | 18081–18086 | 28081–28086 |
| RocketMQ NameServer / Broker | Compose 内部 9876 / 10911 | Compose 内部 9876 / 10911 |

发布端口绑定本机。需要调整验收端口时，复制 `.env.test.example`，修改端口并传入 `-EnvFile`。MySQL 首次使用空卷时创建六个 schema 和对应用户。修改数据库密码需要同步更新已有数据库内的账号配置。用以下命令停止验收环境并保留卷：

```powershell
docker compose --env-file .env.test.example -p stayora-phase0-test --profile apps down
```

## 本地开发

阶段 1 的登录、酒店目录和房态验收见 [阶段 1 API 与验收](docs/api/phase1.md)。直接启动用户、酒店和预订服务前，设置 `STAYORA_JWT_SECRET` 与 `STAYORA_CATALOG_SECRET`，每个密钥至少 32 字节。

阶段 2 的下单、房间预占、请求查询及并发验收见 [阶段 2 API 与验收](docs/api/phase2.md)。

```powershell
. .\use-stayora-tools.ps1
.\mvnw.cmd -B -ntp clean verify
docker compose up -d --wait mysql
docker compose --profile apps up -d --build user-service
Invoke-RestMethod http://127.0.0.1:18081/actuator/health
```

`docker compose up -d --wait` 启动全部中间件。按服务名启动时，Compose 只启动该服务及其显式依赖。六个应用复用公共日志与请求 ID 配置，各自拥有 Flyway 迁移目录。阶段 0 的实际迁移在 `reserve_db` 创建探针表。开发变量见 `.env.example`。API 和事件样例见 [接口约定](docs/api/initial-contracts.md)。
