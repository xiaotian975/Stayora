# 阶段 7 流量治理与历史归档

预订使用独立的全局与热点资源，热点参数为酒店 ID 和房型 ID。房态查询使用独立资源，以全局唯一房型 ID 为热点参数。开启 STAYORA_TRAFFIC_ENABLED 后，每个实例按本地 Sentinel 1.8.6 规则执行。阈值可用 STAYORA_BOOKING_QPS、STAYORA_BOOKING_HOT_QPS、STAYORA_CALENDAR_QPS 和 STAYORA_CALENDAR_HOT_QPS 配置。限流返回 429。

房态查询和内部支付 HTTP 调用按依赖资源进行异常比例熔断。十秒窗口至少五次调用、异常占比超过 50% 时，熔断五秒后进入恢复探测。stayora.traffic.blocked 指标记录阻断次数。营销通过现有 MQ 链路处理，消费失败沿用持久化重试和失败记录。

房态查询最多执行两次 GET，总预算 2400 ms。内部目录写入禁用客户端自动重试及重定向，非 2xx 响应会报告未应用。查询失败沿用阶段 6 的有时效限制的快照。

## 历史归档

开启 STAYORA_ARCHIVE_ENABLED 后，现有巡检每轮最多归档 50 笔订单。运营也可 POST /operator/orders/archive，返回本批 archived 数量。要求终态持续超过 90 天、入住区间结束超过 90 天、退款和结算处理完成、房态占用失效、补偿完成，并且该订单的 Outbox 事件已投递。对已有终态数据，迁移当天作为终态保留期的起点。

稳定标识保存在 order_identity。活跃订单和历史订单共用该标识，扣款回执、订单副作用和占用记录的外键指向稳定标识。归档、迟到支付和副作用确认先锁标识，再定位当前数据表。归档在同库事务中复制、校验并删除活跃记录。原订单详情和幂等请求继续通过稳定订单号回查。

## 验证

在项目根目录执行 .\mvnw.cmd -f .tools\phase7-prep\pom.xml clean verify，可验证工作副本。合入后执行 .\scripts\verify-phase1.ps1 -Phase7 -Verbose。脚本先回归阶段 6，再覆盖 500 笔历史订单迁移、100 笔待退款订单保留、批次回滚、幂等回查和归档后迟到扣款退款，最后启用低阈值验证热点限流。单测覆盖不同热点隔离、熔断及恢复、只读重试和写调用次数。
