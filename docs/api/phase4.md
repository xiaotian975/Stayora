# 阶段 4 可靠消息与自动恢复

在项目目录执行 `.scriptserify-phase1.ps1 -Phase4 -Verbose`。脚本使用独立的 Compose 项目和临时卷，结果写入 `evidence/phase4/<时间>/`。`-Phase3` 仍可独立运行。

## 消息与关单

通过 `STAYORA_MQ_ENABLED=true` 启用投递、消费及巡检。首次启动 Broker 后运行 `sh /stayora/create-event-topics.sh` 创建两个主题。默认支付窗口为 30 分钟，验收配置使用 10 秒。延迟消息和数据库扫描调用同一关单逻辑，按数据库截止时间及订单状态判断是否关单。

| 主题 | 消费组 | 业务动作 |
| --- | --- | --- |
| StayoraCloseDue | stayora-reserve-close | 更新到期订单 |
| StayoraEvents | stayora-reserve-capture | 处理扣款并记录回执 |
| StayoraEvents | stayora-pay-order | 关闭支付意图、按扣款流水退款、结算 |
| StayoraEvents | stayora-hotel-calendar | 记录房态版本变动 |

Outbox 与业务数据在同一事务提交。Broker 确认后将 Outbox 标记为 `SENT`。消费回执按事件 ID 和消费组去重。运营角色可以在事件归属服务查询 `GET /operator/events/aggregate/{id}`（`id` 为订单号），通过 `POST /operator/events/{id}/replay` 按原 ID 重投。

## 巡检与房态恢复

task-service 默认每 30 秒触发一轮，批次摘要记录在 `maintenance_run`。预订巡检修复 Redis 缺失片段并重试未完成的释放、退款和结算。支付巡检核对模拟渠道扣款与预订回执，补录缺失扣款并在需要时重投原事件。

运营角色可通过 reserve-service 的 `POST /operator/rooms/rebuild` 重建房态。请求执行期间，MySQL 维护记录暂停预订写入，分页将活跃占用恢复到新 Redis 命名空间。复核通过后才切换命名空间。重建中断后保持暂停，重新调用接口会使用新批次。预订请求可以按原幂等键查询 `ROOM_MAINTENANCE`，恢复后可用新的幂等键提交。

当前营销业务仍使用阶段 2 的演示优惠券。营销消费结果和后续真实奖品状态需随阶段 5 的业务实现接入对账。
