# 阶段 5 优惠券发放

运营账号在营销服务创建模板和发券。模板包括 `discountMinor`（整数分）、`validityHours` 和可选的 `roomTypeId`。

| 方法 | 路径 | 响应 |
| --- | --- | --- |
| POST | `/operator/coupons/templates` | `201` 及带 `id` 的模板 |
| PUT | `/operator/coupons/grants/{grantNo}` | 请求体包含 `templateId` 和 `userId`。等待发放时返回 `202`，已发放时返回 `200`。原发放号用于重试，变更参数返回 `409`。 |
| GET | `/operator/coupons/grants/{grantNo}` | 查询 `issued` 和 `coupon.couponCode` |

营销服务将发放记录和 `COUPON_GRANT_REQUESTED` 一起提交。预订服务在消费事务中写用户券和 `COUPON_ISSUED` 回执。营销服务收到回执后标记发放成功。用户使用 `coupon.couponCode` 下单，锁券、付款核销及取消返还继续沿用预订服务事务。

在可访问 Docker 的 PowerShell 中运行 `.scriptserify-phase1.ps1 -Phase5Coupons -Verbose`。脚本先执行阶段 4 可靠性用例，然后覆盖发券、重放、使用和退券。
