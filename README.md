# Stayora · 客房分时区间资源调度平台

**项目状态（2026-12-03）：开发与整体验收已完成。** 当前版本业务/P02、F01–F19、P03/P04、部署、Postman、重建与持久化全部通过。[最终交付记录](docs/FINAL-DELIVERY-20261203-220726-512.md) · [机器报告摘要](docs/acceptance-evidence/20261203-220726-512/README.md)

面向自营多酒店的 Java 微服务后端，围绕**同一物理房间的时间区间预订**，实现附近酒店检索、日历查询、并发预占、支付退款、离店结算、优惠券与预订抽奖。

用户选择房型与日期，平台自动分配一间能覆盖整个入住区间的物理房间。项目重点是房态、订单、资金和营销在并发与故障下的一致性。支付、退款和结算采用可控模拟机构，并提供酒店预订 Web 前端；不包含第三方 PMS、真实钱包或商家分账。

## 导航

[前端界面](#前端界面) · [业务流程](#业务流程) · [核心设计](#核心设计) · [技术栈](#技术栈) · [代码结构](#代码结构) · [快速启动](#快速启动windows-powershell) · [接口与演示](#接口与演示) · [测试与验收](#测试与验收) · [常见问题](#常见问题) · [文档](#文档)

## 前端界面

以下截图按页面浏览顺序展示搜索区、酒店列表中段、列表底部和房型详情弹窗。酒店目录共 5 家，向下滚动可查看完整列表。

![Stayora 酒店首页与搜索区](docs/screenshots/stayora-hotel-ui.png)

![Stayora 酒店列表中段](docs/screenshots/stayora-hotel-list-middle.png)

![Stayora 酒店列表底部与页脚](docs/screenshots/stayora-hotel-list-bottom.png)

![Stayora 酒店详情与房型选择弹窗](docs/screenshots/stayora-hotel-detail.png)

前端位于 [`frontend/`](frontend/)。游客无需登录即可浏览 5 家演示酒店、房型和起价，并可按推荐、价格或名称排序。页面显示福州中心参考位置和酒店直线距离；点击“定位我的位置”并允许浏览器定位后，会按当前位置更新距离及推荐顺序。距离为直线估算，不代表驾车路线。

按下文启动后端并同步酒店目录后，在项目根目录运行：

```powershell
Set-Location .\frontend
python .\dev_server.py
```

然后访问 `http://127.0.0.1:5173`。

## 业务流程

**登录 → 搜索酒店 → 查询日历 → 选择房型与日期 → 预占物理房间 → 创建待支付订单 → 支付 → 到退房时间由运营确认离店 → 模拟结算。**

逆向链路覆盖主动取消、30 分钟未付自动关单、迟到扣款退款及预占异常补偿。有效支付后可抽奖，中奖权益在订单完成后生效，取消时撤销并回补库存。

![Stayora 项目业务总流程](docs/diagrams/stayora-flowchart/01-overview.png)

| 详细图 | 内容 |
| --- | --- |
| [下单与并发一致性](docs/diagrams/stayora-flowchart/02-booking.png) | 幂等登记、候选房间、Lua 预占、数据库校验与失败分支 |
| [订单状态与资金](docs/diagrams/stayora-flowchart/03-lifecycle.png) | 支付、取消、超时、退款与离店结算 |
| [营销与后台补偿](docs/diagrams/stayora-flowchart/04-marketing-recovery.png) | 奖品权益、可靠消息、巡检与归档 |
| [可编辑源文件](docs/diagrams/stayora-flowchart/stayora-flowcharts.drawio) | diagrams.net / draw.io 四页流程图 |
| [离线交互版](docs/diagrams/stayora-flowchart/stayora-project-flowchart.html) | 克隆后在浏览器打开；支持缩放、节点说明和导出 SVG，GitHub 本身仅显示源码 |

## 核心设计

| 问题 | 处理方式 |
| --- | --- |
| 区间冲突与连续多晚 | 一单整个区间使用同一物理房；半开区间 `[checkIn, checkOut)`，贴边不冲突；日期按 Asia/Shanghai 转为 14:00 入住、12:00 退房 |
| 并发防超订 | Redis Lua 原子校验全部日期片段后预占；MySQL RC 短事务锁物理房间保护行，再以当前读复查持久化占用 |
| 重复请求 | `(user_id, request_id)` 唯一登记并校验摘要；成功重放返回原单，处理中返回 202；写 HTTP 禁用自动重试 |
| 结果未知与补偿 | 每次候选尝试使用独立 token，明确回滚后精确释放；提交未知先查询，不因尝试超时误删有效订单占用 |
| 优惠券事务 | 营销侧管理模板和发券，预订侧管理用户券；建单与锁券、支付与核销同事务；取消按有效期返还或过期 |
| 支付与关单竞争 | 按订单锁内的数据库时间判定；最多接纳一笔正常扣款，迟到与额外扣款按流水补偿退款；完成后才结算 |
| 可靠异步处理 | 业务与 Outbox 同事务；RocketMQ 至少一次投递；消费记录与业务变更同事务，业务唯一键提供第二层幂等 |
| 日历读热点 | Caffeine → Redis cache → 有界回源；空值缓存、加载合并、随机 TTL、代次校验和失效通知；快照不代替下单校验 |
| 流量治理 | Sentinel 热点限流、熔断；查询最多一次瞬时异常重试，可返回有效旧快照；写请求明确失败或可查询的处理中状态 |
| 奖品与维护 | 唯一抽奖尝试、Lua 预扣与 DB 条件扣减；关单扫描、房态/资金/营销对账、受控重建、历史归档 |

订单状态为 `PENDING_PAYMENT → PAID → COMPLETED`；待支付可转 `CANCELLED` 或 `CLOSED_TIMEOUT`，已支付仅计划入住前可自助取消。首期没有独立入住登记状态及入住后的自助退款流程。角色为普通用户 `USER` 与运营 `OPERATOR`，同时校验订单和抽奖结果的用户归属。

## 技术栈

| 组件 | 项目基线 |
| --- | --- |
| Java / 构建 | Java 8（本地 Temurin 8u512）、Maven 3.9.16、Maven Wrapper 3.3.4 |
| Spring | Boot 2.6.13、Cloud 2021.0.5、Cloud Alibaba 2021.0.6.0 |
| 数据库 | MySQL 8.0.44、Connector/J 8.0.33、Flyway 8.5.13；持久化访问主要使用 Spring JDBC |
| 房态与缓存 | Redis 7.2.11，两实例隔离 state/cache；Caffeine 2.x |
| 消息 / 搜索 / 治理 | RocketMQ 4.9.4、Elasticsearch 7.17.29、Sentinel 1.8.6 |
| 认证 / 并发 | JWT HS256、Spring Security、BCrypt、LongAdder、有界线程池 |
| 部署 / 验证 | Docker Compose、JUnit、PowerShell、Postman、JMeter 5.6.3、Python 辅助分析 |

版本用于复现开发环境。Redis state 采用 AOF + `noeviction`，cache 使用 `allkeys-lru`，不保存权威库存。当前仓库启动不需要独立网关或注册中心。

## 代码结构

```text
Stayora/
├── pom.xml                         # 父工程、版本和 Java 8 构建约束
├── mvnw / mvnw.cmd / .mvn/          # Maven Wrapper
├── stayora-common/                 # 公共鉴权、追踪、流量治理、Outbox / MQ
├── user-service/                   # 用户、角色、JWT 登录及演示账号
├── hotel-service/                  # 酒店/房型/物理房、ES、日历、两级缓存
├── reserve-service/                # 核心预订与用户券
│   └── src/main/java/com/stayora/reserve/booking/
│       ├── BookingService.java     # 幂等与下单编排
│       ├── BookingPlacement.java   # 预占及正式提交
│       ├── BookingStore.java       # 订单与占用持久化
│       ├── OrderLifecycle.java     # 订单状态转换
│       ├── OrderEffects.java       # 释放、退款、结算后续动作
│       ├── RoomReconciler.java     # 房态对账
│       └── OrderArchive.java       # 历史归档
├── pay-service/                    # 模拟机构、支付/退款流水、结算、资金对账
├── marketing-service/              # 券模板、发券、抽奖、奖品库存
├── task-service/                   # 巡检调度、任务状态和告警
├── infra/                          # MySQL 初始化、MQ 配置和 Topic 脚本
├── compose.yml                     # 中间件与六个应用的部署配置
├── .env.example / .env.test.example # 开发与测试配置示例
├── scripts/                        # 分阶段回归、压测和故障检查入口
├── tests/
│   ├── postman/                    # 预订取消、运营离店集合
│   ├── perf/                       # JMeter 计划、负载生成与诊断
│   ├── faults/                     # 故障注入辅助文件
│   └── sql/                        # 数据一致性断言
└── docs/
    ├── api/                        # 分阶段接口、事件与验收约定
    ├── diagrams/stayora-flowchart/  # PNG / SVG / draw.io / 离线页面
    ├── acceptance.md               # 历次验收记录
    └── P01-HANDOFF.md              # 性能问题交接
```

各服务的 `src/main/resources/db/migration/` 保存 Flyway 迁移，`src/test/` 保存测试；预订与营销的 `resources/redis/` 保存 Lua。服务按 schema 和数据库账号划分所有权，跨服务使用 HTTP / MQ。

## 快速启动（Windows PowerShell）

### 1. 环境与克隆

需要 Git、**JDK 8**、Docker Desktop（Linux containers）和 Docker Compose v2，并能访问 Maven Central 与镜像仓库。建议给 Docker 分配至少 8 GiB 内存并预留镜像/数据空间，这是开发建议，不是压测资源基线。

```powershell
git clone https://github.com/xiaotian975/Stayora.git
Set-Location .\Stayora

# 改成实际安装的 JDK 8 路径。
$env:JAVA_HOME = 'C:\Program Files\Eclipse Adoptium\jdk-8.0.512.9-hotspot'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
.\mvnw.cmd -version
docker info
```

Wrapper 自动下载 Maven，无需单独安装。新克隆不包含本机 `.tools`，不要直接依赖 `use-stayora-tools.ps1`；该脚本仅适合已经准备项目内工具的机器。

### 2. 首次创建本机配置

已有 `.env` 时保留原配置；`.env` 已被 Git 忽略。

```powershell
if (Test-Path .env) { throw '.env already exists; keep the existing configuration.' }
Copy-Item .env.example .env
function New-StayoraLocalSecret {
    [Guid]::NewGuid().ToString('N') + [Guid]::NewGuid().ToString('N')
}
@(
    'STAYORA_JWT_SECRET=' + (New-StayoraLocalSecret)
    'STAYORA_CATALOG_SECRET=' + (New-StayoraLocalSecret)
    'STAYORA_PAYMENT_SECRET=' + (New-StayoraLocalSecret)
    'STAYORA_PROVIDER_SECRET=' + (New-StayoraLocalSecret)
    'STAYORA_DEMO_PASSWORD=' + (New-StayoraLocalSecret)
    'STAYORA_MQ_ENABLED=true'
    'STAYORA_ES_SEARCH_ENABLED=true'
    'STAYORA_HOTEL_CACHE_ENABLED=true'
    'STAYORA_TRAFFIC_ENABLED=true'
) | Add-Content -Encoding ASCII .env
(Get-Content .env) -replace '^STAYORA_PROFILE=.*$', 'STAYORA_PROFILE=dev,demo' |
    Set-Content -Encoding ASCII .env
```

四个独立密钥至少 32 字节，演示密码至少 12 字符且不超过 72 字节。示例数据库密码仅用于本机开发；进程环境变量会覆盖 `.env` 同名配置。

### 3. 构建与启动

```powershell
# Dockerfile 复制本次构建的 target/app.jar，不能只构建镜像而跳过 Maven。
.\mvnw.cmd -B -ntp clean verify
if ($LASTEXITCODE -ne 0) { throw 'Maven build failed' }

docker compose --env-file .env up -d --wait mysql redis-state redis-cache rocketmq-broker elasticsearch
docker compose --env-file .env exec -T rocketmq-broker sh /stayora/create-event-topics.sh
docker compose --env-file .env --profile apps up -d --build
docker compose --env-file .env --profile apps ps
Invoke-RestMethod http://127.0.0.1:18081/actuator/health
Invoke-RestMethod http://127.0.0.1:18083/actuator/health
```

应用首次运行执行 Flyway，等待健康接口为 `UP` 再继续。`demo` profile 初始化五家酒店、十条房型、十五间物理房，以及 `demo-user-a`、`demo-user-b`、`demo-operator`。三名用户的密码均取 `.env` 的 `STAYORA_DEMO_PASSWORD`，生产环境不要启用 demo。

### 4. 登录、同步目录与建立搜索索引

```powershell
$demoPassword = ((Get-Content .env | Where-Object { $_ -match '^STAYORA_DEMO_PASSWORD=' }) -split '=', 2)[1]
$body = @{ username='demo-operator'; password=$demoPassword } | ConvertTo-Json
$operator = Invoke-RestMethod -Method Post -Uri http://127.0.0.1:18081/auth/login `
    -ContentType 'application/json' -Body $body
$headers = @{ Authorization = "Bearer $($operator.accessToken)" }

Invoke-RestMethod -Method Post -Uri http://127.0.0.1:18082/operator/catalog/sync -Headers $headers
Invoke-RestMethod -Method Post -Uri http://127.0.0.1:18082/operator/hotels/search/rebuild -Headers $headers
Invoke-RestMethod -Uri http://127.0.0.1:18082/hotels/search -Headers $headers
```

目录返回 `APPLIED` 后再预订；`PROCESSING` 表示同步尚未完成。酒店主数据、预订侧房间目录和 ES 投影分别管理，首次启用必须同步/重建。

### 默认端口与停止

| 服务 | 本机地址 / 端口 |
| --- | --- |
| user / hotel / reserve | `http://127.0.0.1:18081` / `18082` / `18083` |
| pay / marketing / task | `http://127.0.0.1:18084` / `18085` / `18086` |
| MySQL | `13306` |
| Redis state / cache | `16379` / `16380` |
| Elasticsearch | `http://127.0.0.1:19200` |

发布端口仅绑定本机，可在 `.env` 修改。MQ 通过 Compose 内网访问；预订、支付内部接口使用容器内 18183、18184，不映射到宿主机。

```powershell
docker compose --env-file .env --profile apps logs --tail=100 reserve-service hotel-service
docker compose --env-file .env --profile apps down  # 停止并保留数据卷
```

修改源码后重新运行 Maven，再 `up -d --build`。数据库账号密码仅在空卷初始化时设置，修改 `.env` 不会自动更新已有 MySQL 用户密码。

## 接口与演示

业务接口携带 `Authorization: Bearer <accessToken>`，运营接口要求 `OPERATOR`；JWT 默认 30 分钟过期。

| 服务 | 接口示例 | 用途 |
| --- | --- | --- |
| 用户 | `POST /auth/login`、`GET /auth/me` | 登录、身份 |
| 酒店 | `GET /hotels/search?lat=26.0614&lon=119.3222&radiusKm=5` | 附近酒店 |
| 酒店 | `GET /room-types/101/calendar?startDate=...&endDate=...` | 日历快照 |
| 预订 | `POST /reservations` | 带 `Idempotency-Key` 提交房型与日期 |
| 预订 | `GET /reservation-requests/{key}`、`GET /orders/{no}` | 原请求结果、本人订单 |
| 预订 | `POST /orders/{no}/cancel` | 取消；退款可异步完成 |
| 支付 | `POST /orders/{no}/payment` | 创建或返回原支付单 |
| 营销 | `POST /orders/{no}/draw` | 有效支付后抽奖 |
| 运营预订 | `POST /operator/orders/{no}/checkout` | 到退房时间确认离店 |

导入 [预订与取消 Postman 集合](tests/postman/stayora.postman_collection.json)，填写集合变量 `demoPassword`，地址按本机端口设置，Runner delay 为 500 ms。集合串联登录、目录初始化、搜索、建单、模拟扣款与取消。创建支付单不等于支付成功。

[运营离店集合](tests/postman/operator.postman_collection.json) 另需提供已支付、且已到计划退房时间的 `checkoutOrderNo`。模拟机构扣款接口仅用于 demo/test；请求字段、状态码与事件见下方 API 文档。

完整发券、支付、抽奖、退款及离店结算剧本见 [演示与交付说明](docs/demo-runbook.md)。官方 Newman 的 155 项断言全部通过，容器删除重建后保留数据卷，业务记录与重建前一致；结果见 [Delivery 验收归档](docs/DELIVERY-20261203-174337-071-accepted.md)。

当前版本的故障专项和性能复验已全部完成：[最终交付记录](docs/FINAL-DELIVERY-20261203-220726-512.md) 汇总本轮结论，[验收矩阵](docs/acceptance-matrix.json) 的 F01–F19 全部为 `passed`。原始通过报告与历史失败记录均保留，当前状态以最终交付记录为准。

## 测试与验收

当前版本整体验收报告为 `wholeProjectAccepted=true`，源码、应用内容及原始报告已独立复核。

| 验收范围 | 实测结果 |
| --- | --- |
| 业务、并发与 P02 | Phase3 93 项、Phase7 178 项通过，包含不同请求竞争房间、同键幂等和支付营销闭环 |
| F01–F19 故障恢复 | 18 个补验专项、111 项检查通过；F17 由当前业务套件覆盖 |
| 数据一致性 | 10 项 SQL 不变量全部为 0，故障环境清理成功 |
| P01 下单正式验收 | 三轮均为 150 QPS；P99 为 80 / 616 / 1363 ms，满足 P99≤1500 ms；200 QPS 为压力测试点 |
| P03 日历缓存对照 | 关闭/开启缓存各三轮，均为 500 QPS；关闭 P99 为 17 / 17 / 15 ms，开启为 11 / 9 / 7 ms |
| P03 开启缓存命中率 | 99.4933% / 99.5089% / 99.5144%，正式稳态段零技术错误 |
| P04 治理与依赖故障 | 74 项实际部署检查通过 |
| 部署与交付 | 干净部署、Postman 155 项断言、保留卷重建、重启与持久化通过 |

P03 的正式性能窗口是预热后的稳态段。缓存关闭三轮预热分别记录 34 / 83 / 56 次技术错误，缓存开启预热均为 0；预热结果单独保留。固定配置、测试范围及原始报告见 [验收证据摘要](docs/acceptance-evidence/20261203-220726-512/README.md)。


### 构建与功能回归

```powershell
.\mvnw.cmd -B -ntp clean verify
.\scripts\verify-phase0.ps1
.\scripts\verify-phase1.ps1 -Phase7 -Verbose
.\scripts\verify-phase8.ps1 -Verbose
.\scripts\verify-phase1.ps1 -Delivery
```

脚本建立独立 Compose 环境并生成临时配置，通常结束后清理本轮资源，不要在其中保存业务数据。证据输出在被 Git 忽略的 `evidence/`。`verify-phase8.ps1` 调用阶段 3 与阶段 7 功能套件，通过不等于全部性能或交付工作完成。

### 性能与故障验证

```powershell
.\scripts\setup-phase8-tools.ps1
.\scripts\check-phase8-jmeter.ps1 -JMeterHome .\.tools\apache-jmeter-5.6.3
.\scripts\verify-phase8-perf.ps1 -JMeterHome .\.tools\apache-jmeter-5.6.3 -Scenario P01 -Smoke
.\scripts\verify-phase8-perf.ps1 -JMeterHome .\.tools\apache-jmeter-5.6.3 -Scenario P03 -Smoke
.\scripts\verify-phase8-traffic.ps1 -Verbose
```

性能辅助脚本需要 Python 3，确保 `python` 在 PATH 中。正式多轮压测与故障/重启检查按 [验收记录](docs/acceptance.md) 分别执行；短诊断和 Smoke 不算正式验收。

正式 P01/P03 运行使用 `-Rounds 3` 并省略 `-Smoke`；P01 的固定参数与 200 QPS 压力点命令见 [阶段标准](docs/P01-stage-policy.md)。完整收口入口为 `scripts/verify-final-acceptance.ps1`，用于持有已归档 P01/Delivery 基线证据的验收环境，细节见 [最终交接](docs/FINAL-ACCEPTANCE-HANDOFF.md)。新克隆可使用上面的独立业务、Delivery、性能与故障脚本复现各部分。

源码、脚本、交付文档和轻量机器报告进入 Git；逐请求 JTL、大型应用日志、构建产物及最终交付 ZIP 保存在被忽略的 `evidence/`。最终包的范围、文件名和校验方式见 [最终交付记录](docs/FINAL-DELIVERY-20261203-220726-512.md)。

## 常见问题

| 现象 | 检查 |
| --- | --- |
| `not a git repository`、找不到 Wrapper | 先切换到包含 `pom.xml`、`compose.yml` 的克隆根目录 |
| Java 版本校验失败 | 用 `.\mvnw.cmd -version` 核对实际 Java 8 与 `JAVA_HOME` |
| 密钥为空导致启动失败 | 完成本机 `.env` 初始化，启动显式使用 `--env-file .env` |
| 没有演示账号或酒店 | 启用 `dev,demo`，密码取本机配置，再同步目录与重建索引 |
| 日历有房但无法下单 | 日历是快照，且整段入住必须由同一物理房覆盖，以下单结果为准 |
| 支付后订单未立即变化 | 检查 Topic、MQ 开关、Outbox、消费日志及模拟回调结果 |
| Docker 不可达、端口占用 | 检查 Docker Desktop Linux 引擎、`docker info` 和 `.env` 端口 |

## 文档

- [项目原方案](项目方案.txt) / [执行方案](Stayora-execution-plan.md)
- [接口与事件契约](docs/api/initial-contracts.md)
- [登录、权限与目录](docs/api/phase1.md) / [下单并发](docs/api/phase2.md)
- [支付退款](docs/api/phase3.md) / [可靠消息与对账](docs/api/phase4.md)
- [优惠券](docs/api/phase5-coupons.md) / [抽奖](docs/api/phase5.md)
- [ES 检索](docs/api/phase6-search.md) / [日历缓存](docs/api/phase6-cache.md)
- [流量治理](docs/api/phase7-traffic.md) / [历史归档](docs/api/phase7.md)
- [最终交付记录](docs/FINAL-DELIVERY-20261203-220726-512.md) / [最终交接](docs/FINAL-ACCEPTANCE-HANDOFF.md)
- [机器报告摘要](docs/acceptance-evidence/20261203-220726-512/README.md) / [故障验收矩阵](docs/acceptance-matrix.json)
- [完整历史验收记录](docs/acceptance.md) / [P01 阶段记录](docs/P01-HANDOFF.md)
- [早期 README 与诊断历史](docs/development-history.md)（历史记录，启动以本页为准）
