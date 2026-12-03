# 当前版本验收证据摘要

本目录收录本次整体验收的原始机器报告及关键时序证据，便于直接在 GitHub 查看。`report-manifest.json` 记录原路径和每个复制文件的 SHA256；复制保持原字节内容，包含当时的本机路径。

- `closeout.json`：整体验收为 `passed`、`wholeProjectAccepted=true`。
- `independent-review.json`、`application-artifacts.json`、`source-identity.json`：原报告复核及当时版本指纹。
- `fault-results.json`、`fault-summary.json`、`invariants.tsv`：18 个补验专项共 111 项检查及 10 项不变量；F17 见当前业务 Phase7。
- `f13-*`、`f14-*`：真实 Broker 死信原 ID 证据及缓存原生 TTL 恢复观测。
- `P01-results.jsonl`：150 QPS、P99≤1500 ms 三轮正式结果。
- `P03-results.jsonl`：500 QPS，缓存关闭/开启各三轮；预热错误单列，稳态正式段零技术错误。
- `P04-summary.json`、`P04-results.txt`：74 项部署故障检查。
- `business-phase*-results.txt`：当前业务/P02 的 93、178 项原始通过记录。
- `delivery-summary.json`：经原始机器报告重新核验的部署、Postman、容器重建和持久化结果；其中单独 Delivery 的 `wholeProjectAccepted=false` 表示其原归档仅覆盖 Delivery，整体结论见 `closeout.json`。

本目录是轻量报告集。原始逐请求 JTL、大型应用日志及冻结交付 ZIP 保存在本机 `evidence/` 和已生成的最终交付包中。完整结论和运行范围见 [最终交付验收记录](../../FINAL-DELIVERY-20261203-220726-512.md)。
