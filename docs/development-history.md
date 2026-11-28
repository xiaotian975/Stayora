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
## 阶段 8 回归与演示

**新会话交接入口：[P01-HANDOFF.md](docs/P01-HANDOFF.md)。** 最新容器负载尝试 `diagnostic-P01-20261121-173035-432` 因 Docker 可执行路径解析为两个元素而未启动压测，没有新的 JTL 或 P99；本轮已清理。现改为只选择首个 `docker.exe`，真实 PS5.1 子进程启动验证通过，证据为 `container-launch-fix-20261121-173803-578`；修复后的容器负载仍待执行。

最新 24 连接诊断为 `diagnostic-P01-20261121-165409-481`：8000 笔全部成功、订单关联完整、十项不变量为零，死锁和锁超时均为零；30 秒采样到达和完成均为 200 QPS，P50/P95/P99 为 109/886/1050 ms。连接等待峰值由 18 降到 11，但预订库平均 COMMIT 从 20.54 ms 升到 26.60 ms，P99 没有明显改善；停压快照有 3128 条 Outbox 待处理（诊断未执行 90 秒排空等待）。四份 SQL 快照和四份线程栈已采集，清理退出码 0。P01 仍未通过，默认连接池仍为 16。

将本轮 836 笔超过 150 ms 的方法日志与 HTTP 日志关联后，客户端平均约 511.52 ms，服务端过滤器内约 197.77 ms；过滤器之外的平均差值约 313.74 ms，包含传输、请求分派、排队等，不能全部归为数据库或网络。完整 8000 笔服务端 POST 201 日志包含预热，P99 为 416 ms，不能与仅采样阶段的客户端 P99 直接等同。分析见最新目录 `batch-analysis.json`。

下一步对照负载位置：`./scripts/verify-phase8-perf.ps1 -JMeterHome ./.tools/apache-jmeter-5.6.3 -Scenario P01 -Diagnostic -ContainerLoad -MarketingPort 48085 -ReservePoolSize 24 -ReserveHeapMiB 192 -ReserveHttpThreads 32`。业务代码和本轮 24 连接预算不变，JMeter 在独立容器内直接请求 `reserve-service:18083`；复用本轮预订服务的镜像 ID，只读挂载工具，负载 JVM 仍为 128/512 MiB、200 线程，容器上限 1 GiB。宿主机仍负责环境和指标采集。该模式同时改变负载进程的网络、CPU 和内存位置，差异不能只归因于端口转发；仅用于诊断，禁止用于正式验收。新的容器模式尚未实跑，本地配置/启动夹具、实际 JMeter 计划加载、Groovy 和原生默认兼容检查通过，证据为 `container-load-check-20261121-171220-323`。业务代码未再改，无需重复 259 项真实回归。正式标准保持不变。

此前批量写入诊断 `diagnostic-P01-20261120-162040-101` 已完成：营销服务宿主机端口 48085 可用，8000 笔请求全部成功、订单关联完整、十项不变量为零，死锁和锁超时均为零。30 秒采样的到达与完成均为 200 QPS，P50/P95/P99 为 80/801/1013 ms，P01 仍未通过。已采集五份 SQL 快照和五份预订线程栈；停压快照 Outbox 已为空，清理退出码 0。该次属于诊断，不计为正式性能验收。

三条订单 Outbox 事件的批量写入已在实际负载中生效：相对前轮 `124434-893`，采样窗口的 INSERT 从 23994 次降为 7999 次，预订库时间查询从 75583 次降为 59591 次；快照含预热和后台工作，计数不是原子审计结果。全模块构建、58 项单元测试、六个运行包一致性检查和 Phase3 89 项、Phase7 170 项真实回归均已通过。但尾延迟尚未改善，当前线程快照仍显示 JDBC 提交和连接获取等待；不能把 SQL 减少直接等同于 P01 通过。分析见该诊断目录的 `batch-analysis.json`。

前轮 `155029-247` 的 Windows 端口 58085 绑定失败已通过 `-MarketingPort 48085` 绕开，替代端口的 Compose、健康检查和指标采集均已实跑验证。预检在构建前检查本轮所需端口；检查后到 Docker 启动前仍存在端口被占用的时间窗口。

本轮复现命令为 `./scripts/verify-phase8-perf.ps1 -JMeterHome ./.tools/apache-jmeter-5.6.3 -Scenario P01 -Diagnostic -MarketingPort 48085 -ReserveHeapMiB 192 -ReserveHttpThreads 32`，已执行完成。当前保留结果分析，不将重复执行同一命令视作修复；正式性能标准保持不变。前一轮 JFR 与恢复结果仍保留在 `124434-893/flight-profile`。

`perf-P01-20261119-133838-036` 已完成 1 ms MySQL 组提交等待试验，参数生效但本轮性能未改善，P01 仍未通过。业务端口线程上限为 32，内部端口为 200；此前双连接器汇总指标的误判已修复。

在项目根目录的 JDK 8 PowerShell 中运行 `./scripts/verify-phase8.ps1 -Verbose`。脚本创建独立 Compose 环境，先回归阶段 2、3，再执行阶段 4–7 和新增的一致性/重启检查。日志汇总保存在 `evidence/phase8`。运行过程中需要 Docker Engine 和 Maven 仓库访问。

