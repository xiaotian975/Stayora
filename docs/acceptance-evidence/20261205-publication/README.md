# 本次发布验证摘要（2026-12-05）

本目录保存相关改动的轻量验证副本。当前 `wholeProjectAccepted=false`；2026-12-03 的历史整体验收不代表当前新增版本已完成验收。

## 最新消息批处理优化构建

- 完整 Maven `verify`：92 项 Java 单元测试，失败、错误、跳过均为 0，见 [测试清单](java-tests.json)。
- 验收脚本自动检查 83 项通过；部分检查依赖本机原始历史报告，新克隆缺少这些原始目录时无法直接跑完全部检查。
- 前端回归 13 项及 Postman 集合离线校验 1 项通过，见 [原始结果](frontend-and-collection-tests.json)。这不是一次新的浏览器端全流程验收。
- 真实 MySQL 核验 7 项通过，见 [结果](event-batch-mysql.json)：100 条混合结果、两次账本写入、原事件 ID 补投、待核实原因保留、远程探测在事务外。使用临时表，不改动永久业务表。
- P01 已完成的两轮均在 150 QPS 下通过，P99 830 / 122 ms；每轮正式段 27000 次请求全部成功，零技术错误，订单关联、数据不变量及 Outbox 检查通过。第三轮 SQL 执行错误中止，没有完整结果，整组三轮未通过。见 [两轮原始结果](latest-P01-completed-rounds.jsonl)、[错误记录](latest-P01-failure.txt)、[本轮收口状态](latest-closeout.json)。
- 本构建后续业务/P02、500 条恢复、F01–F19、P03、P04、Delivery 均未运行，最终演示部署也待复核。

[源码内容指纹](latest-source-identity.json) · [应用产物内容指纹](latest-application-artifacts.json) · [机器可读状态](publication-status.json)

## 优化前已验证构建

以下证据属于 `closeout-20261204-201014-442`。之后公共消息模块已修改，不能把以下通过结果继承为最新构建的通过结论。

| 范围 | 结果与证据 |
| --- | --- |
| 业务/P02 | Phase3 93 项、Phase7 170 项通过；见 [原始收口记录](previous-closeout.json) |
| 真实恢复 | 9 类场景、35 项检查通过；[逐项记录](previous-recovery-results.json)、[清理与汇总](previous-recovery-summary.json) |
| 故障 F01–F19 | 19 类、116 项检查通过；[逐项结果](previous-fault-results.json)、[检查输出](previous-fault-checks.txt)、[汇总](previous-fault-summary.json) |
| F17 备选房 | 5 项检查；首选房已通过 Lua 后制造数据库冲突，释放原 token 并改用备选房；[实际故障注入记录](previous-f17-agent.json) |
| 一致性 | [10 项 SQL 不变量](previous-invariants.tsv) 均为 0 |

恢复场景覆盖真实 500 条请求、房态、关单、漏回调支付、资金核验、丢失营销投影、退款副作用及历史归档，并包含实际营销库存中断与恢复。原始收口随后因 P01 第二轮 P99 1966 ms 超标停止，不能称为整体验收通过。

[优化前源码指纹](previous-source-identity.json) · [应用内容指纹](previous-application-artifacts.json) · [已纠正 F17 关联的故障矩阵](../../acceptance-matrix.json)

## 副本与原始目录

[副本清单](copied-evidence-manifest.json) 记录每个所选原始文件的路径与 SHA256，副本内容未改写。报告内部的绝对路径、原始 `evidence/` 路径指向执行机器；仓库仅包含本目录的轻量副本。逐请求 JTL、大型日志、临时配置、工具和交付 ZIP 不上传。历史矩阵单独保留，当前矩阵明确区分优化前结果及最新构建待复验状态。
