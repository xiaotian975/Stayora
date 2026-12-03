# Stayora P01 交接文档

更新日期：2026-12-03（北京时间）。项目根目录：`E:\Projects\Stayora`。本文件优先于 README、acceptance.md 中较早的“下一步”描述。接手后先查是否出现了更新的运行证据，避免重复已完成的执行。

## 0. 2026-12-03 当前入口（优先于下面历史步骤）

**P01 正式阶段验收已完成，固定配置三轮 3/3 全通过，不要再重复这组三轮。** 最新运行 `perf-P01-20261203-121255-722`；`acceptance-summary.json` 的 `formalPerformanceAccepted=true`。标准仍为 150 QPS±1%、P99≤1500 ms，200 QPS 为独立压力点。完整验收记录见 [P01 正式通过](P01-20261203-accepted.md)。

| 轮次 | 正式到达 QPS | 正式完成 QPS | P50 / P95 / P99（ms） | 判定 |
| --- | ---: | ---: | --- | --- |
| off-1 | 150.00 | 149.9778 | 43 / 60 / 80 | 通过 |
| off-2 | 150.00 | 149.9833 | 46 / 75 / 616 | 通过 |
| off-3 | 150.00 | 149.9667 | 48 / 659 / 1363 | 通过 |

- 108000 笔跨轮唯一请求全部直接成功；每轮 36000 笔完整订单关联，十项 SQL 不变量全为零，Outbox 排空和清理全部通过。81000 笔正式标签请求均已关联 trace。
- 三轮全部正式请求都在 180 秒窗口内起发，原起发时限检查通过；JMeter 与清理退出码均为 0。
- 通过配置：JMeter **400 发压线程**、128/512 MiB 堆；服务 HTTP **32**、Hikari **24**、堆 **192 MiB**、容器 **448 MiB**；MySQL **256/1024 MiB**、双 1 + binlog、commit delay 0；Redis pooled；用户/营销端口 48081/48085。400 是发压线程，服务端线程仍为 32。
- 显式参数为 `-JMeterThreads 400`；没有修改默认 0/profile 200 的行为。三轮 HTTP 在途峰值为 36/151/241，本次 400 线程承载了超过此前 200 上限的请求量，全部按计划发起。不能把所有延迟变化归因该单项调整。
- 已用归档的 workload.py 从 JTL 精确复算六份阶段报表，验证原始证据 SHA256 未改；完整复核在 `evidence/phase8/p01-acceptance-20261203/verification.json`，复现脚本为同目录 `verify-acceptance.py`。
- `113631-481` 为此前 200 发压线程下的 2/3 结果，第三轮晚 31 ms，保留失败。`112507-670` 为此前端口预检失败。`20261202-231207-198` 为修复定时器取整误差前的 0/3。旧结果均不改判，也不拼接为本次通过。

阶段标准及留档复现命令见 [P01-stage-policy.md](P01-stage-policy.md)。此次仅做结果核验和文档更新，不再修改参数、不重复可靠性回归。下面历史命令不作为当前执行指令；本记录只关闭 P01 验收事项，其他阶段按各自证据判定。

## 1. 历史交接记录（2026-11-21）

0. **事务分段诊断已完成**：`diagnostic-P01-20261121-205048-877/analysis.md` 与 `profile-analysis.json` 已给出结果；8000 笔均成功，采样 P99 966 ms，显式 commit 合计均值约 55.55 ms/请求、借连接约 24.85 ms/请求。Outbox 占预订 JVM 连接持有时间约 11.03%。有探针开销，不能计为正式性能通过。该轮已清理，不要再按“运行中”等待或原样重跑。`204329-531` 的 EOF 失败仍按原失败证据保留。

