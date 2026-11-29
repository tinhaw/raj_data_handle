# 评分审核操作人汇总外部 API 接入文档

## 1. 用途与范围

本接口面向已获授权的外部项目，按操作人汇总指定时间范围内**本地缓存**的非压力测试提现订单，并返回总单数、未进入评分环节单数及评分区间单数。

- 数据源：本系统本地缓存的 `withdraw_orders`、关联评分审核记录；不实时请求上游订单系统。
- 时间筛选字段：订单创建时间（`create_time`），起止时间均包含在内。
- 操作人：订单的 `audit_admin`；为空时返回 `未记录操作人`。
- 当前开放权限：`scoring.operator-summary:read`。
- 接口为只读；后续其他外部数据接口会继续复用同一套 API Key 鉴权机制。

## 2. 获取 API Key

API Key 只能由本系统管理员在「系统配置 → 外部 API Key」中生成。

1. 填写方便识别的名称（建议包含接入系统和用途），可选设置过期时间。
2. 点击「生成 API Key」，复制系统仅展示一次的完整 Key。
3. 将 Key 保存到接入项目的密钥管理系统或部署环境变量中；不要提交到代码仓库、前端代码、日志或聊天记录。
4. 如有泄露风险，在同一页面立即吊销或轮换 Key。轮换后旧 Key 会失效。

Key 形如 `srk_v1_<prefix>.<secret>`。服务端只保存其摘要，无法再次查看原始 Key。

## 3. 生产地址与鉴权

生产环境基础地址：

```text
https://primary_v2.aiwingm.com/api
```

每次请求必须通过 HTTP 请求头传入完整 Key：

```http
X-API-Key: srk_v1_<prefix>.<secret>
```

请始终通过 HTTPS 调用。不要把 Key 放在 URL 查询参数中。

## 4. 查询操作人评分汇总

```http
GET /external/v1/scoring-reviews/operator-score-summary
```

完整生产 URL：

```text
https://primary_v2.aiwingm.com/api/external/v1/scoring-reviews/operator-score-summary
```

### 请求参数

| 参数 | 位置 | 必填 | 类型 | 说明 |
| --- | --- | --- | --- | --- |
| `X-API-Key` | Header | 是 | string | 管理员生成的完整 API Key。 |
| `start_at` | Query | 是 | ISO 8601 datetime | 查询开始时间，包含该时刻。 |
| `end_at` | Query | 是 | ISO 8601 datetime | 查询结束时间，包含该时刻。 |

建议始终传递带时区偏移的 ISO 8601 时间，例如 `2026-07-31T00:00:00+05:30`。若传递不带时区的时间，服务端会按响应中的 `timeZone`（当前生产配置为 `Asia/Kolkata`）解释。

`start_at` 不得晚于 `end_at`。

### cURL 示例

```bash
curl --request GET \
  'https://primary_v2.aiwingm.com/api/external/v1/scoring-reviews/operator-score-summary?start_at=2026-07-01T00%3A00%3A00%2B05%3A30&end_at=2026-07-31T23%3A59%3A59%2B05%3A30' \
  --header "X-API-Key: $SCORING_REVIEW_API_KEY"
```

### JavaScript / TypeScript 示例

```ts
const baseUrl = 'https://primary_v2.aiwingm.com/api'
const apiKey = process.env.SCORING_REVIEW_API_KEY!

const params = new URLSearchParams({
  start_at: '2026-07-01T00:00:00+05:30',
  end_at: '2026-07-31T23:59:59+05:30',
})

const response = await fetch(
  `${baseUrl}/external/v1/scoring-reviews/operator-score-summary?${params}`,
  { headers: { 'X-API-Key': apiKey } },
)

if (!response.ok) {
  throw new Error(`评分汇总请求失败：${response.status} ${await response.text()}`)
}

const data = await response.json()
console.log(data.rows, data.totals)
```

### Python 示例

```python
import os
import requests

response = requests.get(
    "https://primary_v2.aiwingm.com/api/external/v1/scoring-reviews/operator-score-summary",
    headers={"X-API-Key": os.environ["SCORING_REVIEW_API_KEY"]},
    params={
        "start_at": "2026-07-01T00:00:00+05:30",
        "end_at": "2026-07-31T23:59:59+05:30",
    },
    timeout=30,
)
response.raise_for_status()
data = response.json()
```

## 5. 成功响应

成功时返回 HTTP `200` 和 JSON：

