# 阶段 6 酒店读取缓存

- `GET /hotels/{id}` 返回酒店和当前公开房型。日历和连续入住可用数接口沿用原路径。
- `asOf` 保留数据源生成时间。依赖暂不可用时，实例可返回不超过 120 秒的最后成功快照，并标记 `stale=true`。没有合格快照时返回 `503`。
- `GET /operator/hotels/cache/metrics` 返回两级命中、回源、空值和降级计数。`GET /operator/room-types/{id}/heat` 返回单实例成功日历请求数。

Caffeine 的每个实例最多保存 4096 项，L1 有效期最多 5 秒。Redis 的成功值有效期在 30–60 秒间随机选取，空值有效期 5 秒。Redis 全局代次与房型或酒店代次共同决定缓存键。只有持有该代次锁的加载者才能用 Lua 回填。预订、释放和主数据更新通过 RocketMQ 消费后，由 Redis 发布失效通知。通知断开时，L1 在到期后重新读取 Redis。酒店详情和房态缓存通过 `STAYORA_HOTEL_CACHE_ENABLED=true` 启用。

Outbox 投递和巡检各使用一个工作线程及一个排队位置。`stayora.worker.queued` 和 `stayora.worker.rejected` 可通过 Micrometer 采集。Outbox 在工作线程上才认领待投递事件，巡检扫描下一批时会继续处理仍符合条件的记录。

`.\scripts\verify-phase1.ps1 -Phase6 -Verbose` 依次执行阶段 5 回归、[地理检索](phase6-search.md)和双实例缓存验收，日志写入 `evidence/phase6/`。

计数器对比可用本项目的 JDK 8 运行 `javac -d target scripts/HeatCounterBench.java` 和 `java -cp target HeatCounterBench`。每轮在相同的 20 线程、每线程 5000 次递增条件下核对总量，前三轮用于预热。容器中的 Micrometer 指标可按部署配置启用 Actuator 的 `metrics` 端点。
