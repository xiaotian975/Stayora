# 阶段 1 API 与验收

运行 `./scripts/verify-phase1.ps1 -Verbose`。脚本使用独立的 `stayora-phase1-test` Compose 项目、MySQL 端口 33306 和应用端口 38081–38083。它在当前进程生成 JWT 密钥、目录同步密钥和演示密码，结果写入 `evidence/phase1/<时间戳>/results.log`。重复运行会更新演示密码和样例占用。

## 登录与权限

`POST /auth/login` 接收 `{"username":"demo-user-a","password":"<STAYORA_DEMO_PASSWORD>"}`，成功返回 `accessToken`、`tokenType` 和 `expiresIn`。访问酒店查询和 `GET /auth/me` 时携带 `Authorization: Bearer <token>`。运营路径需要 `OPERATOR`。订单和抽奖的资源归属校验随对应业务端点实现。

JWT 使用 HS256，签发者为 `https://auth.stayora.local`，受众为 `stayora-api`，有效期 30 分钟。阶段 1 的签发和验证服务共享环境变量 `STAYORA_JWT_SECRET`。目录同步使用独立的 `STAYORA_CATALOG_SECRET`。两个密钥均至少 32 字节。

## 酒店目录与可用性

| 方法和路径 | 行为 |
| --- | --- |
| `GET /hotels/search` | 返回营业中的酒店目录 |
| `GET /hotels/{id}/room-types` | 返回该酒店有效房型及价格 |
| `GET /room-types/{id}/calendar?startDate=…&endDate=…` | 按日返回可用数、分币价格、币种和快照生成时间。默认从酒店当地今天开始展示 14 天，结束日期不计入 |
| `GET /room-types/{id}/availability?checkInDate=…&checkOutDate=…` | 检查同一物理房间能否覆盖整段入住，最长 14 晚 |
| `PUT /operator/hotels/{id}` | 保存 `name, latitude, longitude, tags, enabled` |
| `PUT /operator/hotels/{hotelId}/room-types/{id}` | 保存 `name, priceMinor, enabled` |
| `PUT /operator/hotels/{hotelId}/room-types/{typeId}/rooms/{id}` | 保存 `number, enabled` |
| `POST /operator/catalog/sync` | 重新发送当前版本的房型与房间目录 |

运营写入完成后同步返回 `200 APPLIED`。预订侧暂不可用时返回 `202 PROCESSING` 和待同步房型 ID，此时可重新调用目录同步。预订侧按版本接收完整房型快照，忽略重复和旧版本，房间停用后保留历史占用。内部目录接口只在预订服务的容器内端口 18183 接收，并检查目录同步密钥。

每次日历查询向预订服务发起一次请求。预订侧在同一个只读事务中执行两条查询，读取有效房型价格和物理房间及重叠占用。日期以 Asia/Shanghai 解释，入住按 14:00、退房按 12:00 转为 UTC 后比较，时间区间首端包含、末端排除。可用性查询提供快照，实际占用以阶段 2 的预订提交结果为准。

## 演示数据

`demo` profile 初始化两名普通用户 `demo-user-a`、`demo-user-b`、一名运营用户 `demo-operator`、五家酒店、十条房型和十五间物理房。先同步目录，再由运营调用 `POST /operator/catalog/demo-occupancy?baseDate=YYYY-MM-DD&seed=42` 更新三条演示占用。

验收脚本检查签名、过期、签发者、受众、角色越权、非法日期、房间编号冲突、跨酒店绑定、停用后可用数下降和种子数量。样例令房型 101 的两个房间各占一晚，证明两个单日各剩一间房时，连续两晚仍可返回 0。