1. **容器内负载已完成，不要原样重复 32 线程诊断。** `diagnostic-P01-20261121-174609-713` 实际启动 JMeter，采样到达/完成 200/199.9 QPS，P50/P95/P99 为 89/901/1025 ms；8000 笔全成功、关联完整、十项不变量为零，清理退出 0。相对宿主机同配置 P99 1050 ms 没有明显下降。启动路径修复已获实跑验证。
2. **HTTP 32→64 单变量对照也已完成，未改善，不要继续加线程。** 最新 `diagnostic-P01-20261121-202330-447`：DB 池 24、堆 192 MiB、容器 448 MiB 不变；窗口到达/完成 195.8/195.03 QPS，窗口内 5874 笔、全部采样标签 6000 笔最终成功，P50/P95/P99 为 449/1371/1729 ms。8000 笔全成功、关联完整、十项不变量零，清理退出 0。连接 pending 采样峰值 43（32 线程为 9），获取连接 MAX 最大观测值约 1200 ms（原约 220 ms）；三份繁忙转储有 41/40/41 个业务线程等待连接。Outbox 检查时余 7608，等待上限为零，不是 90 秒排不空。
3. 历史会话（2026-11-21）的 `docker info --format '{{.ServerVersion}} {{.OSType}}'` 已成功（29.9.3 linux），不再受此前管道拒绝限制。**P01 至今没有正式通过。** 以下为已完成的 32 线程命令留档，不是要求接手后立即重跑。原验收标准不变。
4. **下一步先看最新目录的 `analysis.md`、`comparison-summary.json` 及原始 SQL/Java 证据，检查是否出现更新结果。** 后续保持 32 线程对照配置，不再无依据增加 DB/HTTP 并发；聚焦 `prepare` / `holdAndPlace` 的提交与连接持有、后台发布/消费对共享池和持久化的影响。下一次负载前应补能区分等待阶段的明确采集（如提交等待事件前后增量、连接使用时长）；没有新问题或采集理由时不原样重复负载。当前没有运行中的本轮诊断，两轮隔离 Compose 项目均已清理；未触碰 ShopPilot。

```powershell
Set-Location E:\Projects\Stayora
.\scripts\verify-phase8-perf.ps1 -JMeterHome .\.tools\apache-jmeter-5.6.3 -Scenario P01 -Diagnostic -ContainerLoad -MarketingPort 48085 -ReservePoolSize 24 -ReserveHeapMiB 192 -ReserveHttpThreads 32
```

这次业务代码没有再改，沿用已通过的 259 项真实回归，**不要加 `-VerifyReliability` 重复整套回归**。脚本本身仍会构建并验证当前运行包。负载为预热 10 秒、采样 30 秒，共 8000 笔、200 QPS；构建和环境准备另计。保留 24 连接是为了和最近一轮宿主机负载作对照，默认连接池仍为 16，并没有认定 24 是成功优化。32 线程容器诊断的 64 项 JUnit 与六包一致性检查再次通过，源文件快照对比业务源码未变。

## 2. 上一次启动失败与已验证修复

证据目录：`evidence/phase8/diagnostic-P01-20261121-173035-432`。

- 基础设施启动、应用启动均退出 0；预订镜像 ID 固定成功，目标配置为容器网络 `reserve-service:18083`。
- `off-1/load-launch.json` 的 `executable` **原来是两个元素的数组**：Docker Desktop 同时提供 `docker.exe` 和无扩展名的 `docker`，`Get-Command docker -CommandType Application` 返回了两个匹配。
- 数组被传给 `[string]` 的启动参数后变成拼接路径，`Start-Process` 报 `The system cannot find the file specified`，位置 `scripts/jmeter-process.ps1:26`。
- 没有 `load.jtl`，控制台和 stderr 文件为空；**不能把本轮算成性能测量或容器负载对照已完成**。
- `off-1/cleanup-result.json` 退出 0，本轮临时环境已清理，无需再次清理该项目。

修复位置：`scripts/verify-phase8-perf.ps1` 的 `RunLoad` 容器分支，现为：

```powershell
$executable = (Get-Command docker.exe -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
```

新增验证在 `tests/perf/check-container-load.ps1`：容器启动夹具要求传入单个实际存在的 `.exe` 路径；随后恢复真实 `Start-JMeterProcess`，真正启动 `docker.exe --version`，核对输出和退出码。后者不访问 Engine，也不启动容器。

