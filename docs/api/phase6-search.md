# 阶段 6 酒店地理检索

`GET /hotels/search?lat=26.0614&lon=119.3222&radiusKm=5&q=stayora&tag=metro` 返回最多 50 家酒店，按距离和酒店 ID 升序排列。带检索条件时需要同时传经纬度。半径默认 10 km，支持大于 0 且不超过 500 km。酒店名称按分词查询，标签按标准化后的精确值过滤。响应包含距离和批量读取的房型价格。无参数的目录查询仍可使用。

`POST /operator/hotels/search/rebuild` 从 MySQL 分页投影酒店数据并刷新索引。首次启用时运行该接口以索引已有酒店。配置 `STAYORA_ES_SEARCH_ENABLED=true` 后开放地理查询，配置 `STAYORA_MQ_ENABLED=true` 后异步接收酒店运营更新。酒店版本随主数据事务推进，Elasticsearch 外部版本控制拒绝较老写入。停业过滤和房型列表以 MySQL 当前状态为准。

联调命令为 `.\scripts\verify-phase1.ps1 -Phase6Search -Verbose`，先运行现有阶段 5 验收，再检查地理检索与索引更新。
