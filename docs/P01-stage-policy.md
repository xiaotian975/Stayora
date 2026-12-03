# P01 阶段验收标准（2026-12-02）

用户已确认采用 **150 QPS、P99≤1500 ms**；**200 QPS 保留为压力测试点**。这份当前标准替代此前 200 QPS / P99<200 ms 的阶段要求，也替代讨论期间的 2500 ms 建议。历史证据与当时的通过/失败结果保留。

## 最新实际状态（2026-12-03）

**P01 正式验收完成：`perf-P01-20261203-121255-722` 固定配置三轮 3/3 通过，`formalPerformanceAccepted=true`。** 三轮正式到达率均为 150 QPS，P99 为 80 / 616 / 1363 ms；原起发时限、全部 108000 笔请求成功、订单关联、十项不变量、Outbox 排空和清理均通过。详细记录见 [正式验收](P01-20261203-accepted.md)。

通过配置显式使用 **`-JMeterThreads 400`**，业务 HTTP 32、Hikari 24、堆 192 MiB；用户/营销端口为 48081/48085。该参数的默认值仍是 0（沿用 profile 的 200 线程），复现已通过配置时必须保留显式 400。此次不再重复运行；旧验证小节保留当时状态，以本节为当前入口。此前 2/3 的原始失败结果保持，不与本次拼接。

## 两种运行用途

| 项目 | 阶段验收（默认） | 压力观测（`-Stress`） |
| --- | --- | --- |
| 版本 | `phase8-v3-p01-150qps-1500ms` | `phase8-v3-p01-stress` |
| 目标到达率 | 150 QPS，±1%：148.5–151.5 | 200 QPS，保留实际到达/完成速率 |
| 预热 | 60 秒，9000 笔唯一请求 | 60 秒，12000 笔唯一请求 |
| 正式测量 | 180 秒，27000 笔唯一请求 | 180 秒，36000 笔唯一请求 |
| 成功下单延迟 | P99≤1500 ms，包含等于边界 | 1500 ms 作为参考线，记录分位数与是否超线 |
| 正式验收资格 | 有；固定配置三轮全通过才完成 | 无；不会被计为正式通过 |
| 报告目录 | `perf-P01-*` | `stress-P01-*` |

阶段验收继续要求有效请求全部直接成功（201；202/409/429/技术错误均不合格）、预热完整且全部成功、全部正式请求完整、按原计划完成检查、每个成功请求关联唯一订单与占用、十项 SQL 不变量为零、Outbox 在原 90 秒观察期内排空。正式 P99 继续由原 180 秒窗口内的成功请求计算，迟到请求仍保留并参与完整性/按时完成检查。

每轮的 `results.jsonl` 是单轮判定。`acceptance-summary.json` 记录 `requiredRounds=3`、已完成/通过轮数和 `formalPerformanceAccepted`；只跑一轮即使通过，也不会宣布整个阶段完成。正式 P01 任一轮失败后收集证据、完成该轮清理并停止后续轮次；成功轮继续，固定配置三轮全部成功才可验收。

压力观测中，`performance_checks_passed` 报告参考速率、按时完成和延迟检查，但正式 `passed=false`、`formalAcceptanceEligible=false`。`stressWorkloadSucceeded` / `stress-summary.json.captureSucceeded` 仅说明负载完整成功且业务一致、Outbox 排空；任何正确性或排空失败仍导致脚本失败。观察成功不等于阶段性能验收通过。

## 数据与资源

性能目录继续使用 30 酒店、120 房型、1200 物理房和 50 个入住日，共 60000 个单晚名额。固定 seed=42 的原 48000 个候选请求，阶段验收取前 36000 个，压力观测取全部 48000 个；每个房型/入住日最多 8 笔，每个测试用户在阶段轮次获得 300 笔。只减少目标速率及对应总量，不改订单流程、持久化、后台任务或消息可靠性。

建议沿用最近对照的固定配置：Hikari 24、预订堆 192 MiB、业务 HTTP 32、容器 448 MiB、MySQL Buffer Pool 256 MiB / 容器 1024 MiB。它们用于保持实验条件一致，不表示已经证明优于其他配置。Redis 模式固定 pooled；不得在三轮中途更换配置。

## 发压实现（2026-12-03 修复）

150 QPS 使用 `shared-pacing.groovy` 的分数间隔共享调度，避免 JMeter 5.6.3 原生定时器将 6.6667 ms 取整为 7 ms、实际仅约 142.857 QPS。预热/正式各有独立单调时钟时间表，不累计空档后的补发债务。200 QPS 压力/诊断、P03 和 Smoke 保持原生定时器行为。每轮 `pacing-configuration.json` 记录 `phase8-pacing-v2` 与实际调度模式，验收速率和 P99 门槛不变。

## 用户服务端口（2026-12-03 修复）

`perf-P01-20261203-112507-670` 在任何构建、容器启动和负载之前停止：九项端口检查只有 user-service 的 58081 失败，其余八项通过。这不是新的性能失败轮次。

新增 `-UserPort`（默认仍为 58081），统一用于预检、Compose 的 `STAYORA_USER_PORT`、健康检查、操作员和全部 120 个压测账号的登录请求。用户服务绑定失败时提示 `-UserPort`，仅营销服务失败时提示 `-MarketingPort`；预检证据新增原生 Socket 错误码，保留重复端口检查及失败前置检查。