**修复证据**：`evidence/phase8/container-launch-fix-20261121-173803-578/powershell51-checks.log`。六项检查均通过，包括真实 Docker CLI 子进程启动。后来 `diagnostic-P01-20261121-174609-713` 又完成真实容器内 JMeter 负载、退出 0，已补齐运行证据。

## 3. 最近的有效性能结果

所有下表短诊断均不是正式验收。SQL 摘要计数包含预热和后台工作，是非原子快照，不能替代业务数据审计。

| 目录（均在 evidence/phase8 下） | 关键结果 | 可得结论 |
| --- | --- | --- |
| `diagnostic-P01-20261121-202330-447` | 容器 JMeter、HTTP 64、24 连接；窗口 195.8/195.03 QPS；P50/P95/P99 449/1371/1729 ms；8000 笔最终成功且一致；Outbox 7608（等待上限 0 秒）；清理 0 | 最新有效诊断；窗口到达率及尾延迟均未达标，不采用 64 |
| `diagnostic-P01-20261121-174609-713` | 容器 JMeter、HTTP 32、24 连接；采样 200/199.9 QPS；P50/P95/P99 89/901/1025 ms；8000 笔成功、关联完整、十项不变量零；Outbox 检查快照为零；清理 0 | 首次有效容器内对照，尾延迟与宿主机相近，P01 未通过 |
| `diagnostic-P01-20261121-165409-481` | 宿主机 JMeter；24 连接实际生效；采样 200/200 QPS；P50/P95/P99 109/886/1050 ms；8000 笔成功、关联完整、十项不变量为零；死锁/锁超时 0；清理 0 | 最近宿主机有效负载，P01 未通过 |
| `diagnostic-P01-20261120-203822-756` | 宿主机、16 连接、组合事务；采样 200/200 QPS；113/949/1124 ms；8000 笔成功且一致；停压 Outbox 0 | 合并事务已通过真实回归，但尾延迟未改善 |
| `diagnostic-P01-20261120-162040-101` | 宿主机、16 连接，尚未合并预占/落单事务；200 QPS；80/801/1013 ms；Outbox 0 | Outbox 合并 INSERT 生效，但未解决 P99 |
| `diagnostic-P01-20261120-124434-893` | 宿主机、16 连接，启用 JFR；200 QPS；121/808/935 ms；8000 笔成功 | 已恢复 JFR；不能把原生 Socket 等待样本当 CPU 热点 |
| `perf-P01-20261119-133838-036` | 正式长度 48000 笔均成功且数据一致；到达约 196.51 QPS；P99 1994 ms；停压约 92 秒后仍余 9344 条 Outbox | 正式失败；1 ms MySQL 组提交延迟试验未成功，已恢复默认 0 |

### 24 连接对照的具体发现

- 等待连接的采样峰值从 18 降到 11，但预订库平均 COMMIT 从 20.54 ms 升至 26.60 ms，P99 仍约 1 秒。没有足够证据继续增大连接池。
- 停压快照还有 3128 条 Outbox。诊断的排空等待上限是 **0 秒**，不能说成“90 秒仍排不空”。
- 预热 2000 笔最终成功，但 10 秒窗口到达仅 178.6 QPS，未达到目标到达率；采样阶段 6000 笔均成功、到达和完成均为 200 QPS。
- cgroup 内存峰值约 448 MiB、112 次 max 事件、约 0.68 MiB 交换，无 OOM。Docker stats 的少量采样最高 94.78%，不能否定更高频的 cgroup 峰值。不要直接断言小量交换解释全部尾延迟。
- SQL 活跃快照共 48 条，其中 38 条在 COMMIT；这是重复采样，不是 48 个独立连接或精确耗时占比。
- 将 836 笔方法耗时超过 150 ms 的采样阶段请求按 requestId 关联：客户端均值 511.52 ms，服务端 HTTP 过滤器内 197.77 ms，方法本身 194.07 ms，过滤器之外差值约 313.74 ms。这包括分派、排队、传输及其他过滤器外工作，**不能全部归为网络或数据库**。
- 8000 条服务端 POST 201 日志包含预热，整体 P99 为 416 ms；它与只统计采样阶段的客户端 P99 1050 ms 不是同一总体，不能直接相减。

