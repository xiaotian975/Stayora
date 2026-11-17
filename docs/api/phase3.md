# 阶段 3 支付、退款和离店结算

| 服务 | 接口 | 用途 |
| --- | --- | --- |
| 支付 | `POST /orders/{no}/payment` | 本人创建或查询原支付单，金额和币种取订单快照 |
| 支付 | `GET /orders/{no}/payment` | 查询本人支付单 |
| 支付 | `POST /provider/callback` | 校验回调签名、金额和机构流水，记录扣款事实并通知预订服务 |
| 预订 | `POST /orders/{no}/cancel` | 本人取消待支付订单，或在入住前取消已支付订单 |
| 预订 | `POST /operator/orders/{no}/checkout` | 运营确认离店，退房时间已到才接受确认 |
| 预订 | `POST /operator/orders/{no}/close-expired` | 在 demo/test 环境手动关闭超期订单 |
| 预订 | `POST /operator/orders/{no}/deliver-effects` | 在 demo/test 环境重放待执行的释放、关单、退款或结算动作 |
| 支付 | `POST /operator/simulated-payments/{no}/charge` | 在 demo/test 环境模拟扣款。可指定 `deliver=false` 延迟回调、`extra=true` 模拟额外扣款 |
| 支付 | `POST /operator/simulated-payments/trades/{trade}/deliver` | 在 demo/test 环境按机构流水重新获取并传递扣款结果 |

预订服务取得订单行锁后读取数据库时间，到期时间相等时按超时处理。接受扣款时同事务核销锁定的优惠券。取消与超时先撤销数据库占用，再由已持久化的待执行动作释放 Redis 预占和关闭支付单。迟到或额外的真实扣款按机构流水退款，正常扣款只能用于退款或结算之一。订单查询分别返回 `status`、`paymentStatus`、`refundStatus`、`settlementStatus`。

服务间接口使用容器内端口 18183、18184 及 `STAYORA_PAYMENT_SECRET`。模拟机构用独立的 `STAYORA_PROVIDER_SECRET` 执行 HMAC-SHA256。签名内容依次为订单号、机构流水、金额分、币种、扣款时间毫秒、结果，字段以 LF 连接，签名编码为无填充 Base64URL。

```powershell
.\scripts\verify-phase1.ps1 -Phase3 -Verbose
```

验收使用独立的 Compose 项目，先回归阶段 1 和 2，再检查支付单与回调重放、优惠券核销和退回、关单竞态、晚到扣款退款、重复确认离店。验收通过临时数据库推进截止时间，结果保存在 `evidence/phase3/<时间戳>/`。阶段 4 接入自动投递与对账。