最新 P01 证据为 `perf-P01-20261119-133838-036`：预热 12000 笔和正式 36000 笔全部成功，订单关联完整、十项不变量为零，MySQL 死锁和锁超时均为零；到达 196.51 QPS，P50/P95/P99 为 71/982/1994 ms，Outbox 从 42288 条降到 9344 条，停压后 92.19 秒仍未排空，吞吐、P99 和排空未达标。已核验组提交等待为 1000 微秒、持久化双 1 且二进制日志启用；本轮未观察到收益，不将该参数列为成功优化。上一轮等待为零的 `130141-333` 为同样的到达 QPS、P99 1814 ms、停压后剩余 8752 条。性能环境仍为 192 MiB 预订堆、32 个业务 HTTP 线程、16 个数据库连接、256 MiB Buffer Pool 和 1 GiB MySQL 内存。

P03 已完成缓存开关三轮对照，六组稳态均达到 500 QPS，正式共 540000 次查询全部成功；开启缓存 P99 为 7/7/8 ms、命中率约 99.50%。关闭组第二轮预热有 56 次错误，按原方案稳态口径六组均通过。P04 的 `p04-20261118-224207-883` 已通过 74 项部署故障检查，故障恢复后十项不变量均为零。Postman 集合放在 `tests/postman`，Runner 记录和结项材料尚未完成；历史结果与完整操作见 [验收记录](docs/acceptance.md)。

P04 可用 `./scripts/verify-phase8-traffic.ps1 -Verbose` 复现。它创建独立临时环境，通过测试代理注入超时、503、过期快照和上游提交后的响应丢失，记录实际内部请求次数，验证 429、熔断恢复、快照降级边界及写请求无自动重试。部署实跑已通过；测试采用受控的手动补偿，不替代后台调度或 P01 吞吐验收。

上一轮 `104151-068` 曾出现 16 次死锁，日志确认了酒店日历消费者批次间的 `calendar_revision` 加锁顺序问题。当前修复仅对可交换的日历事件按 `(hotel_id,room_type_id,event_id)` 排序；支付/订单消费者默认保持原顺序，MQ 确认顺序不变。小型真实 MySQL 锁回归 `calendar-lock-20261119-111953-288` 已通过：旧顺序强制复现一次死锁，新顺序下 100 对并发批次零异常，1604 个唯一事件的收据和 revision 总量完全一致，整批回滚、失败重试及幂等检查通过。该次全模块构建、48 项单元测试和六个运行包一致性校验也通过，可用 `./scripts/check-phase8-calendar-locks.ps1` 复现。

最新短诊断 `diagnostic-P01-20261119-145338-249` 已通过真实依赖的 Phase3 89 项、Phase7 170 项回归，8000 笔请求全部成功、订单关联完整、十项不变量为零，并采集四份线程栈和四次 SQL 快照。30 秒采样为 200 QPS、P50/P95/P99 435/1064/1249 ms，P01 延迟仍未达标。上一轮 `142253-327` 的短诊断 P99 为 920 ms，不能据此次批量改动宣布延迟改善。

批量发送已实测生效：17345 条消息对应 7934 次 SEND_OK 确认请求，平均 2.19 条/次。酒店/营销库提交次数由上轮 4805/4493 降至 2526/2432，消费收据插入从 4796/4472 增至 5481/5421；预订库仍有 26810 次 COMMIT，连接等待峰值仍为 19。修改减少了发送请求和消费者提交次数，尚未解决整体延迟。延迟关单单发、事件幂等、持久化双 1、资源预算和正式标准保持不变。全模块构建、54 项单元测试、六个运行包一致性检查及真实 MQ 回归均已通过。

独立提交探针 `commit-capacity-20261119-183218-948` 已完成：单连接 184.61 次事务/秒、提交 P99 8.95 ms；16 连接 1676.76 次事务/秒、提交 P99 16.29 ms，18969 次含预热更新的落库计数一致。服务器保持 256 MiB Buffer Pool、1 GiB 内存、持久化双 1、binlog 启用和零组提交延迟。该结果是单行小事务基线，不能直接换算为下单 QPS，也不足以将 P01 卡顿归因于存储能力不足。

业务诊断中发现无优惠券订单的空 `coupon_id` 会触发 Connector/J 参数元数据异常回退；现已显式绑定为 BIGINT。当前 Spring/Connector/J 实际实现的本地绑定探针验证了原写法连续三次异常回退、新写法无需元数据查询，并保留非空优惠券 ID。全模块构建、54 项单元测试和六个运行包一致性检查通过；尚无该改动的真实性能收益结论。

如需再次录制 JFR，可运行 `./scripts/verify-phase8-perf.ps1 -JMeterHome ./.tools/apache-jmeter-5.6.3 -Scenario P01 -Diagnostic -JvmProfile -ReserveHeapMiB 192 -ReserveHttpThreads 32`。仍执行 40 秒、8000 笔诊断负载，额外以 JFR 记录 CPU 样本、Socket 和线程等待，按 JTL 时间窗口生成 `flight-profile/summary.json`；构建和环境准备另计。录制只开启明确的性能事件，不采集环境变量、系统属性或进程命令信息。该选项只允许与 Diagnostic 使用，默认配置、正式负载和判定函数不变。当前机器已通过 Java 8 实际录制、解析和 PowerShell 5.1 配置验证；Linux 容器中的录制仍待实跑。

压测先运行 `./scripts/setup-phase8-tools.ps1`，再运行 `./scripts/verify-phase8-perf.ps1 -JMeterHome ./.tools/apache-jmeter-5.6.3 -Scenario P01 -Smoke`；P03 同样先冒烟。通过后去掉 `-Smoke` 执行正式三轮。P03 会分别测试缓存关闭和开启各三轮。脚本生成独立性能数据，保存 JTL、延迟/速率、SQL 断言、资源指标和服务日志；完整命令与目标见验收记录。