宿主机分析：`diagnostic-P01-20261121-165409-481/batch-analysis.json`，脚本为同目录 `analyze-p01-165409.py`。容器内 32 线程分析：`diagnostic-P01-20261121-174609-713/analysis.md`、`batch-analysis.json`、`boundary-analysis.json`，可复现脚本为同目录 `analyze-container-comparison.py` 和 `analyze-boundaries.py`。均为离线分析，不改业务。

HTTP 64 对照与两轮汇总：`diagnostic-P01-20261121-202330-447/analysis.md`、`batch-analysis.json`、`boundary-analysis.json`、`comparison-summary.json`，同目录另有 `compare-runs.py` 验证原始 JTL/关联/不变量/清理以及两轮环境差异。46 个源码快照 SHA256 一致，环境对象值仅 HTTP 上限不同。执行时间与宿主机活动未受控，不能以单次差值作严格因果证明。64 线程应用 cgroup 峰值 431.64 MiB、max/oom 事件零、所采交换零；预订库 COMMIT 均值 30.53 ms。SQL 和调用栈仍指向提交与连接占用，未支持继续增大并发。

### 容器内 32 线程补充发现

- 845 笔采样慢方法请求关联后的客户端/过滤器内均值为 643.62/208.04 ms。利用日志事件时间估计过滤器前 433.71 ms、结束后 1.87 ms；仅此慢方法子集、假设两容器时钟对齐，存在毫秒级取整误差，不能外推全部请求或把前段全部归为 Tomcat 队列。
- 6000 笔采样 Connect 均为 0，首字节后耗时均值 0.77 ms、P99 11 ms。数据不支持将约 434 ms 的差值主要归于请求结束后的同步日志输出。
- 预订 cgroup 峰值 425.79 MiB、max/oom 事件零、所采交换零，仍出现约 1 秒 P99；预订库 COMMIT 均值 23.96 ms，SQL 多次采到 binlog 提交等待。HTTP 栈有 commit/连接获取等待，指标曾 busy=32/32、pending=9；稀疏、非原子采样不能换算为耗时占比。
- 驱动 1 GiB 上限实际生效；5 次 stats 内存最高 49.39%，CPU 最高 294.99%（多核计数）。额外单次 cgroup 快照 max/oom/throttled 为零，有约 0.039 MiB 交换。记录不足以完全排除共享 CPU 调度竞争。
- Outbox 的零是停压后经过其他证据采集才检查的快照，不能表述为停压瞬间已为零或精确排空耗时。预热到达仅 192.1 QPS，不能说预热达标。

## 4. 容器内负载对照的实现与边界

目的：用相同 JMeter 计划、流量、CSV 和业务配置，进一步区分负载位置相关的延迟。它同时改变了负载机的网络和 CPU/内存位置，**即使明显变快，也不能只凭这一轮断言 Windows 端口转发是唯一原因**。

主要文件：

| 文件 | 职责 |
| --- | --- |
| `scripts/verify-phase8-perf.ps1` | `-ContainerLoad` 仅限 `-Diagnostic`；正式模式提前拒绝。生成配置、启动负载、采集证据、清理 |
| `tests/perf/container-load.ps1` | 增加 `perf-driver` 服务，固定镜像，读取和校验容器归属，按不可变 ID 清理 |
| `scripts/jmeter-process.ps1` | Windows 隐藏进程启动、参数引号、保持句柄以捕获退出码 |
| `tests/perf/stayora.jmx` | 域名现为 `${__P(host,127.0.0.1)}`；原生默认仍是 loopback，容器模式传 reserve-service |
| `tests/perf/check-container-load.ps1` | PS5.1 启动参数/路径、默认兼容、清理/镜像夹具与真实 Docker CLI 启动检查 |
| `tests/perf/LoadPlanHostProbe.java` | 真实 JMeter 计划加载和域名属性解析，无 HTTP 请求 |
| `tests/perf/PhaseBoundaryProbe.java` | 真实 Groovy 屏障、CSV 日期、POST 正文和响应断言的离线验证 |

