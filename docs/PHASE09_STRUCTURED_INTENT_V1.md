# Structured Intent v1 与 Temporal Resolver

Batch 02 提供 Python 内部候选协议。现有 Part 4 Worker、Provider 和 SSE 链路继续运行。候选数据只保留语义与原文引用，业务能力核验和独立模型复核留给 Batch 03。

## 候选协议

七个顶层字段及所有嵌套字段必须显式提供。可空字段缺少语义时填 `null`，空集合填 `[]`。模型派生的商家身份、Grant、SQL、工具地址、执行状态和业务结果没有协议字段。

| 字段 | v1 约束 |
| --- | --- |
| `schema_version` | 严格整数 `1` |
| `intent_type` | `GREETING`、`SALES_ANALYSIS`、`CLARIFY`、`BUSINESS_UNSUPPORTED`、`NON_BUSINESS` |
| `requested_metrics` | 最多 8 项，每项有 `metric` 和 `evidence`。指标为 `GROSS_SALES_AMOUNT`、`PAID_ORDER_COUNT`、`CREATED_ORDER_COUNT`、`UNPAID_ORDER_COUNT`、`PROFIT`、`NET_SALES_AMOUNT`、`ORDER_COUNT_UNSPECIFIED`、`OTHER` |
| `time_expression` | `null` 或按下表定义的时间对象 |
| `constraints` | 最多 16 项，每项有 `kind`、`polarity` 和 `evidence`。限定类别为 `PRODUCT_SCOPE`、`ORDER_STATUS`、`REFUND_POLICY`、`WEEKDAY_OR_WEEKEND`、`EXCLUSION`、`MERCHANT_SCOPE`、`TIME_SUBSET`、`COMPARISON`、`GROUP_BY`、`OTHER`。极性为 `INCLUDE`、`EXCLUDE`、`UNSPECIFIED` |
| `clarification` | 仅在 `CLARIFY` 时必为对象，其他意图填 `null`。对象含 `reason` 和可为 `null` 的 `evidence`。原因为 `MISSING_TIME`、`AMBIGUOUS_TIME`、`AMBIGUOUS_METRIC`、`CONFLICTING_GOALS`、`PRIOR_CONTEXT_REFERENCE`、`INSUFFICIENT_EVIDENCE` |
| `intent_evidence` | 1 至 4 项原文引用 |

`GREETING` 的业务指标、时间和限定必须为空。候选可以保留利润、新建订单等指标以及商品、工作日等条件，后续业务校验决定执行能力。模型输出中未知字段、枚举、版本和类型错误均拒绝。

| 时间对象的 `kind` | 除 `kind`、`evidence` 外的字段 |
| --- | --- |
| `TODAY_TO_ANCHOR`、`YESTERDAY`、`DAY_BEFORE_YESTERDAY`、`THIS_WEEK_TO_ANCHOR`、`LAST_WEEK`、`THIS_MONTH_TO_ANCHOR`、`LAST_MONTH` | 无 |
| `RECENT_FULL_DAYS` | `days` 为 1 至 366 的严格整数。半个月使用 15 |
| `SHANGHAI_DATE_RANGE` | `start_date`、`end_date`，严格 `YYYY-MM-DD`，均为包含端 |
| `UTC_INTERVAL` | `start_time`、`end_time`，严格 UTC 毫秒 `Z` 格式，左闭右开 |
| `UNRESOLVED` | 无，保留证据供后续拒绝或澄清 |

## 解码和原文证据

模型输出入口是 `decode_intent_json(raw, question=question)`。它在解析前限制 UTF-8 字节数为 8192，容器深度为 12 层，根对象算第一层。完整解码后校验协议与所有引用，再返回包含不可变嵌套对象和元组的 `StructuredIntent`。重复 JSON 键、非标准数值、无效 UTF-8、围栏、尾随正文、多个对象和截断 JSON 均拒绝。`IntentDecodeError` 提供固定诊断，日志不得记录其底层异常、模型正文或原始问题。

每条 `evidence` 形如 `{"quote":"不包括周末","occurrence":null}`。`quote` 必须逐字出现在原问题且长度为 1 至 256 个 Unicode 码点，空白引用拒绝。`occurrence` 为正整数时，从 1 开始按出现起点计数，允许重叠。为 `null` 时要求引用在原文中只出现一次。计算结果采用零基 Unicode 码点偏移 `[start,end)`，不进行 Unicode 规范化、大小写折叠或空白修整。

引用定位只证明指定的原文片段存在。指标口径、否定、限制条件是否覆盖完整，以及显式端点是否与原文一致，仍需后续 Semantic Validator 核查。直接构造 Pydantic 候选适用于离线夹具，生产模型输出必须通过严格解码入口。

## 时间计算

`resolve(expression, server_time=verified_p01_server_time)` 只依赖调用方已核验的 P01 时间。以 `Asia/Shanghai` 解释自然日，周一为周起点。今天、本周、本月截至原始毫秒锚点。最近 N 天截至上海今天零点，包含此前完整的 N 天。显式上海日期包含首尾自然日，右端为末日次日零点。自然日沿用 Part 4 的现代上海时区范围，最早为本地 `1992-01-01`。

返回的 `SalesInterval` 不可变，使用 UTC 毫秒和半开区间。下限为 `1970-01-01T00:00:01.000Z`，最晚排他右端为 `3001-01-19T00:00:00.000Z`，长度最多 366 天。区间必须非空，无法规范化、倒置、超长或超界时抛出 `TemporalResolutionError`。日期计算不会读取系统当前时间，也不会授予 P02 权限。

最近 1 至 366 天是新 Resolver 的离线计算范围。Part 4 自然语言入口继续按原规则识别最近 7 天、15 天及半个月。
