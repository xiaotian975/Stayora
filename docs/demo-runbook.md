# Stayora 演示剧本与交付检查

本剧本对应酒店预约、支付与资源一致性演示。模拟支付机构会生成实际测试扣款、退款和结算流水；没有连接真实支付渠道。所有自动验收均创建独立 Compose 项目，结束时清理本次测试容器和卷，保留 `evidence/`。不要把已有业务卷交给测试脚本。

## 剧本一：用券、支付、抽奖、退款与离店结算

在普通 PowerShell 中，从项目根目录执行：

```powershell
.\scripts\verify-phase1.ps1 -Delivery
```

这次演示使用全新 MySQL、Redis、RocketMQ、Elasticsearch 与六个服务，配置为 `test,demo`。JDK 8、Maven Wrapper、Docker Desktop Linux Engine 必须可用。首次执行需要下载 Maven 依赖与镜像；运行前先检查端口与 Docker。该命令不重跑 P01。

| 步骤 | A 订单：取消退款 | B 订单：离店结算 |
| --- | --- | --- |
| 领券 | 运营建券模板，发给用户 A，等待持久发券回执，再重放相同 grantNo | 独立 grantNo 与券码 |
| 建单 | 将券码带入预订，断言折扣 5000 分；原请求查询及重放保持同一订单 | 使用独立请求键与入住时段 |
| 支付 | 按折后金额创建支付，模拟真实测试扣款，等待订单 PAID | 同样等待 PAID，记录独立 tradeNo |
| 抽奖 | 等待终态，重放抽奖保留同一结果及奖品码 | 等待 PENDING_REWARD，不以 PROCESSING 作为通过 |
| 提前离店 | 未来入住订单尝试离店，必须 409 | 同样先验证提前离店拒绝 |
| 完成路径 | 取消后等待 REFUNDED、奖品 REVOKED、券 AVAILABLE；数据库退款只一条，结算为零 | 调整本次 B 单的测试入住/离店时间使其具备离店资格，再运营确认离店两次，等待 COMPLETED、SETTLED、ACTIVE；结算只一条，退款为零 |

测试环境抽奖概率为 100%，库存来自全新 demo 种子，确保两条奖品路径都能被观察。它不是对外宣称的业务中奖概率。B 的时间夹具只修改本次隔离项目中指定订单的 `checkin_ms/checkout_ms`；不改系统时间，不直接写 PAID、COMPLETED、SETTLED 或 ACTIVE 等结果。

流程结束后执行一次 `compose down`（保留卷）与 `up --no-build`，验证容器确实重建、四个持久卷身份不变、六类业务记录逐值相等、Redis AOF 标记仍在，重新检查 A/B 状态及十项跨服务 SQL 不变量。最终清理本次项目和卷。

保留的证据位于 `evidence/phase8/delivery-时间戳/`：

- `postman-cancel-refund.json`、`postman-paid-checkout-fixture.json`、`postman-checkout-settlement.json`：官方 Newman 的状态码和断言结果。
- `demo-fixtures.json`：A/B 的订单号、请求键、券码、tradeNo、奖品码和时间夹具说明。
- `persistence-before.jsonl`、`persistence-after.jsonl`：包含原订单号、金额、refundNo、settlementNo、抽奖 token 与结果的完整对照。
- `persistence-result.json`：容器、卷、业务行及 Redis AOF 结果与 SHA256。
- `invariants-before-restart.tsv`、`invariants-after-restart.tsv`：两轮十项不变量。
- `delivery-result.json`：本入口总结果及清理退出码。只有 `passed=true` 才算该入口通过；它不等同于 F01–F19 全部完成。

密码和 JWT 不导出到上述报告。Newman 使用官方固定版本镜像，通过 stdin 取得临时配置；镜像身份单独保存。出现失败时先检查结果 JSON 与对应引擎日志，不要修改预期 HTTP 状态或忽略失败继续算通过。

## 在 Postman 应用中手动运行

导入以下两个 Collection v2.1 文件：

- [预订、用券、支付、抽奖、取消退款](../tests/postman/stayora.postman_collection.json)
- [离店、结算、奖品生效](../tests/postman/operator.postman_collection.json)

按 README 正常部署 `dev,demo` 环境后，填写集合变量 `demoPassword` 及五个服务 URL。Runner 的 delay 设为 500 ms，使用一个 iteration，从第一条请求开始。不要把真实密码同步或导出到仓库。

