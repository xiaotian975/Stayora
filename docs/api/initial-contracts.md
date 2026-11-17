# 首批 API 与事件约定

字段与状态依据执行方案 §1.4。各服务在对应阶段实现这些契约。

## 房态与预订

`GET /room-types/101/calendar?startDate=2026-12-01&endDate=2026-12-03` 返回日历快照：

```json
{
  "asOf": "2026-11-17T08:00:00Z",
  "days": [
    {"date": "2026-12-01", "availableCount": 2},
    {"date": "2026-12-02", "availableCount": 1}
  ]
}
```

`POST /reservations` 通过令牌识别用户，客户端提供 `Idempotency-Key`，服务端计算价格：

```json
{"hotelId":1,"roomTypeId":101,"checkInDate":"2026-12-01","checkOutDate":"2026-12-03","couponCode":"DEMO-01"}
```

| 场景 | 状态与内容 |
| --- | --- |
| 创建成功 | `201`，返回 `orderNo`、`amountMinor`、`currency`、`expiresAt` |
| 相同已成功请求 | `200` 和原订单 |
| 请求仍在处理 | `202`，提供 `GET /reservation-requests/{key}` 查询地址 |
| 同键异参或无房 | `409`，使用不同错误码，无房使用 `NO_AVAILABILITY` |
| 参数无效或依赖不可用 | 分别使用 `400` 和 `503`，错误体附带 `traceId` |

请求结果查询仅允许原用户访问，状态为 `PROCESSING`、`SUCCEEDED` 或 `FAILED`。成功返回原订单号，失败返回错误码。取消后可通过 `GET /orders/{no}` 查询退款状态。

## 事件

支付捕获事件由 pay-service 发布：

```json
{"type":"PAYMENT_CAPTURED","orderNo":"BOOK-01","providerTradeNo":"PAY-01","amountMinor":39900,"currency":"CNY","capturedAt":"2026-11-17T08:00:00Z"}
```

预订服务按原扣款流水去重，最多接纳一条有效扣款，拒绝的已扣款流水关联退款。订单状态事件携带 `orderNo`、`userId` 和与状态变更同事务递增的 `orderVersion`：

```json
{"type":"ORDER_PAID","orderNo":"BOOK-01","userId":25,"orderVersion":2}
```

消费者按订单版本处理重放和乱序。房态事件携带酒店、房型和受影响的半开时间区间：

```json
{"type":"ROOM_AVAILABILITY_CHANGED","hotelId":1,"roomTypeId":101,"startAt":"2026-12-01T06:00:00Z","endAt":"2026-12-03T04:00:00Z"}
```
