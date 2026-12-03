# F01 初始命名空间读取修复

原始轮次：`evidence/phase8/closeout-20261203-203726-500`；故障证据：`evidence/phase8/faults-20261203-203726-500`。

本轮已成功复用当前版本业务/P02（Phase3 93、Phase7 178 项通过），故障补验开始执行 F01，409 回滚后“无订单残留”断言通过。随后读取 Redis 命名空间时发生验收脚本异常，F01 尚未完整通过；清理退出码为 0，P03/P04 尚未执行。

`room_maintenance.active_namespace` 初始值合法地使用空字符串。MySQL `-N -B` 输出一行空字符串时，原始字节为 `\n`；脚本的 `.strip()` 将该行删除，随后 `splitlines()[-1]` 越界。原始 `docker-010.log` 保留了这一真实输出。

修复后 SQL 执行器保留原始换行，标量读取严格要求一行一列。空字符串、`0`、SQL `NULL`、无结果行分别处理；无行、多行、多列会明确失败，避免用默认空值掩盖查询异常。尝试 token 与非空重建命名空间同时校验 UUID 格式。

新增 12 项标量读取回归，包含原始失败输出复现、初始与重建命名空间 Redis 键、BOM/换行及非法结果拒绝。此前 HTTP 与验收判定回归继续保留；原始失败证据不改写。

续验命令：

```powershell
Set-Location E:\Projects\Stayora
.\scripts\verify-final-acceptance.ps1 -JMeterHome .\.tools\apache-jmeter-5.6.3 -ResumeFrom .\evidence\phase8\closeout-20261203-203726-500
```

入口重新校验应用内容、被测源码及业务原始日志后复用业务/P02，从全新隔离环境执行故障补验，之后继续 P03/P04。整体通过仍以新报告 `wholeProjectAccepted=true` 为准。