运行方式和证据：

- 普通宿主机 JMeter 仍是默认；其启动参数及属性已和实际旧脚本比较，除显式 `host=127.0.0.1` 外一致。正式流量、判定函数和应用资源配置未改。
- 容器 JMeter 请求 `reserve-service:18083`；其余宿主机健康检查、指标采集仍照常进行。
- 应用启动后通过本轮 Compose 项目查出预订容器，再读取其 `.Image`，使用不可变镜像 ID。`pull_policy: never`，无需另拉 Java 镜像。Java ENTRYPOINT 被覆盖为运行 JMeter，不启动第二个预订服务。
- 负载 JVM 堆 128/512 MiB、200 线程，与宿主机设置相同；独立负载容器上限 **1 GiB**，无额外发布端口。应用预算和当前对照连接池 24 不变。
- 工具 `/jmeter`、脚本 `/perf` 只读；仅本次报告目录挂到可写 `/evidence`。Linux 路径的 CSV、JTL、Groovy 和阶段快照已单独处理。
- `driver-configuration.json` 记录位置和预算；`off-1/container-driver-image.json` 记录镜像来源；`off-1/load-launch.json` 记录实际命令。Docker stats 还会采集运行中的负载容器。
- 驱动正常退出后自动移除。异常清理先校验项目和服务标签，再按容器 ID 停止；不会按名字停止归属不明的容器。
- `captureSucceeded=true` 只代表诊断证据齐全；`formalPerformanceAccepted` 必须保持 false。不要把 `measurement.passed=true` 的功能判定当成正式性能通过。

初始本地检查：`evidence/phase8/container-load-check-20261121-171220-323`。真实 Docker Compose CLI 解析、Java 8/JMeter 计划加载、Groovy 阶段和断言、PS5.1 夹具通过；启动路径修复见第 2 节。后来 `diagnostic-P01-20261121-174609-713` 首次完成容器内完整短诊断，不能与正式长度验收混淆。

## 5. 已完成的业务优化与约束

不要把以下改动当成尚未实施，也不要未经证据随意撤销。

### 下单路径

1. `BookingStore.prepare`：READ_COMMITTED，登记请求并记录第一次房间尝试，**先提交**，保证进入 Redis 前已有持久化的请求及尝试令牌。
2. `BookingPlacement.place`：READ_COMMITTED 外层事务。`BookingHold.hold` 的 REQUIRED TransactionTemplate 加入它；维护行的 `FOR SHARE` 锁持续覆盖 Redis 预占和最终落单。
3. `BookingStore.place` 加入同一事务，先锁 `room_guard` 主键，再做当前冲突检查，订单/占用/Outbox 一起提交。不要改回 RR 的相邻房间范围锁行为。
4. 死锁必须先退出代理、回滚整个组合事务，再以相同尝试令牌重做 Redis 预占与落单。Lua 同令牌 HELD 重放不会增加占用。
5. SQL/Redis 不确定失败继续走原有查询、超时和补偿路径；不能返回假成功，不能删除维护锁来减开销。

正常路径的事务模型从 3 次提交降为 2 次。真实负载预订库 COMMIT 由 27784 降为 19789，证明合并生效；但删除的是不写订单数据的检查事务，不能换算为减少 8000 次 fsync。平均 COMMIT 分母也变了，不能把 13.77→20.54 ms 全部解释为写事务变慢。

### 消息、参数绑定和历史修复

