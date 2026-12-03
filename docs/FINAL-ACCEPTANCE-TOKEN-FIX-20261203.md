# F01 相邻订单切片误判修复

原始运行：`evidence/phase8/closeout-20261203-204848-192`。

F01 已通过回滚、补偿不可用后的自动恢复、原区间再订及提交前杀进程后的无订单残留检查。随后请求状态已变为 ABORTED，脚本却一直要求共享日期 ZSet 完全为空，最终超时。本轮清理退出码为 0；业务/P02 的 93＋178 项通过结果仍有效，P03/P04 未执行。

证据中的被杀请求 token 为 `86b81693-25c5-4897-9c4c-517f1d0f08e7`（`docker-026.log`）；循环读取到的成员却是 `764f6a4a-e3fa-40b2-b38b-4950ebd43b04:1798171200000`（`docker-033.log` 等）。不同订单可以在同一个日期 ZSet 保存互不重叠的半日片段，集合非空不能证明被杀请求尚未释放。旧断言在首日读到其他 token 后还会短路，遗漏第二天的检查。

修复后：

- 每次读取所有日期片段，逐个匹配目标 token；目标 token 在任一日期残留都会失败。
- 其他订单的合法成员保持不变；仍检查目标 attempt 标记，拒绝格式损坏的数据。
- F01 保存相邻成功订单的 token 和成员前后快照，同时核验它的数据库有效占用仍为一条。
- F03 的 Lua 写入证明与 F18 的成功 token 修复证明也使用精确 token 归属，避免被相邻订单成员影响。
- 逐次观察保存到 `redis-hold-checks.jsonl`，F01 另保存相邻订单前后快照与被杀 token 的释放快照。

超时时限、业务接受条件与清理逻辑均未放宽。新增 13 项 token 归属回归，包含原始输出复现、第二天残留拒绝、邻单保护和全部片段读取。

完整 52 项脚本回归已通过，当前六个应用内容与原业务通过版本一致，93＋178 项业务/P02 结果仍可复用。验证记录位于 `evidence/phase8/acceptance-token-fix-20261203/verification.json`。当前工具进程的 Docker 管道访问仍被拒绝，真实续验需由本机可访问 Docker 的 PowerShell 启动。

```powershell
Set-Location E:\Projects\Stayora
.\scripts\verify-final-acceptance.ps1 -JMeterHome .\.tools\apache-jmeter-5.6.3 -ResumeFrom .\evidence\phase8\closeout-20261203-204848-192
```

本轮仍需真实续验，不能将断言修复视为 F01 或整体验收已经通过。业务/P02 可在再次核验源码和应用指纹后复用，之后依次完成故障专项、P03/P04。
