# Stayora 当前版本最终验收交接

**2026-12-03：当前约定范围整体验收通过，交付收口完成。**

总报告：`evidence/phase8/closeout-20261203-220726-512/closeout.json`，`wholeProjectAccepted=true`。原始报告、版本指纹及 ZIP/SHA256 均经再次独立复核，见同目录 `independent-review.json`。

完整结论、阶段数据、证据索引、预热范围及交付包说明见 [最终交付验收记录](FINAL-DELIVERY-20261203-220726-512.md)。[故障验收矩阵](acceptance-matrix.json) 的 F01–F19 全部为 passed；补验 18 项专项、111 项检查，F17 关联当前业务/P02。此前历史缺口矩阵及交接内容保存在本轮总证据目录，原始失败记录保持不变。

业务/P02 复用经版本和日志核验的 Phase3 93 PASS、Phase7 178 PASS。P01 延续已确认的 150 QPS、P99≤1500 ms 三轮通过结果，200 QPS 为压力测试点。当前版本 P03 在缓存关闭/开启各三轮均达到 500 QPS，正式稳态技术错误为零；P04 的 74 项实际故障检查通过。P03 预热错误单独记录，未声称冷启动零错误。

F14 本轮真实剩余 TTL 为 28714 ms，29449 ms 内两实例及原 generation 的 Redis 值完成更新；F15/F16/F18/F19 均通过，10 项最终 SQL 不变量均为零。部署、Postman、重建与持久化沿用已独立归档的 Delivery 原始报告，并在本次再次核验。

演示入口见 [演示剧本](demo-runbook.md)，接口及部署说明见仓库 README 与 [验收说明](acceptance.md)。复验入口为 `scripts/verify-final-acceptance.ps1`，每次生成独立证据目录；后续代码或验收标准变化后按影响范围复验。

最终汇总包与同名 SHA256 位于 `evidence/phase8/closeout-20261203-220726-512/Stayora-final-delivery-20261203-220726-512.zip`。原 `Stayora-accepted-20261203-220726-512.zip` 保持原样；汇总包加入最终文档、矩阵、独立复核、关联机器报告和 P01/P03 原始逐请求数据。