- 三条创建订单 Outbox 事件使用 `appendBatch`：一次 DB 时间查询和一次多行 INSERT，6 次 SQL 往返变为 2 次，仍与订单共享事务。实际 INSERT 从约 24000 降到约 8000；P99 尚未因此达标。
- `BookingStore.place` 的空优惠券显式绑定 `SqlParameterValue(Types.BIGINT, ...)`，已消除 Connector/J 的空参数元数据异常回退。
- Outbox 发布器 4 个有界工作线程，队列 4；每次领取最多 8 条、租约 30 秒。普通消息已支持批量发送，512 KiB 预算；延迟关单仍单发，只在 SEND_OK 后确认。确认上一批与领取下一批已合并事务。
- 消费事务最多 8 条；日历消费者按 hotel/type/event 排序，其他有状态消费者保留顺序。消费者收据幂等、整批回滚和单条回退机制已有测试。
- 日历真实 MySQL 锁回归已通过：旧反向锁顺序可复现死锁，排序后 100 对并发批次及回滚/重放 revision 精确一致。
- 持久化必须保留 `innodb_flush_log_at_trx_commit=1`、`sync_binlog=1`、binlog 开启。组提交延迟默认 0；之前 1 ms 对照未成功。
- `BookingService` 分段日志已改为 `prepareMs` / `holdAndPlaceMs`，标记 `timingVersion=2`。组合段包含连接获取、Redis、SQL、提交及一次死锁重试；不能和旧 holdMs/placeMs 直接按段比较。

## 6. 已通过验证与未完成事项

| 验证/交付 | 状态与证据 |
| --- | --- |
| 全模块构建、单元测试 | 64 项 JUnit，0 失败/错误；业务最后修改时完整通过，之后仅改负载脚本；六个包一致性检查通过 |
| 合并事务验证 | `placement-transaction-20261120-164814-602`；16 项预订事务测试。内存事务资源和 Spring 代理模型不能代替真实 DB 锁测试 |
| 最新真实业务回归 | `20261120-203830-869/functional-results.jsonl`：Phase3 89、Phase7 170，合计 259 通过 |
| P03 缓存性能 | 六组稳态 500 QPS，总 540000 查询成功；开启缓存 P99 7/7/8 ms，命中约 99.50%。关闭组第二轮预热 56 次错误保留，按原稳态口径通过 |
| P04 故障恢复 | `p04-20261118-224207-883`：74 项受控故障检查通过，恢复后一致性正常 |
| 独立 MySQL 提交基线 | `commit-capacity-20261119-183218-948`：1 连接 184.609 tx/s、commit P99 8.95 ms；16 连接 1676.761 tx/s、P99 16.29 ms，18969 次含预热更新一致。单行小事务不等于订单 QPS，也不证明复杂负载没有 I/O 问题 |
| P01 正式验收 | **未通过** |
| 最终交付 | `tests/postman` 两个集合已有；Runner 记录和结项材料未完成 |

本历史节当时的 P01 标准为 200 QPS±1%、P99 <200 ms、预热 12000 笔 / 正式 36000 笔；已由 2026-12-02 用户确认的新阶段标准替代，当前以第 0 节和 `P01-stage-policy.md` 为准。原始失败记录保留，仍不能用短诊断替代正式结果。`docs/acceptance.md` 保留历史，无需接手后从头重跑。

## 7. 环境和操作注意