| 变量 | 默认与用途 |
| --- | --- |
| `flowMode` | `cancel` 运行完整取消退款路径；`checkout` 在已支付、抽奖终态、提前离店拒绝后停止，留下 B 夹具 |
| `checkInOffsetDays` | 默认 60，可用 4–89，生成上海日期；每次请求键及领券号均重新生成 |
| `drawMustWin` | 默认 `false`，正常环境允许 NOT_WON；独立验收设为 `true` 并配置 100% 测试中奖，必须观察 PENDING_REWARD |
| `checkoutOrderNo` | 运营集合必须填入用户 A 的 PAID 订单，已到计划离店时间，且已经取得 PENDING_REWARD |
| `expectedPrizeCode` | 运营集合可填原奖品码，额外断言 ACTIVE 后仍为原奖品 |

所有等待均有上限：90 次轮询后仍未达到目标状态就断言失败。退款不能以 PENDING 通过，结算不能以处理中通过，奖品不能以 PROCESSING 通过。生产时间自然尚未到离店时，不应直接调用运营集合并期望成功；使用上述隔离验收入口生成 B 夹具。

## 剧本二：热点抢房与幂等

```powershell
.\scripts\verify-phase1.ps1 -Phase3
```

此入口在全新 demo 项目中运行真实并发与支付回归。演示关注以下原始 PASS 记录及 MySQL 结果：

1. 100 个独立请求抢一间物理房，只产生一个成功订单；两间房时成功两个。
2. 50 次相同请求键只产生一个创建者；相同键不同参数返回 409，用户之间互相隔离。
3. 半开区间允许首尾相接，不允许 1 ms 重叠；多晚住宿要求同一物理房跨晚连续可用。
4. Redis 占用丢失时，MySQL 仍拒绝第一间冲突，并能选择空闲的第二间。
5. 取消后原物理房重新可用，重复退款不产生额外资金流水，最终有效占用无重叠。

不要把这组 100 个请求的并发量写成“100 QPS”，也不要把 P01 的吞吐量当成同一间房可售订单量。

## 剧本三：Broker 中断与恢复

```powershell
.\scripts\verify-phase1.ps1 -Phase7
```

此入口在本次独立项目中停止 Broker，提交一次扣款回执，证明本地事务与 Outbox 一起提交；恢复 Broker 后观察业务推进与 SENT，再以原事件 ID 重投，确认同一扣款只有一条业务收款回执。还演示漏回调资金对账、延迟消费者关闭时数据库巡检关单、奖品预扣后 DB 失败恢复、房态重建、缓存版本栅栏、归档后迟到扣款退款，以及容器重建后的数据对照。

应保留事件 ID、消费组、订单号、tradeNo、退款/结算号、Outbox/消费回执与十项不变量。已验证的停机恢复，不自动代表“Broker ACK 后到 SENT 前杀进程”或“消费 commit 后 ACK 前断线”两个精确窗口已经完成；详见 [逐项核对](DELIVERY-AUDIT-20261203.md)。

## 交付检查

| 交付内容 | 当前材料与边界 |
| --- | --- |
| 源码与构建 | Maven 多模块、Wrapper、Java 8 约束；本次独立源码副本 70 项单测通过，六个 JAR 内容与 P01 正式产物一致 |
| 部署 | [delivery-20261203-174337-071 已通过](DELIVERY-20261203-174337-071-accepted.md)；隔离空卷部署六服务、实际 down/up 重建、四卷身份、精确业务记录及 Redis AOF 保留，最终清理成功 |
| 接口 | `docs/api/` 与两个 Postman 集合；A 取消退款、B 支付抽奖、B 离店结算三条真实 Newman 流程共 96 次请求、155 项断言通过；奖励分别保持 REVOKED / ACTIVE |
| 性能 | [P01 正式记录](P01-20261203-accepted.md)；150 QPS、P99≤1500 ms 已通过；200 QPS 只作压力点 |
| 业务与故障 | [既有执行记录](EXECUTION-REVIEW-20261203.md)、[F01–F19 清单](acceptance-matrix.json)、[整体验收核对](DELIVERY-AUDIT-20261203.md)；P03/P04 与业务故障回归历史通过保留，指定时序缺证据单列 |
| 流程图 | [流程图说明与浏览页面](diagrams/stayora-flowchart/README.md) |

修复后的交付源码包为 `evidence/phase8/delivery-audit-20261203/Stayora-source-20261203-delivery-fix.zip`，清单与 SHA256 在同目录 `delivery-source-fix-manifest.json`。包含工作区中尚未提交的新源码与文档，排除本地密码、工具缓存、target 和历史测试证据；Git 交付时需要一并提交确认的新增文件，不能只提交已跟踪文件的差异。

离线核对命令：

```powershell
node .\tests\postman\test-collections.js
powershell -NoProfile -ExecutionPolicy Bypass -File .\tests\acceptance\test-restart.ps1
python .\tests\acceptance\audit_delivery.py --report .\evidence\phase8\delivery-audit-20261203\overall-audit.json
```

前两条使用离线夹具，不连接业务服务；最后一条读取已有本地证据，不重跑压测。