本机复测命令显式选择 `-UserPort 48081 -MarketingPort 48085`。这一九端口组合已通过原生 PowerShell 5.1 的实际同时绑定检查并释放；实际 Compose CLI 解析为 `127.0.0.1:48081 -> 18081`，不需要启动 Engine。操作员及 120 个用户登录的目标地址测试通过。预订负载、资源与验收标准未改，启动时仍会重新检查端口可用性。证据为 `.tools/p01-port-fix-20261203/validation-summary.json`。

## 已通过配置的复现命令（留档，无需重复执行）

以下为本次通过配置的留档命令；历史工具会话的限制保留在旧验证小节，不再作为当前 P01 未完成的依据。

当前业务 Java 已通过 70 项单测、267 项真实依赖回归。此次只变更压测标准和脚本，省略 `-VerifyReliability`；无需再次执行原 fresh / pooled 对照。

本次三轮阶段验收命令：

```powershell
Set-Location E:\Projects\Stayora
.\scripts\verify-phase8-perf.ps1 -JMeterHome .\.tools\apache-jmeter-5.6.3 -Scenario P01 -Rounds 3 -JMeterThreads 400 -BookingRedisMode pooled -UserPort 48081 -MarketingPort 48085 -ReservePoolSize 24 -ReserveHeapMiB 192 -ReserveHttpThreads 32
```

未来需要补充 200 QPS 压力点时使用下列命令；此前两轮 200 QPS 完整原始结果继续保留，不要求为了改标准再跑一次：

```powershell
.\scripts\verify-phase8-perf.ps1 -JMeterHome .\.tools\apache-jmeter-5.6.3 -Scenario P01 -Stress -Rounds 1 -BookingRedisMode pooled -UserPort 48081 -MarketingPort 48085 -ReservePoolSize 24 -ReserveHeapMiB 192 -ReserveHttpThreads 32
```

`-Stress` 仅用于 P01，不能与 `-Smoke` / `-Diagnostic` 混用。原 200 QPS、10 秒预热 / 30 秒采样的诊断仍按诊断用途保留，不具备正式资格。P03 500 QPS 的原标准不变。

离线判定检查：

```powershell
python tests\perf\test_workload_policy.py -v
powershell.exe -NoProfile -ExecutionPolicy Bypass -File tests\perf\check-perf-policy.ps1
```

历史报表如需复算，显式使用 `workload.py report --profile legacy`，写入新的输出文件；默认新标准拒绝把 200 QPS 报成 150 QPS 阶段验收。不得覆写历史 summary/JTL。

## 标准实现时的离线验证（2026-12-02）

13 项 Python 离线测试通过：1500/1501 ms 边界、±1% 到达率边界、低到达率与迟到仍失败、202 拒绝、200 QPS 不得冒充新验收、压力与诊断资格、P03 保持、36000 请求唯一性/容量/确定性、尾延迟分析使用新阈值。原生 PS5.1 的阶段规模、正确性/排空门槛、三轮汇总和冲突参数检查通过；原生/容器启动夹具与真实 Docker CLI 进程启动检查通过，后者不访问 Engine。

两份历史 200 QPS JTL 使用 legacy 模式精确复算出原官方结果，原文件字节未改。验证记录位于 `.tools/p01-review-20261202/stage-policy-python.json`、`legacy-policy-check.json` 及 `stage-policy-container-check/`。

工具会话检查 Docker Engine 时仍返回 named pipe permission denied，因此本次没有启动新的压测，不能将离线测试当成 150 QPS 三轮实测通过。此次未改业务 Java，未重复已通过的 70 项 Java 单测或 267 项真实功能回归。

## 此前真实结果与修复验证（2026-12-03，通过前记录）

`perf-P01-20261202-231207-198` 的三轮已经完成，0/3 轮通过；正式到达率为 142.9000 / 142.6889 / 142.3944 QPS，P99 为 150 / 1842 / 1807 ms。三轮均未满足到达率和按时完成；后两轮还超过 P99 上限。108000 笔唯一请求、订单关联和十项不变量全部通过，Outbox 在观察开始时为空，清理均退出 0。不能把这三轮改判为通过。

新调度器已通过真实 JMeter 计划及 JSR223Timer 执行、原生 7 ms 误差复现、27000 个间隔精确累计 180 秒、预热/正式独立与原生模式保持检查。32 线程 900 次真实时钟组件发压约 149.97 QPS、100 ms 窗口最多 16 次；组件检查没有发送业务 HTTP。13 项 Python 测试、原生 PS5.1 判定/失败即停/原生及容器启动夹具通过。

显式授权后的最新检查：普通启动在 45 秒超时，日志停在区域设置初始化。独立对照中，Java 默认 `Preferences.userRoot()` 在 8 秒内未返回；同一探针仅改用内存偏好设置后 4 ms 完成。随后实际 JMeter 5.6.3 CLI 使用内存偏好设置、显式 JMeterHome 及原 `engine-probe.jmx`，正常退出 0，唯一 Groovy 样本返回 `200 STAYORA_JMETER_READY`、`success=true`。完整引擎在该对照模式下通过，普通启动模式仍未通过；不能等同真实业务性能通过。该临时对照没有修改业务 Java、生产启动方式或机器的偏好设置存储。证据位于 `.tools/p01-rate-fix-20261203/startup-debug-111937-567/` 和 `preferences-comparison/comparison-summary.json`。

Docker Engine 管道仍拒绝访问，修复后的真实服务验收尚未执行。业务 Java 未改，无需重跑 267 项可靠性回归；验收标准和原始历史结果保持。详见 [复核记录](P01-20261203-pacing-review.md)。