- Windows，PowerShell 5.1/7，Java 8；工具在 `.tools`。本次工作区 Git HEAD 短哈希 `f759287`，有大量阶段 8 修改和未跟踪文件，**不是干净仓库**。保留用户文件，尤其未跟踪的 `项目流程图`；不要 reset/clean 或覆盖现有改动。
- 本会话可读写项目，但不能写 `.git`；未代用户提交。先前用户正常终端可提交。证据通常被 gitignore 忽略，源码和交接文档后续需正常纳入用户的 Git 提交。
- Docker Desktop 在普通 PowerShell 可用；此前工具会话 Docker 管道曾被拒绝，本轮会话 `docker info` 和真实隔离负载均已成功。接手仍先看新证据，必要时只检查一次 Engine；CLI `docker --version` 和 `docker compose config` 成功本身不代表 Engine 可访问。
- 同机还有 ShopPilot 项目，**不要停止它的容器、不要全局 docker prune/down**。所有清理只针对当前 Stayora 唯一 Compose 项目。
- 原营销端口 58085 被 Windows 拒绝绑定，`-MarketingPort 48085` 已实跑解决。脚本有提前独占绑定检查，之后仍存在端口被别人占用的窗口。
- `rg` 在此前会话不可用；可用 `git grep`、`Select-String`。中文 Markdown 本身是 UTF-8；若工具终端仍显示乱码，用 Python `read_text(encoding='utf-8')` 配合 `json.dumps(..., ensure_ascii=True)` 读取，不要误判为文件损坏。`services.log` 可能是 UTF-16LE，按 BOM 检测，否则会报 UTF-8 解码失败。
- 原生 PS5.1 兼容检查请真正执行 `C:\Windows\System32\WindowsPowerShell\v1.0\powershell.exe -NoProfile -ExecutionPolicy Bypass -File ...`，不要仅靠工具 shell 名判断版本。
- Java `-D...` 和 Maven 参数使用字符串数组传递，避免 PowerShell 把带点参数拆坏。不要打印 `.env`、令牌、完整容器 Environment。清理会删 tokens.json 和含令牌的负载 CSV，这是预期，不是证据丢失。
- PS5.1 原生命令的 stderr 配合 `$ErrorActionPreference=Stop` 曾误判成功。启动/清理使用现有分流日志和实际退出码逻辑，不要改回脆弱的 `2>&1` 模式。

只有改 Java 才需要重新做相应构建/测试及必要真实回归；不要仅因改诊断路径就重复 259 项。工具会话的离线全模块构建可用：

```powershell
. .\use-stayora-tools.ps1
$mavenArgs = @('-B','-ntp','-o',
  '-Dmaven.repo.local=E:/Projects/Stayora/.tools/phase6-maven',
  '-Dcsp.sentinel.log.dir=E:/Projects/Stayora/.tools/phase8-static-check/sentinel-logs',
  'verify')
& .\.tools\apache-maven-3.9.16\bin\mvn.cmd @mavenArgs
```

## 8. 新结果出来以后怎么判断

1. 有更新目录就先读新目录，不要重复旧命令。看 `off-1/failure-error.log`、`load-launch.json`、`load-console.log`、`load-stderr.log`、`load-jmeter.log`、镜像固定记录和 cleanup 退出码。
2. 容器驱动若再次启动失败，先修启动/挂载/权限的明确错误，不能拿空结果调整业务，也不能编造成功对照。
3. 若容器内负载完成，检查 8000 笔、一致性、实际 24 连接、资源预算、JTL 与服务端耗时；对比最近宿主机 24 连接的 1050 ms。注意负载容器自身是否接近 1 GiB 或 CPU 饱和。
4. 若客户端延迟明显下降，再依据服务端耗时和资源证据划分剩余问题；容器模式仍只用于诊断，不能悄悄把它当作正式验收通过。
5. 若差异不明显，继续用当前栈和 SQL 定位提交等待、连接占用、后台消息事务；不要再无依据连续试 32/64 连接、降低持久化、删维护锁或盲目加组件。
6. 每次报告明确区分“配置/单测通过”“真实回归通过”“诊断完成”“正式性能通过”，更新本文件的顶部检查点。

用户希望尽快推进，不愿意反复确认、重复已通过的长回归或被要求原样重跑无新信息的负载。先读证据再改代码，有具体理由再安排下一次执行。

## 9. 可直接粘贴到新对话的提示词

```text
继续处理 E:\Projects\Stayora 的 P01。请先完整阅读 E:\Projects\Stayora\docs\P01-HANDOFF.md（UTF-8），以交接文档为起点，不要从头重复排查。
先检查 evidence/phase8 是否有更新结果。容器内 32/64 HTTP 线程对照都已完成，不要原样重复；按第 1 节与最新 analysis.md 定位提交等待和连接持有，下一次负载前先补明确能区分等待阶段的采集。当前 Docker 曾在工具会话成功实跑；必要时检查一次 Engine，若会话管道受限再给普通 PowerShell 命令。
保持原 P01 验收标准，业务代码未改时不要重复 259 项真实回归。先简短说明已确认的检查点和下一步，然后继续工作。
```
