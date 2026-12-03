# F14 缓存原生 TTL 等待修复

当前状态：`closeout-20261203-214959-582` 实际通过 F01–F13；F14 的延迟旧加载器校验通过，完整失效事件丢失后的 TTL 收敛超时。F15/F16/F18/F19 和当前版本 P03/P04 尚未完成，整体保持未验收。

已确认等待条件不覆盖应用实际 TTL：`HotelCache.fill` 对有效快照使用随机 `nextLong(30000, 60001)` 毫秒，即 30–60 秒；旧 F14 固定等待 40 秒。L1 最长 5 秒，并在 L2 命中时受该 L2 的剩余 TTL 限制。因此合法的长 TTL 仍可能在旧测试结束时有效。该次运行未采集 PTTL，无法还原其具体随机 TTL；修正后的测试会保存完整观测，继续验证真实收敛。

本次仅修改验收工具，应用源码、JAR、缓存 TTL 及运行配置均未改变：

- 用只读 Lua 原子读取当前 epoch、generation、实际缓存键、剩余 PTTL 和原始值。禁止缺失值、永久值或超过 60 秒的剩余 TTL。
- 证明两实例最初共享原快照，故障检查点确实命中，原值仍旧，同时该订单已经提交权威占用。
- 按实际剩余 PTTL 加 5 秒刷新余量等待，最多 65 秒。每轮均读取两实例并记录响应；要求房态为 0、`stale=false`、原始时间戳已更新。
- 验证 Redis 原 generation 下的值也已替换且与两实例一致。过程中没有删除缓存、修改 TTL 或手动失效缓存；若另一失效事件切换了 generation，则不能冒充 TTL 恢复通过。

下一次实际运行会产生 `f14-cache-before.json`、`f14-cache-pending.json`、`f14-cache-polls.jsonl`、`f14-cache-after.json`。最后一个文件仅在收敛及 Redis 校验通过后生成。

离线新增 9 项回归，覆盖真实 F14 校验流程在模拟时钟下等待 58/60 秒、单实例持续旧值、降级快照、无更新时间戳、额外失效事件、缺失或永久缓存，以及只读观测参数。总计 67 项验收工具回归通过，报告见 `evidence/phase8/acceptance-cache-ttl-fix-20261203/regression.json`。

当前六个应用内容及业务日志重新核验一致，Phase3 93 PASS、Phase7 178 PASS 可继续复用。F01–F13 原始记录保持不变；新的故障运行会在全新隔离环境中执行，以完成剩余时序及最终不变量。

本次工具进程访问 Docker Desktop 管道仍收到 `permission denied`，所以没有生成 F14 的实际通过证据。在可使用 Docker 的本机 PowerShell 运行：

```powershell
.\scripts\verify-final-acceptance.ps1 `
  -JMeterHome .\.tools\apache-jmeter-5.6.3 `
  -ResumeFrom .\evidence\phase8\closeout-20261203-214959-582
```

该命令保留业务/P02 的已通过证据，继续故障专项、当前版本 P03/P04 和最终收口。只有新 `closeout.json` 的 `wholeProjectAccepted=true` 才表示整体通过。
