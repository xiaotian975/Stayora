# 住客人数、钟点房与酒店套餐

酒店、钟点房、酒店套餐使用同一房型和物理房间库存。时间区间左闭右开，重叠区间不能重复占用，相邻区间可以连续预订。当前每笔订单预订一间房。

## 目录与报价

`GET /hotels/{id}/room-types` 对游客开放。除原有字段外返回：

| 字段 | 含义 |
| --- | --- |
| `maxGuests` | 成人和儿童合计入住上限，1–6 |
| `hourlyPriceMinor` | 每小时价格，单位分；0 表示未开放 |
| `packagePriceMinor` | 套餐每晚价格，单位分；0 表示未开放 |
| `packageName`, `packageDescription` | 套餐名称和包含内容 |

`POST /room-types/{id}/quote` 对游客开放，从预订库实时读取价格、容量和区间库存。请求示例：

```json
{
  "bookingType": "HOURLY",
  "adults": 1,
  "children": 1,
  "checkInDate": "2026-12-15",
  "checkOutDate": "2026-12-15",
  "startTime": "10:30",
  "hours": 3
}
```

三种 `bookingType`：`OVERNIGHT`（默认）、`HOURLY`、`PACKAGE`。省略人数时默认 2 成人、0 儿童。至少 1 成人，总人数不超过 6，并接受房型容量的再次校验。钟点房只在同日 08:00–23:00 内提供，起始时间按半小时选择，时长为整数 1–8 小时。过夜房和套餐为 1–14 晚，入住 14:00，退房 12:00，不接受 `startTime` 和 `hours`。日期和时间采用 `Asia/Shanghai`；入住需提前至少 30 分钟，预订起始日期不超过未来 90 天。

报价返回 `availableCount`、`priceMinor`（单位价格）、`units`、`unit`（`HOUR`/`NIGHT`）、`totalMinor`、`currency`、`startsAt`、`endsAt`、`maxGuests`、套餐内容和快照时间。总价由后端计算；优惠券在提交预订时校验、抵扣，报价不代表已预占库存。人数超限或产品未开放返回 409，日期/时间参数非法返回 400。

内部 `POST /internal/catalog/room-types/{id}/quote` 仅在预订内部端口接受，校验目录同步密钥；不可从前端直接调用。

## 预订与订单

`POST /reservations` 沿用身份认证与 `Idempotency-Key`，在报价请求字段上增加 `hotelId`、`roomTypeId`，可选 `couponCode`。接口会重新校验房型、人数、价格及占用；前端传入的价格不会参与计价。钟点房按小时，套餐和过夜房按晚计费。

返回 202 `PROCESSING` 时，用同一键查询 `GET /reservation-requests/{key}`。同键同参数返回已有结果；修改人数、预订类型或时段后使用同键返回 409。默认过夜房参数保留旧版幂等摘要格式。

`GET /orders/{no}` 新增 `bookingType`、`adults`、`children`、`startsAt`、`endsAt`、`packageName` 和 `packageDescription`。订单保存下单时的套餐内容；后续目录变动不修改订单。历史订单没有新记录时按 2 成人的过夜房读取，新记录独立于订单归档表保存。

支付、取消、退款、离店和超时关单继续使用既有订单接口。取消后的 SQL 占用和 Redis/支付补偿按既有流程完成；Redis 占用释放完成前，重新下单仍可能遇到房态冲突。

## 运营配置与迁移

`PUT /operator/hotels/{hotelId}/room-types/{id}` 新增可选的 `maxGuests`、`hourlyPriceMinor`、`packagePriceMinor`、`packageName`、`packageDescription`。省略这些字段时保留已有配置；价格不得为负；开放套餐必须有名称。原有 `name`、`priceMinor`、`enabled` 仍需提交。保存后沿用目录版本同步机制。

酒店迁移 `V6` 和预订迁移 `V9` 增加配置和订单产品记录；demo 的 `V7` 为十种演示房型配置钟点价、早餐套餐和容量。普通环境新产品默认关闭，由运营配置后开放。旧版已迁移的 SQL 文件保持原样。

## 验证

全模块单元测试与构建：按根目录说明设置 Java 8 后运行 `mvn clean verify`。

前端提交与重试逻辑测试：`node --test tests/acceptance/frontend-stay-products.cjs`。使用独立测试环境模拟接口返回，不创建真实订单。

本机演示接口验证：启动后端并同步目录后，在仓库根目录运行 `python tests/acceptance/stay-products.py`。该脚本检查人数、时段、计价、幂等、跨产品冲突、相邻入住、模拟支付及退款；产生的订单均取消，结果写入 `evidence/frontend-stay-products/result.json`，不输出密码和令牌。脚本使用 demo 用户、房型 202 及十天后的日期，运行前该房型需有一间空房。