```json
{
  "source": "local_cache",
  "timeZone": "Asia/Kolkata",
  "startAt": "2026-07-01T00:00:00+05:30",
  "endAt": "2026-07-31T23:59:59+05:30",
  "generatedAt": "2026-07-31T10:30:15.123456Z",
  "rows": [
    {
      "operator": "alice",
      "totalCount": 120,
      "notEnteredScoringCount": 8,
      "scoreLte30Count": 35,
      "score31To60Count": 42,
      "scoreGte61Count": 43
    },
    {
      "operator": "未记录操作人",
      "totalCount": 5,
      "notEnteredScoringCount": 1,
      "scoreLte30Count": 2,
      "score31To60Count": 1,
      "scoreGte61Count": 2
    }
  ],
  "totals": {
    "totalCount": 125,
    "notEnteredScoringCount": 9,
    "scoreLte30Count": 37,
    "score31To60Count": 43,
    "scoreGte61Count": 45
  }
}
```

### 顶层字段

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `source` | string | 数据来源，当前固定为 `local_cache`。 |
| `timeZone` | string | 服务端用于解释无时区查询时间的 IANA 时区。 |
| `startAt` / `endAt` | datetime | 服务端实际采用的起止时间（带时区）。 |
| `generatedAt` | datetime | 汇总生成时间，UTC。 |
| `rows` | array | 各操作人汇总行，按 `totalCount` 降序、操作人名称升序排列。 |
| `totals` | object | 全部操作人汇总。 |

### `rows` / `totals` 统计字段

| 字段 | 含义 |
| --- | --- |
| `operator` | 操作人名称；仅存在于 `rows`。 |
| `totalCount` | 范围内本地缓存的订单总数。 |
| `notEnteredScoringCount` | 未进入评分环节的案件数。该字段是独立观察指标，**不要**再与各评分区间相加。 |
| `scoreLte30Count` | 评分小于等于 30 分的案件数。未进入评分环节的案件按业务规则计入该区间；已进入评分但没有有效数值分数的案件也计入该区间。 |
| `score31To60Count` | 已进入评分环节且评分在 31 至 60 分（含）的案件数。 |
| `scoreGte61Count` | 已进入评分环节且评分大于等于 61 分的案件数。 |

对每一行及 `totals`，下列关系恒成立：

```text
totalCount = scoreLte30Count + score31To60Count + scoreGte61Count
```

`notEnteredScoringCount` 已包含在 `scoreLte30Count` 中，因此不能再参与上式相加。

## 6. 错误与限流

错误响应采用 JSON 格式：

```json
{
  "detail": "错误说明"
}
```

| HTTP 状态 | 场景 | 接入方处理建议 |
| --- | --- | --- |
| `400` | 时间格式无效、缺少时间范围或 `start_at` 晚于 `end_at`。 | 修正参数后重试。 |
| `401` | 缺少 Key，或 Key 无效、已吊销、已过期。 | 检查请求头；必要时联系管理员生成或轮换。 |
| `403` | Key 存在但未被授予本接口所需权限。 | 联系管理员确认 Key 的授权范围。 |
| `422` | 缺少必填查询参数或参数类型不符合 API 约束。 | 按请求参数表补齐或修正请求。 |
| `429` | 请求频率超限。 | 使用指数退避重试，避免并发轮询。 |
| `5xx` | 服务端暂时异常。 | 使用指数退避重试，并保留请求 ID / 时间供排查。 |

当前限流策略为：同一 **客户端 IP + API Key** 最多 `60` 次 / `60` 秒。建议外部项目按天或小时批量拉取并在自身侧缓存结果，不要逐单或高频轮询。

## 7. 接入建议

1. 使用服务端任务调用本接口，不要从浏览器直接暴露 API Key。
2. 将 Key 保存为部署环境变量，例如 `SCORING_REVIEW_API_KEY`，并设置最小读取权限。
3. 以返回的 `timeZone` 和 `startAt` / `endAt` 为准记录数据批次，保证后续可追溯。
4. 对 `200` 响应做幂等落库或缓存；按“查询时间范围 + generatedAt”记录拉取日志。
5. 遇到 `401`、`403` 不要自动无限重试；遇到 `429`、`5xx` 才进行有限次数的退避重试。
6. 在 Key 轮换前先更新接入方的密钥，再验证新 Key 可用，最后由管理员轮换旧 Key。

## 8. 变更兼容性

当前接口版本为 `v1`。在 `v1` 路径内会保持既有字段和统计口径兼容；若存在不兼容调整，将以新的版本路径发布。接入方应忽略自己不认识的新增响应字段。
