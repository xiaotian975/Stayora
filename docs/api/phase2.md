# 阶段 2 API 与验收

| 方法和路径 | 行为 |
| --- | --- |
| `POST /reservations` | 使用 JWT 主体和 `Idempotency-Key` 登记请求。服务端选定物理房间，创建待支付订单并返回金额、支付截止时间。 |
| `GET /reservation-requests/{key}` | 查询本人请求。可返回 `PROCESSING`、`SUCCEEDED`、`FAILED` 或 `ABORTED`。 |
| `GET /orders/{no}` | 查询本人订单。跨账号查询返回 404。 |

下单请求携带 `Authorization: Bearer <JWT>` 和长度 1–128 的 `Idempotency-Key`，请求体示例如下。日期为酒店当地日期，优惠券可省略。

```json
{"hotelId":1,"roomTypeId":101,"checkInDate":"2026-12-01","checkOutDate":"2026-12-02","couponCode":"DEMO-AVAILABLE"}
```

首次成功返回 201，复用同键同参数返回 200 和原单。同键异参返回 409 `IDEMPOTENCY_KEY_REUSED`。结果未确定时返回 202 及 `Location`，可查询原请求，避免创建第二笔订单。无房返回 `NO_AVAILABILITY`，失效、非本人或已锁定的券返回 `COUPON_UNAVAILABLE`。金额用 CNY 分保存，优惠后至少支付 1 分。

Redis Lua 使用酒店当地日期切片，按半开区间校验一个物理房间的全部日期，逐条释放原尝试 token。5 秒期限用于确定预占尝试是否还能提交，订单的待支付期限是从创建起 30 分钟。MySQL 获取请求行锁和房间保护行锁后执行重叠当前读，再在同一事务更新订单、持久占用、优惠券和请求结果。后台每 5 秒查找超时请求及待释放项，确认请求终态后补偿释放。退款、关单和支付状态流转在阶段 3 接入。

本地测试在 Windows PowerShell 运行：

```powershell
.\scripts\verify-phase1.ps1 -Phase2 -Verbose
```

脚本先回归阶段 1，再使用本轮专用的 Compose 项目验证单房与双房并发、同键重放、Redis 占用删除、锁券及超时恢复。结束时移除本轮容器和临时数据卷，保留 `evidence/phase2/<时间戳>/` 中的验收日志和 SQL 执行计划。用到本地端口 43306、46379、48081–48083。
